package com.cozyting.app.ui

import android.os.SystemClock
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * 音箱侧外部音量变更（如小爱同学语音/机身按键）反向同步到 App 滑块的纯状态机。
 *
 * 与 Apple `CozyTingCoreKit.SpeakerVolumeSyncController` 保持 1:1 语义一致：
 * - 仅消费处于 `ui_state == "streaming"` 且非 `external_takeover` 的已选音箱 `volume_now`（避免建连期预静音前的旧值误覆写）；
 * - 用户正在拖动总音量滑块、物理音量键连按中或高音量二次确认弹窗展示中，整组暂停回写；
 * - 用户正在拖动单台音箱滑块时，跳过该音箱且暂不重算总音量；
 * - 本端刚下发 `setVolume` 后进入短防抖/回声保护窗口（默认 2500ms）：
 *   - 收到与目标一致的回声后立即解除保护窗口；
 *   - 窗口内尚未落地的陈旧 `stats_json` 不会把滑块弹回；
 * - 当至少一台已选音箱因外部变更更新了音量时，自动重算总音量（单箱直同步，多箱取各已选音箱有效音量的四舍五入均值）；
 * - 外部音量超过高音量保护上限时如实同步滑块并触发琥珀警告色，不弹确认框也不反向发命令压回音箱。
 */
class SpeakerVolumeSyncController(
    private val graceWindowMs: Long = DEFAULT_GRACE_WINDOW_MS,
) {
    data class ReceiverVolumeSample(
        val ip: String,
        val uiState: String,
        val volumeNow: Int?,
        val externalTakeover: Boolean = false,
    )

    data class SyncResult(
        val updatedSpeakerVolumes: Map<String, Int>,
        val newMasterVolume: Int?,
    ) {
        val hasChanges: Boolean
            get() = updatedSpeakerVolumes.isNotEmpty() || newMasterVolume != null
    }

    private data class PendingCommand(
        val targetVolume: Int,
        val sentAtMs: Long,
    )

    private val pendingByIp = linkedMapOf<String, PendingCommand>()

    fun recordLocalCommand(ip: String, targetVolume: Int, nowMs: Long) {
        val cleanIp = ip.trim()
        if (cleanIp.isEmpty()) return
        pendingByIp[cleanIp] = PendingCommand(
            targetVolume = targetVolume.coerceIn(0, 100),
            sentAtMs = nowMs,
        )
    }

    fun recordLocalGroupCommand(speakerTargets: Map<String, Int>, nowMs: Long) {
        speakerTargets.forEach { (ip, vol) ->
            recordLocalCommand(ip, vol, nowMs)
        }
    }

    fun clearSpeaker(ip: String) {
        pendingByIp.remove(ip.trim())
    }

    fun reset() {
        pendingByIp.clear()
    }

    fun reconcile(
        isCasting: Boolean,
        selectedSpeakerIds: Collection<String>,
        samples: List<ReceiverVolumeSample>,
        currentMasterVolume: Int,
        currentSpeakerVolumes: Map<String, Int>,
        isDraggingMaster: Boolean,
        draggingSpeakerIds: Set<String>,
        isVolumeConfirmPending: Boolean,
        nowMs: Long,
    ): SyncResult {
        if (!isCasting || selectedSpeakerIds.isEmpty()) {
            return EMPTY_RESULT
        }
        val selectedList = selectedSpeakerIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (selectedList.isEmpty()) {
            return EMPTY_RESULT
        }
        // 清理已脱选音箱的残留等待记录
        val selectedSet = selectedList.toSet()
        pendingByIp.keys.retainAll(selectedSet)

        if (isDraggingMaster || isVolumeConfirmPending) {
            return EMPTY_RESULT
        }

        val sampleByIp = linkedMapOf<String, ReceiverVolumeSample>()
        samples.forEach { sample ->
            val cleanIp = sample.ip.trim()
            if (cleanIp.isNotEmpty()) {
                sampleByIp[cleanIp] = sample
            }
        }

        val clampedMaster = currentMasterVolume.coerceIn(0, 100)
        val effectiveVolumes = linkedMapOf<String, Int>()
        selectedList.forEach { id ->
            effectiveVolumes[id] = (currentSpeakerVolumes[id] ?: clampedMaster).coerceIn(0, 100)
        }

        val changedSpeakers = linkedMapOf<String, Int>()
        for (id in selectedList) {
            if (id in draggingSpeakerIds) continue
            val sample = sampleByIp[id] ?: continue
            if (sample.externalTakeover) continue
            if (!sample.uiState.equals("streaming", ignoreCase = true)) continue
            val reported = sample.volumeNow?.coerceIn(0, 100) ?: continue

            val pending = pendingByIp[id]
            if (pending != null) {
                if (reported == pending.targetVolume) {
                    // 音箱已回显本端刚下发的目标音量，立即解除保护窗口以迅速响应后续外部语音调整
                    pendingByIp.remove(id)
                } else if (nowMs - pending.sentAtMs < graceWindowMs) {
                    // 在途旧 stats 尚未反映本端命令，跳过以防滑块抖动回弹
                    continue
                } else {
                    pendingByIp.remove(id)
                }
            }

            val current = effectiveVolumes[id] ?: clampedMaster
            if (reported != current) {
                effectiveVolumes[id] = reported
                changedSpeakers[id] = reported
            }
        }

        if (changedSpeakers.isEmpty()) {
            return EMPTY_RESULT
        }

        val nextMaster = if (draggingSpeakerIds.isNotEmpty()) {
            null
        } else {
            val average = (effectiveVolumes.values.sum().toDouble() / effectiveVolumes.size.toDouble())
                .roundToInt()
                .coerceIn(0, 100)
            if (average != clampedMaster) average else null
        }

        return SyncResult(
            updatedSpeakerVolumes = changedSpeakers.toMap(),
            newMasterVolume = nextMaster,
        )
    }

    companion object {
        const val DEFAULT_GRACE_WINDOW_MS = 2_500L
        val EMPTY_RESULT = SyncResult(emptyMap(), null)

        fun parseReceiverSamples(stats: JSONObject?): List<ReceiverVolumeSample> {
            val receivers = stats?.optJSONArray("receivers") ?: return emptyList()
            val out = ArrayList<ReceiverVolumeSample>(receivers.length())
            for (i in 0 until receivers.length()) {
                val obj = receivers.optJSONObject(i) ?: continue
                val ip = obj.optString("ip", "").trim()
                if (ip.isEmpty()) continue
                val uiState = obj.optString("ui_state", "").trim().lowercase()
                val externalTakeover = obj.optBoolean("external_takeover", false) ||
                    obj.optString("phase", "").equals("taken_over", ignoreCase = true)
                val volumeNow = if (obj.has("volume_now") && !obj.isNull("volume_now")) {
                    val raw = obj.optInt("volume_now", -1)
                    if (raw in 0..100) raw else null
                } else {
                    null
                }
                out.add(
                    ReceiverVolumeSample(
                        ip = ip,
                        uiState = uiState,
                        volumeNow = volumeNow,
                        externalTakeover = externalTakeover,
                    ),
                )
            }
            return out
        }
    }
}

/**
 * 进程内共享的反向音量同步防抖器，供 `CastService`、`MainActivity` 与 `QuickCastPanelActivity` 协同，
 * 确保跨页面操作后的在途旧 `stats_json` 不会在切回另一页面时引发滑块回弹。
 */
object SharedSpeakerVolumeSyncState {
    private val lock = Any()
    private val controller = SpeakerVolumeSyncController()
    private var clockProvider: () -> Long = ::defaultMonotonicMs

    private fun defaultMonotonicMs(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }

    fun nowMs(): Long = synchronized(lock) { clockProvider() }

    fun recordLocalCommand(ip: String, targetVolume: Int, nowMs: Long = this.nowMs()) {
        synchronized(lock) {
            controller.recordLocalCommand(ip, targetVolume, nowMs)
        }
    }

    fun recordLocalGroupCommand(speakerTargets: Map<String, Int>, nowMs: Long = this.nowMs()) {
        synchronized(lock) {
            controller.recordLocalGroupCommand(speakerTargets, nowMs)
        }
    }

    fun clearSpeaker(ip: String) {
        synchronized(lock) {
            controller.clearSpeaker(ip)
        }
    }

    fun reset() {
        synchronized(lock) {
            controller.reset()
        }
    }

    fun reconcile(
        isCasting: Boolean,
        selectedSpeakerIds: Collection<String>,
        stats: JSONObject?,
        currentMasterVolume: Int,
        currentSpeakerVolumes: Map<String, Int>,
        isDraggingMaster: Boolean,
        draggingSpeakerIds: Set<String>,
        isVolumeConfirmPending: Boolean,
        nowMs: Long = this.nowMs(),
    ): SpeakerVolumeSyncController.SyncResult {
        val samples = SpeakerVolumeSyncController.parseReceiverSamples(stats)
        return synchronized(lock) {
            controller.reconcile(
                isCasting = isCasting,
                selectedSpeakerIds = selectedSpeakerIds,
                samples = samples,
                currentMasterVolume = currentMasterVolume,
                currentSpeakerVolumes = currentSpeakerVolumes,
                isDraggingMaster = isDraggingMaster,
                draggingSpeakerIds = draggingSpeakerIds,
                isVolumeConfirmPending = isVolumeConfirmPending,
                nowMs = nowMs,
            )
        }
    }

    internal fun setClockForTest(provider: (() -> Long)?) {
        synchronized(lock) {
            clockProvider = provider ?: ::defaultMonotonicMs
        }
    }

    fun resetForTest() {
        synchronized(lock) {
            controller.reset()
            clockProvider = ::defaultMonotonicMs
        }
    }
}
