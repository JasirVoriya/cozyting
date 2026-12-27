package com.cozyting.app.cast

import com.cozyting.app.capture.CaptureEngineCapabilities
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.ShellAuthMethod

/**
 * 「打开时自动连接上次音箱」安全门禁与会话防呆状态机（默认关闭，仅在显式开启时介入）：
 * - 严格要求同时满足：设置开关开启、当前待机未投送、非刚主动切回「本机播放」、非内部子页面返回、
 *   上次音箱存在可恢复目标、已有有效音源（或显式全局媒体/测试静音）、且无需弹出系统授权框（如 MediaProjection）；
 * - 每次新待机进入会话最多尝试 1 次（冷启动缓存为空时允许延后至首次发现扫描完成后触发 1 次），失败绝不循环重试。
 */
object AutoConnectLastSpeakersPolicy {
    enum class SkipReason {
        SETTING_DISABLED,
        PREVIEW_OR_AUTOMATION,
        NOT_STANDBY,
        SUPPRESSED_AFTER_MANUAL_LOCAL_PLAYBACK,
        SUPPRESSED_INTERNAL_RETURN,
        ALREADY_ATTEMPTED_IN_SESSION,
        NO_RESTORABLE_SPEAKERS,
        MISSING_AUDIO_SOURCE,
        SYSTEM_PROMPT_REQUIRED,
    }

    sealed class Decision {
        data class AutoConnect(val speakerIds: List<String>) : Decision()
        data object DeferUntilFirstDiscovery : Decision()
        data class Skip(val reason: SkipReason) : Decision()
    }

    data class CaptureReadiness(
        val hasValidAudioSource: Boolean,
        val requiresSystemPromptOrSetup: Boolean,
    )

    data class EvaluationInput(
        val settingEnabled: Boolean,
        val isPreviewOrAutomation: Boolean = false,
        val isCastingOrConnecting: Boolean,
        val restorableSpeakerIds: List<String>,
        val hasAnyCachedCastableDevices: Boolean,
        val hasLastSelectedSpeakerIds: Boolean,
        val hasValidAudioSource: Boolean,
        val requiresSystemPromptOrSetup: Boolean,
    )

    /**
     * 评估当前采集配置是否具备「免额外系统弹窗直接起投」条件：
     * - 兼容模式（`STANDARD`）下 `sourceMode=app` 必须弹系统 `MediaProjection` 授权框 → 标记 [requiresSystemPromptOrSetup]=true，一律跳过；
     * - 无感模式（`WIRELESS_DEBUG`）必须通过 [CaptureEngineCapabilities.validate] 才算就绪；
     * - 无感单 App 模式要求已选定有效音源包名；无感全局媒体模式或测试静音模式视为已有有效音源。
     */
    fun evaluateCaptureReadiness(
        sdkInt: Int,
        sourceMode: String,
        captureEngineMode: CaptureEngineMode,
        captureScopeMode: CaptureScopeMode,
        shellAuthMethod: ShellAuthMethod,
        hasPairedCertificate: Boolean,
        keepLocalOutput: Boolean,
        shizukuBinderReady: Boolean,
        shizukuPermissionGranted: Boolean,
        selectedPackage: String,
    ): CaptureReadiness {
        if (sourceMode == "silent") {
            return CaptureReadiness(
                hasValidAudioSource = true,
                requiresSystemPromptOrSetup = false,
            )
        }
        val validation = CaptureEngineCapabilities.forSdkInt(sdkInt).validate(
            requestedEngine = captureEngineMode,
            requestedScope = captureScopeMode,
            hasPairedCertificate = hasPairedCertificate,
            keepLocalOutput = keepLocalOutput,
            shellAuthMethod = shellAuthMethod,
            shizukuBinderReady = shizukuBinderReady,
            shizukuPermissionGranted = shizukuPermissionGranted,
        )
        if (validation !is CaptureEngineCapabilities.ValidationResult.Allowed) {
            return CaptureReadiness(
                hasValidAudioSource = selectedPackage.isNotBlank(),
                requiresSystemPromptOrSetup = true,
            )
        }
        if (validation.effectiveEngine != CaptureEngineMode.WIRELESS_DEBUG) {
            return CaptureReadiness(
                hasValidAudioSource = selectedPackage.isNotBlank(),
                requiresSystemPromptOrSetup = true,
            )
        }
        val hasSource = validation.effectiveScope == CaptureScopeMode.GLOBAL_MEDIA ||
            selectedPackage.isNotBlank()
        return CaptureReadiness(
            hasValidAudioSource = hasSource,
            requiresSystemPromptOrSetup = false,
        )
    }

    /**
     * 纯会话状态机（可独立实例化用于单元测试）。
     */
    class SessionController {
        var suppressedAfterManualLocalStop: Boolean = false
            private set
        var attemptedInCurrentSession: Boolean = false
            private set
        var awaitingFirstDiscovery: Boolean = false
            private set
        var internalReturnPending: Boolean = false
            private set

        fun onManualLocalPlaybackStop() {
            suppressedAfterManualLocalStop = true
            attemptedInCurrentSession = true
            awaitingFirstDiscovery = false
        }

        fun onUserStartedCast() {
            suppressedAfterManualLocalStop = false
            attemptedInCurrentSession = true
            awaitingFirstDiscovery = false
        }

        fun onInternalSubPageLaunched() {
            internalReturnPending = true
        }

        fun beginFreshStandbySession() {
            if (internalReturnPending) return
            attemptedInCurrentSession = false
            awaitingFirstDiscovery = false
        }

        fun evaluateOnSessionEntry(input: EvaluationInput): Decision {
            if (internalReturnPending) {
                internalReturnPending = false
                return Decision.Skip(SkipReason.SUPPRESSED_INTERNAL_RETURN)
            }
            firstBlockingReason(input)?.let { reason ->
                if (reason != SkipReason.NOT_STANDBY &&
                    reason != SkipReason.SETTING_DISABLED &&
                    reason != SkipReason.PREVIEW_OR_AUTOMATION
                ) {
                    attemptedInCurrentSession = true
                }
                awaitingFirstDiscovery = false
                return Decision.Skip(reason)
            }
            if (input.restorableSpeakerIds.isEmpty()) {
                return if (!input.hasAnyCachedCastableDevices && input.hasLastSelectedSpeakerIds) {
                    awaitingFirstDiscovery = true
                    Decision.DeferUntilFirstDiscovery
                } else {
                    attemptedInCurrentSession = true
                    awaitingFirstDiscovery = false
                    Decision.Skip(SkipReason.NO_RESTORABLE_SPEAKERS)
                }
            }
            attemptedInCurrentSession = true
            awaitingFirstDiscovery = false
            return Decision.AutoConnect(input.restorableSpeakerIds)
        }

        fun evaluateAfterFirstDiscovery(input: EvaluationInput): Decision {
            if (!awaitingFirstDiscovery) {
                return Decision.Skip(SkipReason.ALREADY_ATTEMPTED_IN_SESSION)
            }
            awaitingFirstDiscovery = false
            firstBlockingReason(input)?.let { reason ->
                attemptedInCurrentSession = true
                return Decision.Skip(reason)
            }
            if (input.restorableSpeakerIds.isEmpty()) {
                attemptedInCurrentSession = true
                return Decision.Skip(SkipReason.NO_RESTORABLE_SPEAKERS)
            }
            attemptedInCurrentSession = true
            return Decision.AutoConnect(input.restorableSpeakerIds)
        }

        fun reset() {
            suppressedAfterManualLocalStop = false
            attemptedInCurrentSession = false
            awaitingFirstDiscovery = false
            internalReturnPending = false
        }

        private fun firstBlockingReason(input: EvaluationInput): SkipReason? = when {
            !input.settingEnabled -> SkipReason.SETTING_DISABLED
            input.isPreviewOrAutomation -> SkipReason.PREVIEW_OR_AUTOMATION
            input.isCastingOrConnecting -> SkipReason.NOT_STANDBY
            suppressedAfterManualLocalStop -> SkipReason.SUPPRESSED_AFTER_MANUAL_LOCAL_PLAYBACK
            attemptedInCurrentSession -> SkipReason.ALREADY_ATTEMPTED_IN_SESSION
            input.requiresSystemPromptOrSetup -> SkipReason.SYSTEM_PROMPT_REQUIRED
            !input.hasValidAudioSource -> SkipReason.MISSING_AUDIO_SOURCE
            else -> null
        }
    }
}

/**
 * 进程级共享防呆守卫：让 `MainActivity` 与 `QuickCastPanelActivity` 共享「手动切回本机播放」抑制态
 * 以及跨页面内部跳转抑制态（如从悬浮控制卡点击右上角按钮打开主界面时不误重连）。
 */
object AutoConnectSessionGuard {
    private val lock = Any()
    private val shared = AutoConnectLastSpeakersPolicy.SessionController()

    fun onManualLocalPlaybackStop() = synchronized(lock) { shared.onManualLocalPlaybackStop() }

    fun onUserStartedCast() = synchronized(lock) { shared.onUserStartedCast() }

    fun onInternalSubPageLaunched() = synchronized(lock) { shared.onInternalSubPageLaunched() }

    fun beginFreshStandbySession() = synchronized(lock) { shared.beginFreshStandbySession() }

    fun evaluateOnSessionEntry(
        input: AutoConnectLastSpeakersPolicy.EvaluationInput,
    ): AutoConnectLastSpeakersPolicy.Decision = synchronized(lock) {
        shared.evaluateOnSessionEntry(input)
    }

    fun evaluateAfterFirstDiscovery(
        input: AutoConnectLastSpeakersPolicy.EvaluationInput,
    ): AutoConnectLastSpeakersPolicy.Decision = synchronized(lock) {
        shared.evaluateAfterFirstDiscovery(input)
    }

    fun isSuppressedAfterManualLocalStop(): Boolean = synchronized(lock) {
        shared.suppressedAfterManualLocalStop
    }

    fun resetForTest() = synchronized(lock) { shared.reset() }
}
