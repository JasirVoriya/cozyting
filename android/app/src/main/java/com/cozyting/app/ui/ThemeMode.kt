package com.cozyting.app.ui

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import com.cozyting.app.R
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.update.UpdateChannel
import org.json.JSONObject

/**
 * 跨端主题模式（与 `design/tokens.json` 和后续 iOS SwiftUI 对齐）。
 */
enum class ThemeMode(val id: String, val labelZh: String, val labelRes: Int) {
    SYSTEM("system", "跟随系统", R.string.theme_system),
    LIGHT("light", "浅色", R.string.theme_light),
    DARK("dark", "深色", R.string.theme_dark),
    ;

    fun label(context: Context): String = context.getString(labelRes)

    companion object {
        fun fromId(raw: String?): ThemeMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: SYSTEM

        fun resolveIsDark(mode: ThemeMode, systemNight: Boolean): Boolean = when (mode) {
            SYSTEM -> systemNight
            LIGHT -> false
            DARK -> true
        }

        fun isSystemNight(context: Context): Boolean {
            val mask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            return mask == Configuration.UI_MODE_NIGHT_YES
        }

        /** 顶栏一键明暗快切：当前深色则切浅色，当前浅色则切深色。 */
        fun quickToggleTarget(currentIsDark: Boolean): ThemeMode =
            if (currentIsDark) LIGHT else DARK
    }
}

/**
 * 断连或手动停止投送后的音源播放行为（跨端 1:1 对齐 Apple `PostDisconnectPlaybackAction`）。
 * 拆分为两项独立偏好：
 * - 手动断开连接（`manual_disconnect_playback_action`）：默认 [RESUME_LOCAL]（切回本机继续播放）；
 * - 连接异常自动停投（`abnormal_disconnect_playback_action`）：默认 [PAUSE_PLAYBACK]（暂停播放，防夜间/公共场合外放）。
 *
 * 行为定义：
 * - [PAUSE_PLAYBACK]：停止投送并向当前活跃且正在播放的音源下发一次显式 PAUSE；
 * - [RESUME_LOCAL]：仅停止投送并释放本机静音/环回，让手机扬声器或已连接的蓝牙耳机直接继续出声。
 */
enum class PostDisconnectPlaybackAction(val id: String, val labelRes: Int) {
    PAUSE_PLAYBACK("pause_playback", R.string.settings_post_disconnect_pause),
    RESUME_LOCAL("resume_local", R.string.settings_post_disconnect_resume_local),
    ;

    fun label(context: Context): String = context.getString(labelRes)

    companion object {
        fun parseOrNull(raw: String?): PostDisconnectPlaybackAction? =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }

        fun fromId(
            raw: String?,
            default: PostDisconnectPlaybackAction = PAUSE_PLAYBACK,
        ): PostDisconnectPlaybackAction = parseOrNull(raw) ?: default
    }
}

/**
 * 应用级 UI 与投送偏好存储（供 MainActivity / SettingsActivity / AppPickerActivity 共享，
 * 并在不干扰 handleAutomation Intent 覆写的前提下保留用户选择）。
 */
class PrefsCastSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var themeMode: ThemeMode
        get() = ThemeMode.fromId(prefs.getString(KEY_THEME, ThemeMode.SYSTEM.id))
        set(value) = prefs.edit().putString(KEY_THEME, value.id).apply()

    var keepLocalOutput: Boolean
        get() = prefs.getBoolean(KEY_KEEP_LOCAL, false)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_LOCAL, value).apply()

    var autoDetectAudioSource: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DETECT_SOURCE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_DETECT_SOURCE, value).apply()

    /** 打开 App 或悬浮控制卡时自动连接上次音箱（严格默认关闭；老用户升级同样保持关闭）。 */
    var autoConnectLastSpeakers: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CONNECT_LAST_SPEAKERS, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CONNECT_LAST_SPEAKERS, value).apply()

    /**
     * 手动断开连接后的音源行为（默认切回本机播放）。
     * 兼容老版本单一键 `post_disconnect_playback_action`：新键未设置时若存在合法旧键则沿用旧值。
     */
    var manualDisconnectPlaybackAction: PostDisconnectPlaybackAction
        get() = PostDisconnectPlaybackAction.parseOrNull(prefs.getString(KEY_MANUAL_DISCONNECT_PLAYBACK_ACTION, null))
            ?: PostDisconnectPlaybackAction.parseOrNull(prefs.getString(KEY_POST_DISCONNECT_PLAYBACK_ACTION, null))
            ?: PostDisconnectPlaybackAction.RESUME_LOCAL
        set(value) = prefs.edit().putString(KEY_MANUAL_DISCONNECT_PLAYBACK_ACTION, value.id).apply()

    /**
     * 全员连接异常自动停投后的音源行为（默认暂停播放，防夜间/公共场合外放）。
     * 兼容老版本单一键 `post_disconnect_playback_action`：新键未设置时若存在合法旧键则沿用旧值。
     */
    var abnormalDisconnectPlaybackAction: PostDisconnectPlaybackAction
        get() = PostDisconnectPlaybackAction.parseOrNull(prefs.getString(KEY_ABNORMAL_DISCONNECT_PLAYBACK_ACTION, null))
            ?: PostDisconnectPlaybackAction.parseOrNull(prefs.getString(KEY_POST_DISCONNECT_PLAYBACK_ACTION, null))
            ?: PostDisconnectPlaybackAction.PAUSE_PLAYBACK
        set(value) = prefs.edit().putString(KEY_ABNORMAL_DISCONNECT_PLAYBACK_ACTION, value.id).apply()

    /** 投送期间新接入蓝牙媒体耳机时自动切回本机/耳机播放（严格默认关闭）。 */
    var autoSwitchOnBluetoothHeadphones: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SWITCH_ON_BLUETOOTH_HEADPHONES, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SWITCH_ON_BLUETOOTH_HEADPHONES, value).apply()

    /** Android 16+ 状态栏实时胶囊（默认开启，可一键关闭以恢复普通通知）。 */
    var liveUpdateCapsuleEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVE_UPDATE_CAPSULE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVE_UPDATE_CAPSULE_ENABLED, value).apply()

    /** 是否开启高音量保护（默认开启：从安全区跨过上限时弹窗二次确认）。 */
    var volumeGuardEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOLUME_GUARD_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_VOLUME_GUARD_ENABLED, value).apply()

    /** 安全音量上限百分比（默认 60%，合法范围 30..90）。 */
    var volumeGuardSafeLimit: Int
        get() = VolumeSafetyGuard.normalizeSafeLimit(
            prefs.getInt(KEY_VOLUME_GUARD_SAFE_LIMIT, VolumeSafetyGuard.DEFAULT_SAFE_LIMIT),
        )
        set(value) = prefs.edit()
            .putInt(KEY_VOLUME_GUARD_SAFE_LIMIT, VolumeSafetyGuard.normalizeSafeLimit(value))
            .apply()

    fun volumeGuardPolicy(): VolumeSafetyGuard.Policy =
        VolumeSafetyGuard.Policy(enabled = volumeGuardEnabled, safeLimit = volumeGuardSafeLimit)

    var showAllDiscovered: Boolean
        get() = prefs.getBoolean(KEY_SHOW_ALL, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_ALL, value).apply()

    /** "app" | "silent" */
    var sourceMode: String
        get() = prefs.getString(KEY_SOURCE_MODE, "app").orEmpty().ifBlank { "app" }
        set(value) = prefs.edit().putString(KEY_SOURCE_MODE, if (value == "silent") "silent" else "app").apply()

    /** 0 表示自动（5GHz 800ms / 其他 1000ms）。 */
    var delayMs: Int
        get() = prefs.getInt(KEY_DELAY_MS, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_DELAY_MS, value.coerceAtLeast(0)).apply()

    /** "" (自动) | "single_room" | "multi_room" | "stereo" */
    var refFunction: String
        get() = prefs.getString(KEY_REF_FUNC, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_REF_FUNC, value).apply()

    /** 0=auto, 1=legacy, 2=safety */
    var authMode: Int
        get() = prefs.getInt(KEY_AUTH_MODE, 0).coerceIn(0, 2)
        set(value) = prefs.edit().putInt(KEY_AUTH_MODE, value.coerceIn(0, 2)).apply()

    /**
     * Android 采集引擎模式：未手动设置时按系统版本自动选择默认模式
     * （Android 13+ 默认无感模式；Android 10–12 默认标准投屏模式）。
     */
    var captureEngineMode: CaptureEngineMode
        get() {
            val raw = prefs.getString(KEY_CAPTURE_ENGINE, null)
            return if (raw.isNullOrBlank()) {
                CaptureEngineMode.defaultForSdkInt(Build.VERSION.SDK_INT)
            } else {
                CaptureEngineMode.fromId(raw)
            }
        }
        set(value) = prefs.edit().putString(KEY_CAPTURE_ENGINE, value.id).apply()

    /** 无感模式作用域：single_app（默认单 App 隔离）| global_media（显式全局媒体）。 */
    var captureScopeMode: CaptureScopeMode
        get() = CaptureScopeMode.fromId(prefs.getString(KEY_CAPTURE_SCOPE, CaptureScopeMode.SINGLE_APP.id))
        set(value) = prefs.edit().putString(KEY_CAPTURE_SCOPE, value.id).apply()

    /** 无感模式授权点火方式：wireless_debug（默认内置无线调试）| shizuku | root。 */
    var shellAuthMethod: ShellAuthMethod
        get() = ShellAuthMethod.fromId(prefs.getString(KEY_SHELL_AUTH_METHOD, ShellAuthMethod.WIRELESS_DEBUG.id))
        set(value) = prefs.edit().putString(KEY_SHELL_AUTH_METHOD, value.id).apply()

    /** 是否在启动时每 24 小时自动检查一次公开更新清单（默认开启，可一键关闭实现 100% 零外网请求）。 */
    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean(KEY_UPDATE_AUTO_CHECK, true)
        set(value) = prefs.edit().putBoolean(KEY_UPDATE_AUTO_CHECK, value).apply()

    /** 用户显式选择的更新通道；留空表示跟随当前安装包类型（预览版跟预览、正式版跟稳定）。 */
    var updateChannelRaw: String
        get() = prefs.getString(KEY_UPDATE_CHANNEL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_UPDATE_CHANNEL, value.trim()).apply()

    fun resolvedUpdateChannel(currentVersionName: String): UpdateChannel =
        UpdateChannel.fromId(updateChannelRaw) ?: UpdateChannel.defaultForCurrentVersion(currentVersionName)

    /** 用户点击「跳过此版本」记录的 tag（如 v0.9.8）。 */
    var ignoredUpdateTag: String
        get() = prefs.getString(KEY_UPDATE_IGNORED_TAG, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_UPDATE_IGNORED_TAG, value.trim()).apply()

    /** 用户点击主界面更新轻提示条右侧 × 关闭的版本 tag（如 v0.9.8），重启后同版本不再反复弹出，新版本到来自动重新提醒。 */
    var dismissedUpdateBannerTag: String
        get() = prefs.getString(KEY_UPDATE_DISMISSED_BANNER_TAG, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_UPDATE_DISMISSED_BANNER_TAG, value.trim()).apply()

    /** 是否已将控制中心快捷磁贴添加到系统快捷面板（由 CastTileService 生命周期与 requestAddTileService 自动同步）。 */
    var qsTileAdded: Boolean
        get() = prefs.getBoolean(KEY_QS_TILE_ADDED, false)
        set(value) = prefs.edit().putBoolean(KEY_QS_TILE_ADDED, value).apply()

    /** 用户是否手动关闭了首页底部「添加到控制中心」轻引导条。 */
    var qsTileTipDismissed: Boolean
        get() = prefs.getBoolean(KEY_QS_TILE_TIP_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_QS_TILE_TIP_DISMISSED, value).apply()

    /** 独立成功启动投送会话的累计次数（纯本地状态，用于首页社区引导时机裁决）。 */
    var castSuccessCount: Int
        get() = prefs.getInt(KEY_CAST_SUCCESS_COUNT, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_CAST_SUCCESS_COUNT, value.coerceIn(0, MAX_CAST_SUCCESS_COUNT)).apply()

    /** 记录一次独立的成功投送会话启动（避免音量/延迟调整或同会话重连重复计数）。 */
    fun incrementCastSuccessCount(): Int {
        val next = (castSuccessCount + 1).coerceAtMost(MAX_CAST_SUCCESS_COUNT)
        castSuccessCount = next
        return next
    }

    /** 用户是否已关闭首页 QQ 用户群轻引导，或已从任意入口主动交互过 QQ 群弹窗。 */
    var qqGroupNudgeDismissed: Boolean
        get() = prefs.getBoolean(KEY_QQ_GROUP_NUDGE_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_QQ_GROUP_NUDGE_DISMISSED, value).apply()

    /** 持久化总音量（0..100）；未设置过时返回 [defaultVolume]。 */
    fun loadMasterVolume(defaultVolume: Int): Int {
        val raw = prefs.getInt(KEY_MASTER_VOLUME, UNSET_VOLUME)
        return if (raw == UNSET_VOLUME) defaultVolume.coerceIn(0, 100) else raw.coerceIn(0, 100)
    }

    fun saveMasterVolume(volume: Int) {
        prefs.edit().putInt(KEY_MASTER_VOLUME, volume.coerceIn(0, 100)).apply()
    }

    /** 按设备 ID 持久化的单音箱独立音量（0..100）。 */
    fun loadSpeakerVolumes(): Map<String, Int> {
        val raw = prefs.getString(KEY_SPEAKER_VOLUMES, null).orEmpty()
        if (raw.isBlank()) return emptyMap()
        val out = linkedMapOf<String, Int>()
        runCatching {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val id = keys.next().trim()
                if (id.isEmpty()) continue
                val v = obj.optInt(id, UNSET_VOLUME)
                if (v in 0..100) out[id] = v
            }
        }
        return out
    }

    fun saveSpeakerVolume(deviceId: String, volume: Int) {
        val id = deviceId.trim()
        if (id.isEmpty()) return
        val updated = LinkedHashMap(loadSpeakerVolumes())
        updated.remove(id)
        updated[id] = volume.coerceIn(0, 100)
        saveSpeakerVolumes(updated)
    }

    fun saveSpeakerVolumes(volumes: Map<String, Int>) {
        val trimmed = linkedMapOf<String, Int>()
        volumes.entries.forEach { (rawId, v) ->
            val id = rawId.trim()
            if (id.isNotEmpty()) {
                trimmed[id] = v.coerceIn(0, 100)
            }
        }
        val capped = if (trimmed.size > MAX_SPEAKER_VOLUMES) {
            trimmed.entries.drop(trimmed.size - MAX_SPEAKER_VOLUMES)
        } else {
            trimmed.entries
        }
        val obj = JSONObject()
        capped.forEach { (id, v) -> obj.put(id, v) }
        prefs.edit().putString(KEY_SPEAKER_VOLUMES, obj.toString()).apply()
    }

    var lastUpdateCheckMs: Long
        get() = prefs.getLong(KEY_UPDATE_LAST_CHECK_MS, 0L).coerceAtLeast(0L)
        set(value) = prefs.edit().putLong(KEY_UPDATE_LAST_CHECK_MS, value.coerceAtLeast(0L)).apply()

    var updateEtag: String
        get() = prefs.getString(KEY_UPDATE_ETAG, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_UPDATE_ETAG, value).apply()

    var cachedUpdateManifestJson: String
        get() = prefs.getString(KEY_UPDATE_CACHED_JSON, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_UPDATE_CACHED_JSON, value).apply()

    fun isDark(context: Context): Boolean =
        ThemeMode.resolveIsDark(themeMode, ThemeMode.isSystemNight(context))

    var appLanguage: AppLanguage
        get() = AppLanguage.fromId(prefs.getString(KEY_APP_LANGUAGE, AppLanguage.SYSTEM.id))
        set(value) = prefs.edit().putString(KEY_APP_LANGUAGE, value.id).apply()

    companion object {
        internal const val PREFS = "cozyting_ui_settings"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_KEEP_LOCAL = "keep_local_output"
        private const val KEY_AUTO_DETECT_SOURCE = "auto_detect_audio_source"
        private const val KEY_AUTO_CONNECT_LAST_SPEAKERS = "auto_connect_last_speakers"
        internal const val KEY_POST_DISCONNECT_PLAYBACK_ACTION = "post_disconnect_playback_action"
        internal const val KEY_MANUAL_DISCONNECT_PLAYBACK_ACTION = "manual_disconnect_playback_action"
        internal const val KEY_ABNORMAL_DISCONNECT_PLAYBACK_ACTION = "abnormal_disconnect_playback_action"
        internal const val KEY_AUTO_SWITCH_ON_BLUETOOTH_HEADPHONES = "auto_switch_on_bluetooth_headphones"
        internal const val KEY_LIVE_UPDATE_CAPSULE_ENABLED = "live_update_capsule_enabled"
        private const val KEY_VOLUME_GUARD_ENABLED = "volume_guard_enabled"
        private const val KEY_VOLUME_GUARD_SAFE_LIMIT = "volume_guard_safe_limit"
        private const val KEY_SHOW_ALL = "show_all_discovered"
        private const val KEY_SOURCE_MODE = "source_mode"
        private const val KEY_DELAY_MS = "delay_ms"
        private const val KEY_REF_FUNC = "ref_function"
        private const val KEY_AUTH_MODE = "auth_mode"
        private const val KEY_CAPTURE_ENGINE = "capture_engine_mode"
        private const val KEY_CAPTURE_SCOPE = "capture_scope_mode"
        private const val KEY_SHELL_AUTH_METHOD = "shell_auth_method"
        private const val KEY_UPDATE_AUTO_CHECK = "update_auto_check"
        private const val KEY_UPDATE_CHANNEL = "update_channel"
        private const val KEY_UPDATE_IGNORED_TAG = "update_ignored_tag"
        private const val KEY_UPDATE_DISMISSED_BANNER_TAG = "update_dismissed_banner_tag"
        private const val KEY_QS_TILE_ADDED = "qs_tile_added"
        private const val KEY_QS_TILE_TIP_DISMISSED = "qs_tile_tip_dismissed"
        private const val KEY_CAST_SUCCESS_COUNT = "cast_success_count"
        private const val KEY_QQ_GROUP_NUDGE_DISMISSED = "qq_group_nudge_dismissed"
        private const val MAX_CAST_SUCCESS_COUNT = 1_000_000
        private const val KEY_MASTER_VOLUME = "master_volume"
        private const val KEY_SPEAKER_VOLUMES = "speaker_volumes_json"
        private const val UNSET_VOLUME = -1
        private const val MAX_SPEAKER_VOLUMES = 32
        private const val KEY_UPDATE_LAST_CHECK_MS = "update_last_check_ms"
        private const val KEY_UPDATE_ETAG = "update_etag"
        private const val KEY_UPDATE_CACHED_JSON = "update_cached_manifest_json"
    }
}
