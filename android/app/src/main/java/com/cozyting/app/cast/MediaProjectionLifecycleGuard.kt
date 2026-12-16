package com.cozyting.app.cast

/**
 * 保护 [android.media.projection.MediaProjection.Callback.onStop] 免受正常停投时自触发的误报撤销。
 *
 * Android 在应用主动调用 `MediaProjection.stop()` 时，仍可能向注册的 `Handler` 异步投递 `onStop()`。
 * 通过单调递增的注册代次（token）与主动停投状态标记，确保：
 * - 主动停投（[beginIntentionalStop]）或会话已非运行状态时，`onStop()` 一律忽略，
 *   不记录误报撤销日志，也不覆写 `lastFailMessage`；
 * - 过期代次的延迟 `onStop()` 不会误伤后续新建的投送会话；
 * - 仅当当前活跃代次仍在投送中且未进入主动停投时，才裁决为真实外部撤销，且同一代次幂等只触发一次。
 */
class MediaProjectionLifecycleGuard {
    enum class IgnoreReason {
        INTENTIONAL_STOP,
        SESSION_NOT_RUNNING,
        STALE_OR_ALREADY_HANDLED,
    }

    sealed class StopCallbackDecision {
        object HandleExternalRevocation : StopCallbackDecision()
        data class Ignore(val reason: IgnoreReason) : StopCallbackDecision()
    }

    private val lock = Any()
    private var nextToken: Long = 0L
    private var activeToken: Long = 0L
    private var intentionalStopping: Boolean = false

    /** 注册新的 `MediaProjection.Callback` 前调用，返回本次注册的唯一代次 token。 */
    fun registerProjection(): Long = synchronized(lock) {
        nextToken += 1L
        activeToken = nextToken
        intentionalStopping = false
        activeToken
    }

    /** 主动进入停投清理（如 `ACTION_STOP`、`onDestroy`、内部错误或定时停止）时调用。 */
    fun beginIntentionalStop() = synchronized(lock) {
        intentionalStopping = true
        activeToken = 0L
    }

    /** 重置状态（例如启动前校验失败提前退出）。 */
    fun reset() = synchronized(lock) {
        intentionalStopping = false
        activeToken = 0L
    }

    /**
     * 收到 `MediaProjection.Callback.onStop()` 时裁决是否属于真实外部撤销。
     */
    fun onProjectionCallbackStop(token: Long, isSessionRunning: Boolean): StopCallbackDecision =
        synchronized(lock) {
            if (intentionalStopping) {
                return StopCallbackDecision.Ignore(IgnoreReason.INTENTIONAL_STOP)
            }
            if (token <= 0L || token != activeToken) {
                return StopCallbackDecision.Ignore(IgnoreReason.STALE_OR_ALREADY_HANDLED)
            }
            if (!isSessionRunning) {
                activeToken = 0L
                return StopCallbackDecision.Ignore(IgnoreReason.SESSION_NOT_RUNNING)
            }
            activeToken = 0L
            StopCallbackDecision.HandleExternalRevocation
        }
}
