package com.cozyting.app.capture

/**
 * 持续 `peak=0` 静音后的确定性恢复动作。
 *
 * - 兼容模式（`AudioPlaybackCapture`，如 #92）：在有明确播放证据时先做受限且带冷却的捕获管道自动重建；
 *   重试耗尽后按当前是否开启本机静音，给出「关闭本机静音并重试」或「重新连接」的一键操作。
 * - 无感模式（`AudioPolicy` / Shell / Shizuku / Root，如 #66）：不盲目重启无感环回，
 *   直接在静音诊断条上呈现「一键切换兼容模式」操作。
 */
enum class SilenceRecoveryAction {
    NONE,
    AUTO_REBUILDING,
    SWITCH_TO_COMPATIBILITY_MODE,
    DISABLE_LOCAL_MUTE,
    RECONNECT_CAST,
}

data class SilenceRecoverySnapshot(
    val active: Boolean = false,
    val phase: String = "",
    val engineMode: CaptureEngineMode = CaptureEngineMode.STANDARD,
    val action: SilenceRecoveryAction = SilenceRecoveryAction.NONE,
    val autoRebuildAttempts: Int = 0,
    val maxAutoRebuildAttempts: Int = SilenceRecoveryPolicy.DEFAULT_MAX_AUTO_REBUILDS,
    val rebuildInProgress: Boolean = false,
    val localMuteEnabled: Boolean = false,
    val episodeNonce: Long = 0L,
)

/**
 * 纯 Kotlin 确定性静音自动恢复与降级策略状态机（零 Android 框架依赖，便于单测验证边界）。
 */
class SilenceRecoveryPolicy(
    val maxAutoRebuilds: Int = DEFAULT_MAX_AUTO_REBUILDS,
    val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    companion object {
        const val DEFAULT_MAX_AUTO_REBUILDS = 2
        const val DEFAULT_COOLDOWN_MS = 15_000L
        const val PHASE_STARTUP_SILENT = "startup_silent"
        const val PHASE_MID_STREAM_DROP = "mid_stream_drop"
    }

    sealed class Decision {
        data object NoOp : Decision()
        data class CooldownActive(val remainingMs: Long) : Decision()
        data class TriggerAutoRebuild(
            val attempt: Int,
            val maxAttempts: Int,
            val snapshot: SilenceRecoverySnapshot,
        ) : Decision()

        data class Exhausted(val snapshot: SilenceRecoverySnapshot) : Decision()
        data class ShowFallbackOnly(val snapshot: SilenceRecoverySnapshot) : Decision()
        data class Cleared(val snapshot: SilenceRecoverySnapshot) : Decision()
    }

    data class AudibleRecoveryResult(
        val resumedAfterRebuild: Boolean,
        val attempt: Int,
        val elapsedSinceRebuildMs: Long,
        val snapshot: SilenceRecoverySnapshot,
    )

    private var attemptsUsed: Int = 0
    private var rebuildInProgress: Boolean = false
    private var prevRebuildStartedAtMs: Long = 0L
    private var lastRebuildStartedAtMs: Long = 0L
    private var lastRebuildFinishedAtMs: Long = 0L
    private var awaitingAudibleVerification: Boolean = false
    private var lastRebuildAttemptForVerify: Int = 0
    private var episodeNonce: Long = 0L
    private var currentSnapshot: SilenceRecoverySnapshot = SilenceRecoverySnapshot(
        maxAutoRebuildAttempts = maxAutoRebuilds,
    )

    @Synchronized
    fun snapshot(): SilenceRecoverySnapshot = currentSnapshot

    @Synchronized
    fun attemptsUsed(): Int = attemptsUsed

    @Synchronized
    fun isRebuildInProgress(): Boolean = rebuildInProgress

    @Synchronized
    fun isAwaitingAudibleVerification(): Boolean = awaitingAudibleVerification

    @Synchronized
    fun reset() {
        attemptsUsed = 0
        rebuildInProgress = false
        prevRebuildStartedAtMs = 0L
        lastRebuildStartedAtMs = 0L
        lastRebuildFinishedAtMs = 0L
        awaitingAudibleVerification = false
        lastRebuildAttemptForVerify = 0
        currentSnapshot = SilenceRecoverySnapshot(maxAutoRebuildAttempts = maxAutoRebuilds)
    }

    /**
     * 当真实非零 PCM 峰值恢复时调用：
     * - 清除当前静音恢复横幅与待验证标记；
     * - 保留本会话已消耗的自动重建配额 [attemptsUsed]，杜绝偶发单采样抖动触发无限重建循环。
     *
     * @return 若本次有声恢复清除了激活状态或验证了自动重建后出声，返回 [AudibleRecoveryResult]；否则返回 `null`。
     */
    @Synchronized
    fun onAudiblePcm(peak: Int, nowMs: Long): AudibleRecoveryResult? {
        if (peak <= 0) return null
        if (!awaitingAudibleVerification && !currentSnapshot.active) return null
        val wasAwaiting = awaitingAudibleVerification
        val attempt = lastRebuildAttemptForVerify
        val refTs = maxOf(lastRebuildFinishedAtMs, lastRebuildStartedAtMs)
        val elapsedMs = if (wasAwaiting && refTs > 0L) (nowMs - refTs).coerceAtLeast(0L) else 0L
        awaitingAudibleVerification = false
        lastRebuildAttemptForVerify = 0
        currentSnapshot = SilenceRecoverySnapshot(
            active = false,
            autoRebuildAttempts = attemptsUsed,
            maxAutoRebuildAttempts = maxAutoRebuilds,
        )
        return AudibleRecoveryResult(
            resumedAfterRebuild = wasAwaiting,
            attempt = attempt,
            elapsedSinceRebuildMs = elapsedMs,
            snapshot = currentSnapshot,
        )
    }

    /**
     * 在 `CaptureSilenceTracker` 确认持续达到静音阈值后调用。
     */
    @Synchronized
    fun onSustainedSilence(
        engineMode: CaptureEngineMode,
        phase: String,
        hasPositivePlaybackEvidence: Boolean,
        keepLocalOutput: Boolean,
        nowMs: Long,
    ): Decision {
        if (engineMode == CaptureEngineMode.WIRELESS_DEBUG) {
            // 无感模式：启动静音始终展示一键切换兼容模式（覆盖未授通知使用权或 Flyme 10.5 全程 peak=0）；
            // 播中掉零仅在有明确播放证据时提示，避免用户正常暂停音乐时误弹。
            if (phase == PHASE_MID_STREAM_DROP && !hasPositivePlaybackEvidence) {
                return Decision.NoOp
            }
            if (currentSnapshot.active &&
                currentSnapshot.engineMode == CaptureEngineMode.WIRELESS_DEBUG &&
                currentSnapshot.action == SilenceRecoveryAction.SWITCH_TO_COMPATIBILITY_MODE
            ) {
                return Decision.NoOp
            }
            episodeNonce++
            currentSnapshot = SilenceRecoverySnapshot(
                active = true,
                phase = phase,
                engineMode = CaptureEngineMode.WIRELESS_DEBUG,
                action = SilenceRecoveryAction.SWITCH_TO_COMPATIBILITY_MODE,
                autoRebuildAttempts = 0,
                maxAutoRebuildAttempts = maxAutoRebuilds,
                rebuildInProgress = false,
                localMuteEnabled = !keepLocalOutput,
                episodeNonce = episodeNonce,
            )
            return Decision.ShowFallbackOnly(currentSnapshot)
        }

        // 兼容模式（AudioPlaybackCapture）：必须有明确播放证据才允许自动重建或弹出恢复动作，
        // 避免用户在音源未开播或主动暂停时产生误重建；若之前停留在非执行中的 AUTO_REBUILDING 观察态则退出。
        if (!hasPositivePlaybackEvidence) {
            val cleared = onPlaybackPausedOrInactive()
            return if (cleared != null) Decision.Cleared(cleared) else Decision.NoOp
        }
        if (rebuildInProgress) {
            return Decision.NoOp
        }
        if (attemptsUsed < maxAutoRebuilds) {
            val refTs = if (lastRebuildFinishedAtMs > 0L) lastRebuildFinishedAtMs else lastRebuildStartedAtMs
            if (attemptsUsed > 0 && refTs > 0L) {
                val elapsed = (nowMs - refTs).coerceAtLeast(0L)
                if (elapsed < cooldownMs) {
                    return Decision.CooldownActive(cooldownMs - elapsed)
                }
            }
            attemptsUsed++
            rebuildInProgress = true
            prevRebuildStartedAtMs = lastRebuildStartedAtMs
            lastRebuildStartedAtMs = nowMs
            awaitingAudibleVerification = true
            lastRebuildAttemptForVerify = attemptsUsed
            if (!currentSnapshot.active || currentSnapshot.action != SilenceRecoveryAction.AUTO_REBUILDING) {
                episodeNonce++
            }
            currentSnapshot = SilenceRecoverySnapshot(
                active = true,
                phase = phase,
                engineMode = CaptureEngineMode.STANDARD,
                action = SilenceRecoveryAction.AUTO_REBUILDING,
                autoRebuildAttempts = attemptsUsed,
                maxAutoRebuildAttempts = maxAutoRebuilds,
                rebuildInProgress = true,
                localMuteEnabled = !keepLocalOutput,
                episodeNonce = episodeNonce,
            )
            return Decision.TriggerAutoRebuild(
                attempt = attemptsUsed,
                maxAttempts = maxAutoRebuilds,
                snapshot = currentSnapshot,
            )
        }

        // 自动重建配额已耗尽且仍持续静音：转为明确的用户一键恢复动作，不再重复重建。
        val exhaustedAction = if (!keepLocalOutput) {
            SilenceRecoveryAction.DISABLE_LOCAL_MUTE
        } else {
            SilenceRecoveryAction.RECONNECT_CAST
        }
        if (currentSnapshot.active &&
            !currentSnapshot.rebuildInProgress &&
            currentSnapshot.action == exhaustedAction &&
            currentSnapshot.localMuteEnabled == !keepLocalOutput
        ) {
            return Decision.NoOp
        }
        episodeNonce++
        currentSnapshot = SilenceRecoverySnapshot(
            active = true,
            phase = phase,
            engineMode = CaptureEngineMode.STANDARD,
            action = exhaustedAction,
            autoRebuildAttempts = attemptsUsed,
            maxAutoRebuildAttempts = maxAutoRebuilds,
            rebuildInProgress = false,
            localMuteEnabled = !keepLocalOutput,
            episodeNonce = episodeNonce,
        )
        return Decision.Exhausted(currentSnapshot)
    }

    /**
     * 后台捕获重建完成后回报结果并记录冷却基准时间戳。
     */
    @Synchronized
    fun onRebuildFinished(
        succeeded: Boolean,
        keepLocalOutput: Boolean,
        nowMs: Long,
    ): SilenceRecoverySnapshot {
        rebuildInProgress = false
        lastRebuildFinishedAtMs = nowMs
        if (!succeeded && attemptsUsed >= maxAutoRebuilds) {
            val exhaustedAction = if (!keepLocalOutput) {
                SilenceRecoveryAction.DISABLE_LOCAL_MUTE
            } else {
                SilenceRecoveryAction.RECONNECT_CAST
            }
            episodeNonce++
            currentSnapshot = currentSnapshot.copy(
                active = true,
                action = exhaustedAction,
                autoRebuildAttempts = attemptsUsed,
                maxAutoRebuildAttempts = maxAutoRebuilds,
                rebuildInProgress = false,
                localMuteEnabled = !keepLocalOutput,
                episodeNonce = episodeNonce,
            )
        } else if (currentSnapshot.active) {
            currentSnapshot = currentSnapshot.copy(
                autoRebuildAttempts = attemptsUsed,
                maxAutoRebuildAttempts = maxAutoRebuilds,
                rebuildInProgress = false,
                localMuteEnabled = !keepLocalOutput,
            )
        }
        return currentSnapshot
    }

    /**
     * 自动重建在真正执行前因投送暂停、停止或切模式而提前中止：
     * - 回滚本次未执行的重试配额与开始时间戳；
     * - 清除 `rebuildInProgress` 与 `AUTO_REBUILDING` 旋转横幅，避免永久卡住。
     */
    @Synchronized
    fun onRebuildAborted(): SilenceRecoverySnapshot {
        if (rebuildInProgress && attemptsUsed > 0) {
            attemptsUsed--
            lastRebuildStartedAtMs = prevRebuildStartedAtMs
        }
        rebuildInProgress = false
        awaitingAudibleVerification = false
        lastRebuildAttemptForVerify = 0
        if (currentSnapshot.action == SilenceRecoveryAction.AUTO_REBUILDING) {
            currentSnapshot = SilenceRecoverySnapshot(
                active = false,
                autoRebuildAttempts = attemptsUsed,
                maxAutoRebuildAttempts = maxAutoRebuilds,
            )
        }
        return currentSnapshot
    }

    /**
     * 当投送暂停或音乐暂停（无播放证据）时调用：
     * 若当前仅停留在非执行中的 `AUTO_REBUILDING` 观察态，退出旋转进度横幅并保留已用重试计数，
     * 避免用户暂停音乐后横幅永久卡在「正在自动重建捕获…」。
     *
     * @return 若本次调用清除了激活态返回最新快照，否则返回 `null`。
     */
    @Synchronized
    fun onPlaybackPausedOrInactive(): SilenceRecoverySnapshot? {
        if (rebuildInProgress) return null
        if (!currentSnapshot.active || currentSnapshot.action != SilenceRecoveryAction.AUTO_REBUILDING) {
            return null
        }
        awaitingAudibleVerification = false
        lastRebuildAttemptForVerify = 0
        currentSnapshot = SilenceRecoverySnapshot(
            active = false,
            autoRebuildAttempts = attemptsUsed,
            maxAutoRebuildAttempts = maxAutoRebuilds,
        )
        return currentSnapshot
    }

    /**
     * 手动「关闭本机静音并重建」失败时，旧 `AudioRecord` 已被释放且无法恢复捕获：
     * 直接切入 [SilenceRecoveryAction.RECONNECT_CAST] 引导用户重新连接，并将自动重试配额置为已耗尽，
     * 防止会话陷入静默死流或在失效投影上重复自动重建。
     */
    @Synchronized
    fun onManualRebuildFailed(
        keepLocalOutput: Boolean,
        phase: String = PHASE_MID_STREAM_DROP,
    ): SilenceRecoverySnapshot {
        rebuildInProgress = false
        awaitingAudibleVerification = false
        lastRebuildAttemptForVerify = 0
        attemptsUsed = maxAutoRebuilds
        episodeNonce++
        currentSnapshot = SilenceRecoverySnapshot(
            active = true,
            phase = phase,
            engineMode = CaptureEngineMode.STANDARD,
            action = SilenceRecoveryAction.RECONNECT_CAST,
            autoRebuildAttempts = attemptsUsed.coerceAtLeast(1),
            maxAutoRebuildAttempts = maxAutoRebuilds,
            rebuildInProgress = false,
            localMuteEnabled = !keepLocalOutput,
            episodeNonce = episodeNonce,
        )
        return currentSnapshot
    }
}
