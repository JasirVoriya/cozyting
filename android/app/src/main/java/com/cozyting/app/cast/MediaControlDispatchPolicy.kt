package com.cozyting.app.cast

import android.media.session.PlaybackState
import android.view.KeyEvent

/**
 * 纯 Kotlin 播控指令路由策略：
 * - 对导出 AndroidX Media3 `MediaSessionService` / `MediaLibraryService` 的会话，优先通过
 *   `MediaController.dispatchMediaButtonEvent` 下发显式媒体按键（规避 Media3 1.11.0–1.11.1
 *   `MediaSessionLegacyStub` 在 Android 11+ 包可见性受限时静默丢弃 `transportControls` 的问题）；
 *   若 `dispatchMediaButtonEvent` 返回 `false`，立即回退 `transportControls`。
 * - 对常规播放器（如汽水音乐、QQ 音乐、网易云音乐）保持 `transportControls` 为主路径：
 *   - 切歌（`SKIP_NEXT` / `SKIP_PREVIOUS`）绝不追加延迟补发，避免双发误切两首；
 *   - 播放/暂停（`PLAY` / `PAUSE`）在短超时内未观测到目标播放态变化时，仅允许补发一次幂等的显式
 *     `KEYCODE_MEDIA_PLAY` / `KEYCODE_MEDIA_PAUSE`（绝不使用 `KEYCODE_MEDIA_PLAY_PAUSE`，
 *     避免 Media3 300ms 双击判停延迟与状态翻转误伤）。
 */
object MediaControlDispatchPolicy {
    val MEDIA3_SERVICE_ACTIONS: List<String> = listOf(
        "androidx.media3.session.MediaSessionService",
        "androidx.media3.session.MediaLibraryService",
    )

    const val PLAY_PAUSE_FALLBACK_DELAY_MS: Long = 400L

    enum class ControlAction(
        val logName: String,
        val mediaKeyCode: Int,
        val supportsDelayedPlayPauseFallback: Boolean,
    ) {
        PLAY(
            logName = "play",
            mediaKeyCode = KeyEvent.KEYCODE_MEDIA_PLAY,
            supportsDelayedPlayPauseFallback = true,
        ),
        PAUSE(
            logName = "pause",
            mediaKeyCode = KeyEvent.KEYCODE_MEDIA_PAUSE,
            supportsDelayedPlayPauseFallback = true,
        ),
        SKIP_NEXT(
            logName = "skip_next",
            mediaKeyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
            supportsDelayedPlayPauseFallback = false,
        ),
        SKIP_PREVIOUS(
            logName = "skip_previous",
            mediaKeyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            supportsDelayedPlayPauseFallback = false,
        ),
    }

    enum class DispatchChannel(val logName: String) {
        TRANSPORT_CONTROLS("transport"),
        MEDIA_BUTTON("media_button"),
    }

    enum class DispatchOutcome(val logName: String) {
        TRANSPORT_SENT("transport"),
        MEDIA_BUTTON_SENT("media_button"),
        MEDIA_BUTTON_FAILED_TRANSPORT_FALLBACK("media_button_false->transport"),
    }

    data class DispatchPlan(
        val action: ControlAction,
        val primaryChannel: DispatchChannel,
        val fallbackOnPrimaryFailure: DispatchChannel?,
        val delayedFallbackChannel: DispatchChannel?,
        val delayedFallbackDelayMs: Long,
    )

    data class PendingPlayPauseFallback(
        val generation: Long,
        val tokenKey: String,
        val packageName: String,
        val action: ControlAction,
        val initialPlaybackState: Int?,
    )

    fun isPlayingPlaybackState(state: Int?): Boolean =
        state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

    fun resolvePlayPauseAction(playbackState: Int?): ControlAction =
        if (isPlayingPlaybackState(playbackState)) ControlAction.PAUSE else ControlAction.PLAY

    fun planDispatch(
        action: ControlAction,
        isMedia3ServiceSession: Boolean,
    ): DispatchPlan {
        if (isMedia3ServiceSession) {
            return DispatchPlan(
                action = action,
                primaryChannel = DispatchChannel.MEDIA_BUTTON,
                fallbackOnPrimaryFailure = DispatchChannel.TRANSPORT_CONTROLS,
                delayedFallbackChannel = null,
                delayedFallbackDelayMs = 0L,
            )
        }
        val delayedChannel = if (action.supportsDelayedPlayPauseFallback) {
            DispatchChannel.MEDIA_BUTTON
        } else {
            null
        }
        return DispatchPlan(
            action = action,
            primaryChannel = DispatchChannel.TRANSPORT_CONTROLS,
            fallbackOnPrimaryFailure = null,
            delayedFallbackChannel = delayedChannel,
            delayedFallbackDelayMs = if (delayedChannel != null) PLAY_PAUSE_FALLBACK_DELAY_MS else 0L,
        )
    }

    fun executeImmediate(
        plan: DispatchPlan,
        sendTransport: (ControlAction) -> Unit,
        sendMediaButton: (Int) -> Boolean,
    ): DispatchOutcome = when (plan.primaryChannel) {
        DispatchChannel.MEDIA_BUTTON -> {
            if (sendMediaButton(plan.action.mediaKeyCode)) {
                DispatchOutcome.MEDIA_BUTTON_SENT
            } else if (plan.fallbackOnPrimaryFailure == DispatchChannel.TRANSPORT_CONTROLS) {
                sendTransport(plan.action)
                DispatchOutcome.MEDIA_BUTTON_FAILED_TRANSPORT_FALLBACK
            } else {
                DispatchOutcome.MEDIA_BUTTON_SENT
            }
        }
        DispatchChannel.TRANSPORT_CONTROLS -> {
            sendTransport(plan.action)
            DispatchOutcome.TRANSPORT_SENT
        }
    }

    fun hasObservedExpectedPlayPauseTransition(
        action: ControlAction,
        currentPlaybackState: Int?,
    ): Boolean = when (action) {
        ControlAction.PAUSE -> !isPlayingPlaybackState(currentPlaybackState)
        ControlAction.PLAY ->
            isPlayingPlaybackState(currentPlaybackState) ||
                currentPlaybackState == PlaybackState.STATE_CONNECTING
        ControlAction.SKIP_NEXT,
        ControlAction.SKIP_PREVIOUS,
        -> false
    }

    fun shouldCancelDelayedPlayPauseFallback(
        pending: PendingPlayPauseFallback,
        eventTokenKey: String,
        newPlaybackState: Int?,
    ): Boolean {
        if (eventTokenKey != pending.tokenKey) return false
        return hasObservedExpectedPlayPauseTransition(pending.action, newPlaybackState)
    }

    fun shouldFireDelayedPlayPauseFallback(
        pending: PendingPlayPauseFallback,
        activeGeneration: Long,
        currentTokenKey: String?,
        currentPlaybackState: Int?,
    ): Boolean {
        if (pending.generation != activeGeneration) return false
        if (!pending.action.supportsDelayedPlayPauseFallback) return false
        if (currentTokenKey == null || currentTokenKey != pending.tokenKey) return false
        return !hasObservedExpectedPlayPauseTransition(pending.action, currentPlaybackState)
    }
}
