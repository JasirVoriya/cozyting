package com.cozyting.app.diag

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.cozyting.app.CastService
import com.cozyting.app.capture.CaptureEngineCapabilities
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.PrefsTargetAppStore
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.capture.SilenceRecoveryAction
import com.cozyting.app.capture.shell.PairingNotificationGuide
import com.cozyting.app.capture.shell.ShizukuAuthClient
import com.cozyting.app.compat.NotificationPermissionCompat
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.PrefsCastSettingsStore
import java.util.Locale

/**
 * 反馈附件与本地导出日志顶部的隐私安全「应用设置与运行状态快照」。
 *
 * 严格隐私红线：
 * - 绝不包含 Wi-Fi SSID、BSSID、MAC 地址、公网/局域网 IP、设备序列号/IMEI、密钥/证书、已安装应用列表或用户账号标识；
 * - 无线调试配对、权限、网络、VPN 与失败状态均仅记录布尔值或受控枚举；
 * - 单 App 模式下仅记录当前选中的单个合法包名（与运行日志一致），不输出签名摘要或常用/已装列表。
 */
data class FeedbackDiagnosticsSnapshot(
    // Capture & Auth
    val captureEngine: String,
    val seamlessAuthMethod: String,
    val shizukuInstalled: Boolean,
    val shizukuBinderAlive: Boolean,
    val shizukuPermissionGranted: Boolean,
    val wirelessAdbPairedCached: Boolean,
    // Playback & Audio
    val playbackDelayMs: Int,
    val localMuteMode: String,
    val localMuteRuntimeStatus: String,
    val volumeGuardEnabled: Boolean,
    val volumeGuardSafeLimit: Int,
    val sourceMode: String,
    val selectedTargetPackage: String,
    val autoDetectAudioSource: Boolean,
    val manualDisconnectPlaybackAction: String,
    val abnormalDisconnectPlaybackAction: String,
    val autoSwitchOnBluetoothHeadphones: Boolean,
    val liveUpdateCapsuleEnabled: Boolean,
    // Discovery & UI
    val showAllDiscovered: Boolean,
    val appLanguage: String,
    val themeMode: String,
    // Permissions & Environment
    val permRecordAudio: Boolean,
    val permPostNotifications: Boolean,
    val permNotificationListener: Boolean,
    val batteryOptimizationExempt: Boolean,
    val networkWifiConnected: Boolean,
    val vpnActive: Boolean,
    // Live Cast State
    val castRunning: Boolean,
    val castPaused: Boolean,
    val activeSpeakerCount: Int,
    val activeCastEngine: String,
    val activeCastScope: String,
    val lastFailPresent: Boolean,
    val silenceRecoveryActive: Boolean,
    val silenceRecoveryAction: String,
    val silenceRecoveryPhase: String,
    val silenceRecoveryAttempts: String,
) {
    fun formatSnapshotSection(): String = buildString {
        appendLine(SECTION_HEADER)
        appendLine("capture_engine: $captureEngine")
        appendLine("seamless_auth_method: $seamlessAuthMethod")
        appendLine("shizuku_installed: $shizukuInstalled")
        appendLine("shizuku_binder_alive: $shizukuBinderAlive")
        appendLine("shizuku_permission_granted: $shizukuPermissionGranted")
        appendLine("wireless_adb_paired_cached: $wirelessAdbPairedCached")
        appendLine("playback_delay_ms: ${formatPlaybackDelay(playbackDelayMs)}")
        appendLine("local_mute_mode: $localMuteMode")
        appendLine("local_mute_runtime_status: $localMuteRuntimeStatus")
        appendLine("volume_guard_enabled: $volumeGuardEnabled")
        appendLine("volume_guard_safe_limit: $volumeGuardSafeLimit")
        appendLine("source_mode: $sourceMode")
        if (sourceMode == SOURCE_MODE_SINGLE_APP) {
            appendLine("selected_target_package: ${sanitizeTargetPackage(selectedTargetPackage)}")
        }
        appendLine("auto_detect_audio_source: $autoDetectAudioSource")
        appendLine("manual_disconnect_playback_action: $manualDisconnectPlaybackAction")
        appendLine("abnormal_disconnect_playback_action: $abnormalDisconnectPlaybackAction")
        appendLine("auto_switch_on_bluetooth_headphones: $autoSwitchOnBluetoothHeadphones")
        appendLine("live_update_capsule_enabled: $liveUpdateCapsuleEnabled")
        appendLine("show_all_discovered: $showAllDiscovered")
        appendLine("app_language: $appLanguage")
        appendLine("theme_mode: $themeMode")
        appendLine("perm_record_audio: $permRecordAudio")
        appendLine("perm_post_notifications: $permPostNotifications")
        appendLine("perm_notification_listener: $permNotificationListener")
        appendLine("battery_optimization_exempt: $batteryOptimizationExempt")
        appendLine("network_wifi_connected: $networkWifiConnected")
        appendLine("vpn_active: $vpnActive")
        appendLine("cast_running: $castRunning")
        appendLine("active_speaker_count: ${activeSpeakerCount.coerceAtLeast(0)}")
        if (castRunning) {
            appendLine("cast_paused: $castPaused")
            appendLine("active_cast_engine: $activeCastEngine")
            appendLine("active_cast_scope: $activeCastScope")
        }
        appendLine("last_fail_present: $lastFailPresent")
        appendLine("silence_recovery_active: $silenceRecoveryActive")
        appendLine("silence_recovery_action: $silenceRecoveryAction")
        appendLine("silence_recovery_phase: $silenceRecoveryPhase")
        appendLine("silence_recovery_attempts: $silenceRecoveryAttempts")
    }.trimEnd()

    companion object {
        const val SECTION_HEADER = "=== App Settings & Runtime Snapshot ==="
        const val ENGINE_SEAMLESS = "seamless"
        const val ENGINE_COMPATIBILITY = "compatibility"
        const val AUTH_WIRELESS_ADB = "wireless_adb"
        const val AUTH_SHIZUKU = "shizuku"
        const val AUTH_ROOT = "root"
        const val SOURCE_MODE_SINGLE_APP = "single_app"
        const val SOURCE_MODE_GLOBAL_MEDIA = "global_media"
        const val SOURCE_MODE_SILENT = "silent"
        const val MUTE_KEEP_LOCAL = "keep_local"
        const val MUTE_ISOLATED_SINGLE_APP = "isolated_single_app"
        const val MUTE_LOCAL_STREAM = "mute_local_stream"
        const val TARGET_NONE = "none"

        private val PACKAGE_NAME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$""")
        private const val MAX_PACKAGE_NAME_LEN = 128

        fun capture(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): FeedbackDiagnosticsSnapshot {
            val appCtx = context.applicationContext ?: context
            val settings = PrefsCastSettingsStore(appCtx)
            val targetStore = PrefsTargetAppStore(appCtx)

            val engineMode = settings.captureEngineMode
            val scopeMode = settings.captureScopeMode
            val authMethod = settings.shellAuthMethod
            val caps = CaptureEngineCapabilities.forSdkInt(sdkInt)

            val shizukuStatus = runCatching { ShizukuAuthClient.queryStatus(appCtx) }.getOrNull()
            val shizukuInstalled = runCatching { ShizukuAuthClient.isShizukuInstalled(appCtx) }
                .getOrDefault(shizukuStatus?.status != null && shizukuStatus.status != ShizukuAuthClient.Status.NOT_INSTALLED)
            val shizukuBinderAlive = shizukuStatus?.binderReady == true
            val shizukuPermissionGranted = shizukuStatus?.permissionGranted == true
            val wirelessAdbPaired = runCatching {
                PairingNotificationGuide.keyStore(appCtx).isPaired()
            }.getOrDefault(false)

            val resolvedSourceMode = resolveSourceMode(settings.sourceMode, scopeMode)
            val rawTargetPkg = if (resolvedSourceMode == SOURCE_MODE_SINGLE_APP) {
                CastService.targetPackage.takeIf { CastService.running.get() && it.isNotBlank() }
                    ?: runCatching { targetStore.loadSelection()?.packageName }.getOrNull().orEmpty()
            } else {
                ""
            }

            val permRecordAudio = runCatching {
                appCtx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)

            val permPostNotifications = runCatching {
                if (NotificationPermissionCompat.shouldRequest(sdkInt)) {
                    appCtx.checkSelfPermission(NotificationPermissionCompat.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                } else {
                    appCtx.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() ?: true
                }
            }.getOrDefault(false)

            val permNotificationListener = runCatching {
                val enabled = Settings.Secure.getString(appCtx.contentResolver, "enabled_notification_listeners").orEmpty()
                enabled.split(':').any { entry ->
                    entry.trim().startsWith("${appCtx.packageName}/")
                }
            }.getOrDefault(false)

            val batteryExempt = runCatching {
                appCtx.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(appCtx.packageName) ?: false
            }.getOrDefault(false)

            val (wifiConnected, vpnActive) = queryNetworkFlags(appCtx)

            val castRunning = CastService.running.get()
            val activeSpeakerCount = if (castRunning) {
                runCatching { CastService.activeReceiverIps().size }.getOrDefault(0)
            } else {
                0
            }
            val recovery = CastService.silenceRecoveryState

            return FeedbackDiagnosticsSnapshot(
                captureEngine = formatEngineMode(engineMode),
                seamlessAuthMethod = formatAuthMethod(authMethod),
                shizukuInstalled = shizukuInstalled,
                shizukuBinderAlive = shizukuBinderAlive,
                shizukuPermissionGranted = shizukuPermissionGranted,
                wirelessAdbPairedCached = wirelessAdbPaired,
                playbackDelayMs = settings.delayMs,
                localMuteMode = resolveLocalMuteMode(
                    keepLocalOutput = settings.keepLocalOutput,
                    engineMode = engineMode,
                    scopeMode = scopeMode,
                    supportsTrueSingleAppMute = caps.supportsTrueSingleAppLocalMute,
                ),
                localMuteRuntimeStatus = CastService.localMuteStatus.name,
                volumeGuardEnabled = settings.volumeGuardEnabled,
                volumeGuardSafeLimit = settings.volumeGuardSafeLimit,
                sourceMode = resolvedSourceMode,
                selectedTargetPackage = sanitizeTargetPackage(rawTargetPkg),
                autoDetectAudioSource = settings.autoDetectAudioSource,
                manualDisconnectPlaybackAction = settings.manualDisconnectPlaybackAction.id,
                abnormalDisconnectPlaybackAction = settings.abnormalDisconnectPlaybackAction.id,
                autoSwitchOnBluetoothHeadphones = settings.autoSwitchOnBluetoothHeadphones,
                liveUpdateCapsuleEnabled = settings.liveUpdateCapsuleEnabled,
                showAllDiscovered = settings.showAllDiscovered,
                appLanguage = AppLocaleManager.readSelectedLanguage(appCtx).id,
                themeMode = settings.themeMode.id,
                permRecordAudio = permRecordAudio,
                permPostNotifications = permPostNotifications,
                permNotificationListener = permNotificationListener,
                batteryOptimizationExempt = batteryExempt,
                networkWifiConnected = wifiConnected,
                vpnActive = vpnActive,
                castRunning = castRunning,
                castPaused = castRunning && CastService.paused,
                activeSpeakerCount = activeSpeakerCount,
                activeCastEngine = formatEngineMode(CastService.activeEngineMode),
                activeCastScope = formatScopeMode(CastService.activeScopeMode),
                lastFailPresent = CastService.lastFailMessage.isNotBlank(),
                silenceRecoveryActive = recovery.active,
                silenceRecoveryAction = formatRecoveryAction(recovery.action),
                silenceRecoveryPhase = recovery.phase.trim().ifBlank { "none" },
                silenceRecoveryAttempts = "${recovery.autoRebuildAttempts}/${recovery.maxAutoRebuildAttempts}",
            )
        }

        fun buildFeedbackHeader(env: DeviceEnvInfo, snapshot: FeedbackDiagnosticsSnapshot): String {
            return buildString {
                appendLine("=== CozyTing Feedback Attachment ===")
                appendLine("app_version: ${env.appVersion} (${env.appVersionCode})")
                appendLine("device_name: ${env.displayDeviceName}")
                appendLine("market_name: ${env.marketName.ifBlank { "-" }}")
                appendLine("brand/model: ${env.brand} / ${env.modelCode}")
                appendLine("oem_rom: ${env.oemRomLabel}")
                appendLine("android: ${env.androidRelease} (API ${env.androidSdk})")
                appendLine("build_display: ${env.buildDisplay}")
                appendLine()
                appendLine(snapshot.formatSnapshotSection())
            }.trimEnd()
        }

        internal fun formatEngineMode(mode: CaptureEngineMode): String = when (mode) {
            CaptureEngineMode.WIRELESS_DEBUG -> ENGINE_SEAMLESS
            CaptureEngineMode.STANDARD -> ENGINE_COMPATIBILITY
        }

        internal fun formatAuthMethod(method: ShellAuthMethod): String = when (method) {
            ShellAuthMethod.WIRELESS_DEBUG -> AUTH_WIRELESS_ADB
            ShellAuthMethod.SHIZUKU -> AUTH_SHIZUKU
            ShellAuthMethod.ROOT -> AUTH_ROOT
        }

        internal fun formatScopeMode(scope: CaptureScopeMode): String = when (scope) {
            CaptureScopeMode.SINGLE_APP -> SOURCE_MODE_SINGLE_APP
            CaptureScopeMode.GLOBAL_MEDIA -> SOURCE_MODE_GLOBAL_MEDIA
        }

        internal fun resolveSourceMode(rawSourceMode: String, scopeMode: CaptureScopeMode): String = when {
            rawSourceMode.equals("silent", ignoreCase = true) -> SOURCE_MODE_SILENT
            scopeMode == CaptureScopeMode.GLOBAL_MEDIA -> SOURCE_MODE_GLOBAL_MEDIA
            else -> SOURCE_MODE_SINGLE_APP
        }

        internal fun resolveLocalMuteMode(
            keepLocalOutput: Boolean,
            engineMode: CaptureEngineMode,
            scopeMode: CaptureScopeMode,
            supportsTrueSingleAppMute: Boolean,
        ): String = when {
            keepLocalOutput -> MUTE_KEEP_LOCAL
            engineMode == CaptureEngineMode.WIRELESS_DEBUG &&
                scopeMode == CaptureScopeMode.SINGLE_APP &&
                supportsTrueSingleAppMute -> MUTE_ISOLATED_SINGLE_APP
            else -> MUTE_LOCAL_STREAM
        }

        internal fun formatPlaybackDelay(delayMs: Int): String =
            if (delayMs <= 0) "0 (auto)" else delayMs.toString()

        internal fun formatRecoveryAction(action: SilenceRecoveryAction): String =
            action.name.lowercase(Locale.US)

        /**
         * 仅允许单个合法 Android 包名；任何非法字符、空白或疑似敏感内容一律归一为 `none`。
         */
        internal fun sanitizeTargetPackage(raw: String?): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.length > MAX_PACKAGE_NAME_LEN) return TARGET_NONE
            return if (PACKAGE_NAME_REGEX.matches(trimmed)) trimmed else TARGET_NONE
        }

        private fun queryNetworkFlags(context: Context): Pair<Boolean, Boolean> {
            return runCatching {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                    ?: return@runCatching (false to false)
                val activeNetwork = cm.activeNetwork ?: return@runCatching (false to false)
                val caps = cm.getNetworkCapabilities(activeNetwork) ?: return@runCatching (false to false)
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                wifi to vpn
            }.getOrDefault(false to false)
        }
    }
}
