package com.cozyting.app.cast

/**
 * 投送停投触发源常量与诊断日志格式化。
 *
 * 用于在 `cast_ops.log` / `runtime.log` 中明确区分：
 * - 用户/调用方主动停投（`ACTION_STOP`：主界面 / 快捷控制卡 / 通知栏 / 自动化 / 未指定）
 * - 系统销毁前台服务（`onDestroy`）
 * - 系统外部撤销 `MediaProjection`（`MediaProjection.Callback.onStop`）
 * - 内部失败或定时结束停投
 */
object CastStopDiagnostics {
    const val SOURCE_MAIN_UI = "main_ui"
    const val SOURCE_QUICK_PANEL = "quick_panel"
    const val SOURCE_NOTIFICATION = "notification"
    const val SOURCE_AUTOMATION = "automation"
    const val SOURCE_UNSPECIFIED = "unspecified"

    const val TRIGGER_ACTION_STOP = "action_stop"
    const val TRIGGER_ON_DESTROY = "on_destroy"
    const val TRIGGER_MEDIA_PROJECTION_REVOKED = "media_projection_revoked"
    const val TRIGGER_CAPTURE_START_FAILED = "capture_start_failed"
    const val TRIGGER_CONNECT_FAILED = "connect_failed"
    const val TRIGGER_TIMER_EXPIRED = "timer_expired"
    const val TRIGGER_HOT_SWITCH_FAILED = "hot_switch_failed"
    const val TRIGGER_CAPTURE_FATAL_ERROR = "capture_fatal_error"
    const val TRIGGER_ALL_RECEIVERS_ERROR = "all_receivers_error"
    const val TRIGGER_BLUETOOTH_HEADPHONES_CONNECTED = "bluetooth_headphones_connected"

    private val KNOWN_ACTION_STOP_SOURCES = setOf(
        SOURCE_MAIN_UI,
        SOURCE_QUICK_PANEL,
        SOURCE_NOTIFICATION,
        SOURCE_AUTOMATION,
        SOURCE_UNSPECIFIED,
    )

    /**
     * 归一化 `ACTION_STOP` 的调用方标记，防止外部或异常 Intent extra 污染日志。
     */
    fun normalizeActionStopSource(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        return if (trimmed in KNOWN_ACTION_STOP_SOURCES) trimmed else SOURCE_UNSPECIFIED
    }

    fun actionStopTriggerLabel(source: String): String =
        "$TRIGGER_ACTION_STOP:${normalizeActionStopSource(source)}"

    fun actionStopEvent(source: String, running: Boolean): String {
        val normalized = normalizeActionStopSource(source)
        return "收到停投请求[trigger=$TRIGGER_ACTION_STOP, source=$normalized, running=$running]"
    }

    fun onDestroyActiveEvent(): String =
        "服务被系统销毁[trigger=$TRIGGER_ON_DESTROY, running=true]，正在停止投送"

    fun externalRevocationEvent(): String =
        "MediaProjection 已停止/撤销[trigger=$TRIGGER_MEDIA_PROJECTION_REVOKED]，正在清理"

    fun stopCleanupEvent(trigger: String): String =
        "停止投送并清理资源[trigger=$trigger]"
}
