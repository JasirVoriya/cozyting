package com.cozyting.app.ui

/**
 * 主界面与悬浮控制卡共用的总音量一键静音 / 恢复纯状态机：
 * - 点击静音：记录静音前总音量与当前所有已选音箱的独立音量快照，下发 0%；
 * - 再次点击取消静音：恢复总音量与各音箱独立音量快照；
 * - 若静音前总音量已为 0%（无历史正值快照），取消静音恢复至安全默认音量（20%，且遵循高音量保护上限）；
 * - 静音态下拖动滑块或按物理音量键将音量调至 > 0%，自动退出静音态并清空旧快照；
 * - 恢复目标（总音量或任一受影响音箱）若从安全区跨过高音量安全上限，必须交由 [VolumeSafetyGuard] 二次确认，绝不绕过。
 */
class MasterVolumeMuteController(
    initialState: State = State(),
) {
    data class MuteSnapshot(
        val masterVolume: Int,
        val speakerVolumes: Map<String, Int>,
    )

    data class State(
        val muted: Boolean = false,
        val snapshot: MuteSnapshot? = null,
    )

    sealed class ToggleAction {
        data class ApplyMute(
            val targetMasterVolume: Int = 0,
            val targetSpeakerVolumes: Map<String, Int>,
            val snapshot: MuteSnapshot,
        ) : ToggleAction()

        data class ApplyUnmute(
            val targetMasterVolume: Int,
            val targetSpeakerVolumes: Map<String, Int>,
            val confirmedHighVolume: Boolean = false,
        ) : ToggleAction()

        data class RequireConfirmUnmute(
            val currentMasterVolume: Int,
            val confirmDisplayTargetVolume: Int,
            val targetMasterVolume: Int,
            val targetSpeakerVolumes: Map<String, Int>,
            val safeLimit: Int,
        ) : ToggleAction()
    }

    var state: State = initialState
        private set

    fun safeFallbackVolume(policy: VolumeSafetyGuard.Policy): Int {
        val base = DEFAULT_SAFE_UNMUTE_VOLUME.coerceIn(1, 100)
        return if (policy.enabled) base.coerceAtMost(policy.normalizedSafeLimit) else base
    }

    /**
     * 判断当前界面是否应呈现为静音态：
     * 显式处于一键静音态，或总音量及所有已选音箱当前均已为 0%。
     */
    fun isEffectivelyMuted(
        currentMasterVolume: Int,
        selectedSpeakerIds: Set<String> = emptySet(),
        currentSpeakerVolumes: Map<String, Int> = emptyMap(),
    ): Boolean {
        if (state.muted) return true
        val master = currentMasterVolume.coerceIn(0, 100)
        if (master > 0) return false
        return selectedSpeakerIds.all { id ->
            (currentSpeakerVolumes[id] ?: master).coerceIn(0, 100) <= 0
        }
    }

    fun toggle(
        currentMasterVolume: Int,
        selectedSpeakerIds: Set<String>,
        currentSpeakerVolumes: Map<String, Int>,
        policy: VolumeSafetyGuard.Policy,
    ): ToggleAction {
        val master = currentMasterVolume.coerceIn(0, 100)
        if (!isEffectivelyMuted(master, selectedSpeakerIds, currentSpeakerVolumes)) {
            val capturedSpeakers = linkedMapOf<String, Int>()
            selectedSpeakerIds.forEach { id ->
                capturedSpeakers[id] = (currentSpeakerVolumes[id] ?: master).coerceIn(0, 100)
            }
            val capturedMaster = when {
                master > 0 -> master
                else -> capturedSpeakers.values.firstOrNull { it > 0 } ?: safeFallbackVolume(policy)
            }
            val snapshot = MuteSnapshot(
                masterVolume = capturedMaster,
                speakerVolumes = capturedSpeakers.toMap(),
            )
            state = State(muted = true, snapshot = snapshot)
            return ToggleAction.ApplyMute(
                targetMasterVolume = 0,
                targetSpeakerVolumes = selectedSpeakerIds.associateWith { 0 },
                snapshot = snapshot,
            )
        }

        val fallback = safeFallbackVolume(policy)
        val snap = state.snapshot
        val restoreMaster = snap?.masterVolume?.takeIf { it > 0 }?.coerceIn(0, 100) ?: fallback
        val restoreSpeakers = linkedMapOf<String, Int>()
        if (snap != null) {
            selectedSpeakerIds.forEach { id ->
                restoreSpeakers[id] = snap.speakerVolumes[id]?.coerceIn(0, 100) ?: restoreMaster
            }
            if (restoreSpeakers.isNotEmpty() && restoreSpeakers.values.all { it <= 0 }) {
                selectedSpeakerIds.forEach { id -> restoreSpeakers[id] = restoreMaster }
            }
        } else {
            selectedSpeakerIds.forEach { id -> restoreSpeakers[id] = restoreMaster }
        }

        var requiredSafeLimit: Int? = null
        val masterDecision = VolumeSafetyGuard.evaluateSingle(policy, master, restoreMaster)
        if (masterDecision is VolumeSafetyGuard.Decision.RequireConfirm) {
            requiredSafeLimit = masterDecision.safeLimit
        }
        restoreSpeakers.forEach { (id, targetVol) ->
            val currentSpeakerVol = (currentSpeakerVolumes[id] ?: master).coerceIn(0, 100)
            val d = VolumeSafetyGuard.evaluateSingle(policy, currentSpeakerVol, targetVol)
            if (d is VolumeSafetyGuard.Decision.RequireConfirm && requiredSafeLimit == null) {
                requiredSafeLimit = d.safeLimit
            }
        }

        if (requiredSafeLimit != null) {
            val peakTarget = maxOf(restoreMaster, restoreSpeakers.values.maxOrNull() ?: restoreMaster)
            return ToggleAction.RequireConfirmUnmute(
                currentMasterVolume = master,
                confirmDisplayTargetVolume = peakTarget,
                targetMasterVolume = restoreMaster,
                targetSpeakerVolumes = restoreSpeakers.toMap(),
                safeLimit = requiredSafeLimit!!,
            )
        }

        state = State(muted = false, snapshot = null)
        return ToggleAction.ApplyUnmute(
            targetMasterVolume = restoreMaster,
            targetSpeakerVolumes = restoreSpeakers.toMap(),
            confirmedHighVolume = false,
        )
    }

    /** 用户在高音量二次确认框点击确认后调用，正式退出静音态并下发已确认的恢复音量。 */
    fun confirmUnmute(pending: ToggleAction.RequireConfirmUnmute): ToggleAction.ApplyUnmute {
        state = State(muted = false, snapshot = null)
        return ToggleAction.ApplyUnmute(
            targetMasterVolume = pending.targetMasterVolume,
            targetSpeakerVolumes = pending.targetSpeakerVolumes,
            confirmedHighVolume = true,
        )
    }

    /** 通过滑块或物理音量键将音量调至 > 0% 时，自动退出静音态并清理旧快照。 */
    fun onVolumeAdjusted(newVolume: Int) {
        if (newVolume.coerceIn(0, 100) > 0 && (state.muted || state.snapshot != null)) {
            state = State(muted = false, snapshot = null)
        }
    }

    /**
     * 投送启动或扩组加入音箱时同步静音态：
     * 若本次目标音箱中任意一台的有效音量 > 0%，则自动退出残留的待机静音态并清空旧快照，
     * 避免音箱实际出声但静音图标仍停留在静音态、下次点击误恢复旧快照。
     */
    fun onCastSpeakersActivated(
        speakerIds: Set<String>,
        currentMasterVolume: Int,
        currentSpeakerVolumes: Map<String, Int>,
    ): Boolean {
        if (!state.muted && state.snapshot == null) return false
        val fallbackMaster = currentMasterVolume.coerceIn(0, 100)
        val anyAudible = speakerIds.any { id ->
            (currentSpeakerVolumes[id] ?: fallbackMaster).coerceIn(0, 100) > 0
        }
        if (anyAudible) {
            state = State(muted = false, snapshot = null)
            return true
        }
        return false
    }

    fun reset() {
        state = State()
    }

    companion object {
        const val DEFAULT_SAFE_UNMUTE_VOLUME = 20
    }
}

/**
 * 进程内共享总音量与一键静音状态容器：
 * 保证 `MainActivity` 与 `QuickCastPanelActivity` 在切换、叠加或返回时，静音态、恢复快照与最新音量严格同步。
 */
object SharedMasterVolumeMuteState {
    private val lock = Any()
    private val controller = MasterVolumeMuteController()
    private var revision: Long = 0L
    private var lastMasterVolume: Int? = null
    private val lastSpeakerVolumes = linkedMapOf<String, Int>()

    data class SyncedVolumes(
        val revision: Long,
        val masterVolume: Int?,
        val speakerVolumes: Map<String, Int>,
        val muteState: MasterVolumeMuteController.State,
    )

    fun currentRevision(): Long = synchronized(lock) { revision }

    fun snapshot(): SyncedVolumes = synchronized(lock) {
        SyncedVolumes(
            revision = revision,
            masterVolume = lastMasterVolume,
            speakerVolumes = lastSpeakerVolumes.toMap(),
            muteState = controller.state,
        )
    }

    fun isEffectivelyMuted(
        currentMasterVolume: Int,
        selectedSpeakerIds: Set<String> = emptySet(),
        currentSpeakerVolumes: Map<String, Int> = emptyMap(),
    ): Boolean = synchronized(lock) {
        controller.isEffectivelyMuted(currentMasterVolume, selectedSpeakerIds, currentSpeakerVolumes)
    }

    fun toggle(
        currentMasterVolume: Int,
        selectedSpeakerIds: Set<String>,
        currentSpeakerVolumes: Map<String, Int>,
        policy: VolumeSafetyGuard.Policy,
    ): MasterVolumeMuteController.ToggleAction = synchronized(lock) {
        val action = controller.toggle(
            currentMasterVolume = currentMasterVolume,
            selectedSpeakerIds = selectedSpeakerIds,
            currentSpeakerVolumes = currentSpeakerVolumes,
            policy = policy,
        )
        when (action) {
            is MasterVolumeMuteController.ToggleAction.ApplyMute -> {
                lastMasterVolume = action.targetMasterVolume
                action.targetSpeakerVolumes.forEach { (id, v) -> lastSpeakerVolumes[id] = v }
                revision += 1L
            }
            is MasterVolumeMuteController.ToggleAction.ApplyUnmute -> {
                lastMasterVolume = action.targetMasterVolume
                action.targetSpeakerVolumes.forEach { (id, v) -> lastSpeakerVolumes[id] = v }
                revision += 1L
            }
            is MasterVolumeMuteController.ToggleAction.RequireConfirmUnmute -> Unit
        }
        action
    }

    fun confirmUnmute(
        pending: MasterVolumeMuteController.ToggleAction.RequireConfirmUnmute,
    ): MasterVolumeMuteController.ToggleAction.ApplyUnmute = synchronized(lock) {
        val action = controller.confirmUnmute(pending)
        lastMasterVolume = action.targetMasterVolume
        action.targetSpeakerVolumes.forEach { (id, v) -> lastSpeakerVolumes[id] = v }
        revision += 1L
        action
    }

    fun recordMasterVolumeCommit(volume: Int, updatedSpeakerVolumes: Map<String, Int>) {
        synchronized(lock) {
            val clamped = volume.coerceIn(0, 100)
            controller.onVolumeAdjusted(clamped)
            lastMasterVolume = clamped
            updatedSpeakerVolumes.forEach { (id, v) -> lastSpeakerVolumes[id] = v.coerceIn(0, 100) }
            revision += 1L
        }
    }

    fun recordSpeakerVolumeCommit(deviceId: String, volume: Int) {
        synchronized(lock) {
            val clamped = volume.coerceIn(0, 100)
            controller.onVolumeAdjusted(clamped)
            lastSpeakerVolumes[deviceId] = clamped
            revision += 1L
        }
    }

    /**
     * 记录来自音箱侧（`stats_json.volume_now`）的外部音量反向同步结果，
     * 保证 `MainActivity` 与 `QuickCastPanelActivity` 共享视图状态并在外部调高音量至 > 0% 时自动退出静音态。
     */
    fun recordExternalVolumeSync(masterVolume: Int?, updatedSpeakerVolumes: Map<String, Int>) {
        if (masterVolume == null && updatedSpeakerVolumes.isEmpty()) return
        synchronized(lock) {
            var peakPositive = 0
            masterVolume?.let { raw ->
                val clamped = raw.coerceIn(0, 100)
                lastMasterVolume = clamped
                if (clamped > peakPositive) peakPositive = clamped
            }
            updatedSpeakerVolumes.forEach { (id, raw) ->
                val clamped = raw.coerceIn(0, 100)
                lastSpeakerVolumes[id] = clamped
                if (clamped > peakPositive) peakPositive = clamped
            }
            if (peakPositive > 0) {
                controller.onVolumeAdjusted(peakPositive)
            }
            revision += 1L
        }
    }

    fun onCastSpeakersActivated(
        speakerIds: Set<String>,
        currentMasterVolume: Int,
        currentSpeakerVolumes: Map<String, Int>,
    ): Boolean = synchronized(lock) {
        val cleared = controller.onCastSpeakersActivated(
            speakerIds = speakerIds,
            currentMasterVolume = currentMasterVolume,
            currentSpeakerVolumes = currentSpeakerVolumes,
        )
        if (cleared) {
            revision += 1L
        }
        cleared
    }

    fun resetForTest() {
        synchronized(lock) {
            controller.reset()
            revision = 0L
            lastMasterVolume = null
            lastSpeakerVolumes.clear()
        }
    }
}
