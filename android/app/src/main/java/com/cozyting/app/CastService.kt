package com.cozyting.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import androidx.core.content.ContextCompat
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.cozyting.app.diag.AppLog
import com.cozyting.app.diag.CastLifecycleTelemetry
import com.cozyting.app.capture.AndroidPackageIdentityLookup
import com.cozyting.app.capture.AudioCaptureBackend
import com.cozyting.app.capture.AutoSourceSelectionPolicy
import com.cozyting.app.capture.CaptureEngineCapabilities
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureFailReason
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.CaptureTargetResolver
import com.cozyting.app.capture.CaptureTargetResult
import com.cozyting.app.capture.MediaProjectionBackend
import com.cozyting.app.capture.PackageIdentityLookup
import com.cozyting.app.capture.PcmProbe
import com.cozyting.app.capture.PrefsTargetAppStore
import com.cozyting.app.capture.ProjectionSessionPolicy
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.capture.SilenceRecoveryAction
import com.cozyting.app.capture.SilenceRecoveryPolicy
import com.cozyting.app.capture.SilenceRecoverySnapshot
import com.cozyting.app.capture.TargetAppSelection
import com.cozyting.app.capture.shell.PairingNotificationGuide
import com.cozyting.app.capture.shell.ShellCaptureBackend
import com.cozyting.app.capture.shell.ShizukuAuthClient
import com.cozyting.app.cast.ActiveAudioUidSelector
import com.cozyting.app.cast.ActiveMediaSessionSelector
import com.cozyting.app.cast.AndroidStreamMusicVolume
import com.cozyting.app.cast.AutoConnectSessionGuard
import com.cozyting.app.cast.CastNotificationFormatter
import com.cozyting.app.cast.CastReceiverAggregate
import com.cozyting.app.cast.CastStopDiagnostics
import com.cozyting.app.cast.LocalOutputMute
import com.cozyting.app.cast.LocalPlaybackContinuityGuard
import com.cozyting.app.cast.MediaProjectionLifecycleGuard
import com.cozyting.app.cast.NowPlayingInfo
import com.cozyting.app.cast.NowPlayingTracker
import com.cozyting.app.cast.PrefsDiscoveredDeviceStore
import com.cozyting.app.compat.AcceptanceAudioDefaults
import com.cozyting.app.compat.BluetoothAudioDeviceCompat
import com.cozyting.app.compat.CaptureSelectionLayers
import com.cozyting.app.compat.LiveUpdateNotificationCompat
import com.cozyting.app.compat.QuickSettingsTileCompat
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.MasterVolumeMuteController
import com.cozyting.app.ui.PostDisconnectPlaybackAction
import com.cozyting.app.ui.PrefsCastSettingsStore
import com.cozyting.app.ui.SharedMasterVolumeMuteState
import com.cozyting.app.ui.SharedSpeakerVolumeSyncState
import com.cozyting.app.ui.SpeakerVolumeSyncController
import com.cozyting.app.ui.VolumeSafetyGuard
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 前台服务：持有 Rust 投送会话（多台同步、暂停恢复、中途加入、心跳断线重连）。
 * - 静音测试源：Rust 内置 AAC 静音帧；
 * - 选定 App：MediaProjection → AudioPlaybackCapture(UID+usage) → AAC → NativeBridge.pushAac。
 *
 * Android 14+：用户授权 → mediaProjection FGS → getMediaProjection；不采集麦克风。
 */
class CastService : Service() {
    companion object {
        const val TAG = "CozyTing"
        const val ACTION_START = "com.cozyting.app.START"
        const val ACTION_STOP = "com.cozyting.app.STOP"
        const val ACTION_VOLUME = "com.cozyting.app.VOLUME"
        const val ACTION_PAUSE = "com.cozyting.app.PAUSE"
        const val ACTION_RESUME = "com.cozyting.app.RESUME"
        const val ACTION_ADD = "com.cozyting.app.ADD"
        const val ACTION_REMOVE = "com.cozyting.app.REMOVE"
        const val ACTION_SWITCH_SOURCE = "com.cozyting.app.SWITCH_SOURCE"
        const val ACTION_SET_DELAY = "com.cozyting.app.SET_DELAY"
        const val ACTION_DISABLE_LOCAL_MUTE = "com.cozyting.app.DISABLE_LOCAL_MUTE"
        const val ACTION_MEDIA_PREVIOUS = "com.cozyting.app.MEDIA_PREVIOUS"
        const val ACTION_MEDIA_PLAY_PAUSE = "com.cozyting.app.MEDIA_PLAY_PAUSE"
        const val ACTION_MEDIA_NEXT = "com.cozyting.app.MEDIA_NEXT"
        const val ACTION_TOGGLE_MUTE = "com.cozyting.app.TOGGLE_MUTE"
        const val ACTION_REFRESH_NOTIFICATION = "com.cozyting.app.REFRESH_NOTIFICATION"
        const val EXTRA_IPS = "ips"
        const val EXTRA_IP = "ip"
        const val EXTRA_SOURCE = "source" // "silent" | "app"
        const val EXTRA_DELAY = "delay_ms"
        const val EXTRA_PREMUTE = "premute"
        const val EXTRA_REF = "ref_function"
        const val EXTRA_AUTH = "auth"
        const val EXTRA_PROJ_CODE = "proj_code"
        const val EXTRA_PROJ_DATA = "proj_data"
        const val EXTRA_VOLUME = "volume"
        const val EXTRA_VOLUME_CONFIRMED = "volume_confirmed"
        const val EXTRA_SPEAKER_VOLUMES = "speaker_volumes_json"
        const val EXTRA_SECS = "secs"
        const val EXTRA_TARGET_PACKAGE = "target_package"
        const val EXTRA_TARGET_LABEL = "target_label"
        const val EXTRA_TARGET_CERT = "target_cert"
        const val EXTRA_TARGET_AUTO_DETECTED = "target_auto_detected"
        const val EXTRA_MANUAL_OVERRIDE_BLOCKED_PKG = "manual_override_blocked_pkg"
        const val EXTRA_GRANT_SESSION = "grant_session"
        const val EXTRA_LOCAL_MUTE_POLICY = "local_mute_policy"
        const val EXTRA_CAPTURE_ENGINE = "capture_engine" // "standard" | "wireless_debug"
        const val EXTRA_CAPTURE_SCOPE = "capture_scope" // "single_app" | "global_media"
        const val EXTRA_SHELL_AUTH_METHOD = "shell_auth_method" // "wireless_debug" | "shizuku" | "root"
        const val EXTRA_STOP_SOURCE = "stop_source"
        const val EXTRA_SKIP_POST_DISCONNECT_PAUSE = "skip_post_disconnect_pause"
        const val STOP_SOURCE_MAIN_UI = CastStopDiagnostics.SOURCE_MAIN_UI
        const val STOP_SOURCE_QUICK_PANEL = CastStopDiagnostics.SOURCE_QUICK_PANEL
        const val STOP_SOURCE_NOTIFICATION = CastStopDiagnostics.SOURCE_NOTIFICATION
        const val STOP_SOURCE_AUTOMATION = CastStopDiagnostics.SOURCE_AUTOMATION
        const val STOP_SOURCE_UNSPECIFIED = CastStopDiagnostics.SOURCE_UNSPECIFIED
        internal const val CHANNEL = "cast"
        internal const val LIVE_CHANNEL = "cast_live"
        internal const val ALERT_CHANNEL = "cast_alerts"
        internal const val NOTIF_ID = 1
        internal const val ALERT_NOTIF_ID = 2
        internal const val VOLUME_NOTIF_DEBOUNCE_MS = 500L
        internal const val BLUETOOTH_AUTOSWITCH_DEBOUNCE_MS = 350L
        private const val MAX_RECENT_EVENTS = 80
        private const val MAX_OPS_LOG_BYTES = 64 * 1024L
        private val eventsLock = Any()
        private val recentEvents = ArrayDeque<String>()
        private val activeReceiversLock = Any()
        private val activeReceiverIpsSet = linkedSetOf<String>()

        @Volatile var handle = 0L
        @Volatile var lastStats: String = ""
        @Volatile var lastEvent: String = "空闲"
        @Volatile var paused = false
        @Volatile var source = "silent"
        @Volatile var activeEngineMode: CaptureEngineMode = CaptureEngineMode.STANDARD
        @Volatile var activeScopeMode: CaptureScopeMode = CaptureScopeMode.SINGLE_APP
        @Volatile var activeShellAuthMethod: ShellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG
        @Volatile var targetPackage: String = ""
        @Volatile var targetLabel: String = ""
        @Volatile var targetAutoDetected: Boolean = false
        @Volatile var targetChangeListener: (() -> Unit)? = null
        @Volatile var lastFailMessage: String = ""
        @Volatile var silenceHintMessage: String = ""
        @Volatile var silenceRecoveryState: SilenceRecoverySnapshot = SilenceRecoverySnapshot()
        private val hotSwitchFeedback = AtomicReference("")
        internal const val SILENCE_THRESHOLD_TICKS = 10
        /** 最近一次捕获 PCM 探针摘要（验收变体用于 A/B 量化；静音时不可证明过滤） */
        @Volatile var lastPcmProbe: String = ""
        /** 本机 STREAM_MUSIC 静音状态文案（估计/回退说明，非听感保证）。 */
        @Volatile var localMuteStatusZh: String = "本机出声（未尝试静音）"
        @Volatile var localMuteStatus: LocalOutputMute.Status = LocalOutputMute.Status.IDLE
        @Volatile var localMuteStatusResId: Int = R.string.cast_mute_status_idle
        val running = AtomicBoolean(false)
        internal var localContinuityGuard: LocalPlaybackContinuityGuard = createDefaultLocalContinuityGuard()

        internal fun createDefaultLocalContinuityGuard(): LocalPlaybackContinuityGuard =
            LocalPlaybackContinuityGuard(isCastRunning = { running.get() })

        internal fun resetLocalContinuityGuardForTest() {
            localContinuityGuard.cancel("test_reset")
            localContinuityGuard = createDefaultLocalContinuityGuard()
        }

        fun localizedLocalMuteStatus(context: Context): String {
            val res = localMuteStatusResId
            return if (res != 0) context.getString(res) else localMuteStatusZh
        }

        /** 一次性读取并清空最近一次投送中热切音源反馈（成功或失败回滚原音源）。 */
        fun consumeHotSwitchFeedback(): String? =
            hotSwitchFeedback.getAndSet("").takeIf { it.isNotBlank() }

        fun autoDelayMs(ctx: Context): Int {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION") val f = runCatching { wm.connectionInfo.frequency }.getOrDefault(0)
            return try {
                NativeBridge.delayForFrequency(f)
            } catch (_: LinkageError) {
                // 仅在桌面 JVM 预览单测（无 arm64 JNI .so）时回退，与 L1 delay_for_frequency 一致
                if (f >= 4900) 800 else 1000
            }
        }

        fun parseIps(raw: String): List<String> =
            raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        fun mergeConnectingReceivers(statsJson: String, connectingIps: Set<String>): String {
            val clean = connectingIps.map { it.trim() }.filter { it.isNotEmpty() }
            if (clean.isEmpty()) return statsJson
            val root = runCatching {
                if (statsJson.isBlank()) JSONObject() else JSONObject(statsJson)
            }.getOrElse { JSONObject() }
            val rs = root.optJSONArray("receivers") ?: JSONArray().also { root.put("receivers", it) }
            val seen = HashSet<String>()
            for (i in 0 until rs.length()) {
                rs.optJSONObject(i)?.optString("ip")?.takeIf { it.isNotBlank() }?.let(seen::add)
            }
            for (ip in clean) {
                if (seen.add(ip)) {
                    rs.put(
                        JSONObject()
                            .put("ip", ip)
                            .put("phase", "connecting")
                            .put("latency_e2e_est_ms", JSONObject.NULL)
                            .put("error", JSONObject.NULL),
                    )
                }
            }
            return root.toString()
        }

        fun removeReceiverFromStatsJson(statsJson: String, ip: String): String {
            val target = ip.trim()
            if (statsJson.isBlank() || target.isEmpty()) return statsJson
            val root = runCatching { JSONObject(statsJson) }.getOrNull() ?: return statsJson
            val rs = root.optJSONArray("receivers") ?: return statsJson
            val filtered = JSONArray()
            for (i in 0 until rs.length()) {
                val item = rs.optJSONObject(i) ?: continue
                if (item.optString("ip") != target) {
                    filtered.put(item)
                }
            }
            root.put("receivers", filtered)
            return root.toString()
        }

        fun primeConnectingReceivers(ips: Collection<String>) {
            val clean = ips.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            if (clean.isEmpty()) return
            addActiveReceiverIps(clean)
            lastStats = mergeConnectingReceivers(lastStats, clean)
        }

        fun primeRemovingReceiver(ip: String) {
            val target = ip.trim()
            if (target.isEmpty()) return
            removeActiveReceiverIp(target)
            lastStats = removeReceiverFromStatsJson(lastStats, target)
        }

        fun extractReceiverIpsFromStats(statsJson: String): Set<String> {
            if (statsJson.isBlank()) return emptySet()
            return runCatching {
                val root = JSONObject(statsJson)
                val rs = root.optJSONArray("receivers") ?: return@runCatching emptySet<String>()
                val out = linkedSetOf<String>()
                for (i in 0 until rs.length()) {
                    rs.optJSONObject(i)?.optString("ip")?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
                }
                out
            }.getOrDefault(emptySet())
        }

        /**
         * 返回当前活跃投送会话的接收端 IP 集合（`CastService` 单一事实来源）：
         * 仅在 `running == true` 时非空，优先取 L1 `lastStats.receivers`，空时回退内存活跃集合。
         */
        fun activeReceiverIps(): Set<String> {
            if (!running.get()) return emptySet()
            val fromStats = extractReceiverIpsFromStats(lastStats)
            if (fromStats.isNotEmpty()) return fromStats
            return synchronized(activeReceiversLock) { activeReceiverIpsSet.toSet() }
        }

        internal fun setActiveReceiverIps(ips: Collection<String>) {
            val clean = ips.map { it.trim() }.filter { it.isNotEmpty() }
            synchronized(activeReceiversLock) {
                activeReceiverIpsSet.clear()
                activeReceiverIpsSet.addAll(clean)
            }
        }

        internal fun addActiveReceiverIps(ips: Collection<String>) {
            val clean = ips.map { it.trim() }.filter { it.isNotEmpty() }
            if (clean.isEmpty()) return
            synchronized(activeReceiversLock) {
                activeReceiverIpsSet.addAll(clean)
            }
        }

        internal fun removeActiveReceiverIp(ip: String) {
            val target = ip.trim()
            if (target.isEmpty()) return
            synchronized(activeReceiversLock) {
                activeReceiverIpsSet.remove(target)
            }
        }

        internal fun clearActiveReceiverIps() {
            synchronized(activeReceiversLock) {
                activeReceiverIpsSet.clear()
            }
        }

        fun recordOperationEvent(line: String, opsFile: File? = null): String {
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            val entry = "$ts $line"
            synchronized(eventsLock) {
                while (recentEvents.size >= MAX_RECENT_EVENTS) {
                    recentEvents.removeFirst()
                }
                recentEvents.addLast(entry)
                if (opsFile != null) {
                    runCatching {
                        if (opsFile.exists() && opsFile.length() >= MAX_OPS_LOG_BYTES) {
                            val rotated = File(opsFile.parentFile, "${opsFile.name}.1")
                            opsFile.copyTo(rotated, overwrite = true)
                            opsFile.writeText("")
                        }
                        opsFile.appendText("$entry\n")
                    }
                }
            }
            return entry
        }

        fun recentEventsSnapshot(): List<String> = synchronized(eventsLock) { recentEvents.toList() }

        fun clearRecentEventsForTest() = synchronized(eventsLock) { recentEvents.clear() }
    }

    internal data class CoreTakeoverPauseSignal(
        val isExternalTakeoverPaused: Boolean,
        val epoch: Long,
    )

    internal class ExternalTakeoverPauseGuard {
        private var latched: Boolean = false
        private var lastHandledEpoch: Long = 0L

        @Synchronized
        fun reset() {
            latched = false
            lastHandledEpoch = 0L
        }

        @Synchronized
        fun onManualResumeOrReconnect() {
            latched = false
        }

        /**
         * 评估单次 L1 `stats_json` 采样：
         * - 仅在首次观测到新的外部接管全员暂停事件时返回 `true` 并锁存；
         * - 同一暂停事件期间后续轮询一律返回 `false`（严格防重入，绝不重复下发暂停或误触恢复）；
         * - 当核心离开外部接管暂停态时解除锁存，允许后续全新接管事件再次生效。
         */
        @Synchronized
        fun onStatsSignal(signal: CoreTakeoverPauseSignal): Boolean {
            if (!signal.isExternalTakeoverPaused) {
                latched = false
                return false
            }
            if (latched) return false
            if (signal.epoch > 0L && signal.epoch <= lastHandledEpoch) return false
            latched = true
            if (signal.epoch > 0L) {
                lastHandledEpoch = signal.epoch
            }
            return true
        }
    }

    internal enum class SilenceHint {
        NONE,
        STARTUP_SILENT,
        MID_STREAM_SILENT,
    }

    internal data class PlaybackEvidence(
        val targetSessionPlaying: Boolean,
        val isMusicActive: Boolean,
    ) {
        val hasPositiveEvidence: Boolean
            get() = targetSessionPlaying || isMusicActive
    }

    internal data class SilenceTickResult(
        val snapshotPhase: String? = null,
        val showHint: SilenceHint? = null,
        val playbackEvidence: PlaybackEvidence? = null,
        val sustainedSilencePhase: String? = null,
    )

    internal class CaptureSilenceTracker(
        private val thresholdTicks: Int = SILENCE_THRESHOLD_TICKS,
    ) {
        @Volatile var everHadAudiblePcm: Boolean = false
            private set
        @Volatile var activeHint: SilenceHint = SilenceHint.NONE
            private set
        @Volatile var consecutiveSilentTicks: Int = 0
            private set
        private var hadAudibleInCurrentTick: Boolean = false
        private var startupSnapshotLogged: Boolean = false
        private var midStreamSnapshotLogged: Boolean = false
        private var startupHintPosted: Boolean = false
        private var midStreamHintPosted: Boolean = false

        @Synchronized
        fun reset() {
            everHadAudiblePcm = false
            activeHint = SilenceHint.NONE
            consecutiveSilentTicks = 0
            hadAudibleInCurrentTick = false
            startupSnapshotLogged = false
            midStreamSnapshotLogged = false
            startupHintPosted = false
            midStreamHintPosted = false
        }

        /**
         * 捕获重建后重置连续静音计数窗口，给新 AudioRecord 一个完整的探测观察期，
         * 同时保留历史 `everHadAudiblePcm` 与一次性快照标记避免重复刷日志。
         */
        @Synchronized
        fun resetForRecoveryProbe() {
            consecutiveSilentTicks = 0
            hadAudibleInCurrentTick = false
        }

        /**
         * 记录单帧 PCM 峰值；仅在 `peak > 0` 时更新真实有声状态。
         * @return 若本次 `peak > 0` 清除了当前激活的静音提示，返回 `true`。
         */
        @Synchronized
        fun onPcmPeak(peak: Int): Boolean {
            if (peak <= 0) return false
            everHadAudiblePcm = true
            hadAudibleInCurrentTick = true
            consecutiveSilentTicks = 0
            midStreamHintPosted = false
            if (activeHint != SilenceHint.NONE) {
                activeHint = SilenceHint.NONE
                return true
            }
            return false
        }

        @Synchronized
        fun onStatsTick(
            isAppSource: Boolean,
            isPaused: Boolean,
            playbackEvidenceProvider: () -> PlaybackEvidence,
        ): SilenceTickResult {
            if (!isAppSource) return SilenceTickResult()
            if (isPaused) {
                consecutiveSilentTicks = 0
                hadAudibleInCurrentTick = false
                return SilenceTickResult()
            }
            if (hadAudibleInCurrentTick) {
                hadAudibleInCurrentTick = false
                consecutiveSilentTicks = 0
                return SilenceTickResult()
            }
            consecutiveSilentTicks++
            if (consecutiveSilentTicks < thresholdTicks) {
                return SilenceTickResult()
            }
            val evidence = playbackEvidenceProvider()
            if (!everHadAudiblePcm) {
                val needSnap = !startupSnapshotLogged
                val needHint = !startupHintPosted
                if (needSnap) startupSnapshotLogged = true
                val hint = if (needHint) {
                    startupHintPosted = true
                    activeHint = SilenceHint.STARTUP_SILENT
                    SilenceHint.STARTUP_SILENT
                } else {
                    null
                }
                return SilenceTickResult(
                    snapshotPhase = if (needSnap) SilenceRecoveryPolicy.PHASE_STARTUP_SILENT else null,
                    showHint = hint,
                    playbackEvidence = evidence,
                    sustainedSilencePhase = SilenceRecoveryPolicy.PHASE_STARTUP_SILENT,
                )
            } else {
                val needSnap = !midStreamSnapshotLogged
                val needHint = !midStreamHintPosted
                if (needSnap) midStreamSnapshotLogged = true
                val hint = if (needHint && evidence.hasPositiveEvidence) {
                    midStreamHintPosted = true
                    activeHint = SilenceHint.MID_STREAM_SILENT
                    SilenceHint.MID_STREAM_SILENT
                } else {
                    null
                }
                return SilenceTickResult(
                    snapshotPhase = if (needSnap) SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP else null,
                    showHint = hint,
                    playbackEvidence = evidence,
                    sustainedSilencePhase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
                )
            }
        }
    }

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private val projectionLifecycleGuard = MediaProjectionLifecycleGuard()
    private var captureBackend: AudioCaptureBackend? = null
    @Volatile private var encoder: AsyncAacEncoder? = null
    private val captureLock = Any()
    private val pcmBlocks = AtomicInteger(0)
    private var pcmPeak = 0
    @Volatile private var activeMuteHandling: AudioCaptureBackend.LocalMuteHandling =
        AudioCaptureBackend.LocalMuteHandling.MANAGED_BY_GLOBAL_STREAM_MUTE
    @Volatile private var activeKeepLocalOutput: Boolean = false
    internal enum class HotSwitchTrigger {
        MANUAL,
        MEDIA_SESSION,
        ACTIVE_AUDIO_UID,
    }

    private val switchExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "capture-switch") }
    private var sessionTracker: NowPlayingTracker? = null
    internal val activeAudioUidSelector = ActiveAudioUidSelector()
    @Volatile internal var packageIdentityLookupForTest: PackageIdentityLookup? = null
    @Volatile private var autoSourceMonitorActive = false
    private var blockedUntilNewPlaySeq: Map<String, Long> = emptyMap()
    private var initialBlockedPackage: String? = null
    private var initialSessionsSnapshotted = false
    @Volatile private var switchingToPackage: String? = null
    private val main = Handler(Looper.getMainLooper())
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile internal var pushed = 0L
    @Volatile internal var dropped = 0L
    private var projectionType = false
    private var activeGrantSession: String? = null
    @Volatile private var captureUid: Int = -1
    private val sessionPolicy = ProjectionSessionPolicy()
    @Volatile internal var noAudioHintPosted = false
    internal val silenceTracker = CaptureSilenceTracker()
    internal val silenceRecoveryPolicy = SilenceRecoveryPolicy()
    internal val lifecycleTelemetry = CastLifecycleTelemetry()
    @Volatile private var lifecycleReceiverRegistered = false
    private val lifecycleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!running.get()) return
            val action = intent?.action ?: return
            val pm = runCatching { getSystemService(PowerManager::class.java) }.getOrNull()
            val interactive = runCatching { pm?.isInteractive }.getOrNull()
            val powerSave = runCatching { pm?.isPowerSaveMode }.getOrNull()
            val engine = activeEngineMode.id
            val nowMs = clockMsProvider()
            val line = when (action) {
                Intent.ACTION_SCREEN_OFF -> lifecycleTelemetry.recordScreenEvent(
                    screenOn = false,
                    interactive = interactive,
                    powerSave = powerSave,
                    engine = engine,
                    paused = paused,
                    nowMs = nowMs,
                )
                Intent.ACTION_SCREEN_ON -> lifecycleTelemetry.recordScreenEvent(
                    screenOn = true,
                    interactive = interactive,
                    powerSave = powerSave,
                    engine = engine,
                    paused = paused,
                    nowMs = nowMs,
                )
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> lifecycleTelemetry.recordPowerSaveChanged(
                    powerSave = powerSave ?: false,
                    interactive = interactive,
                    engine = engine,
                    paused = paused,
                    nowMs = nowMs,
                )
                else -> null
            }
            if (line != null) {
                AppLog.i(TAG, line)
            }
        }
    }
    internal var clockMsProvider: () -> Long = { SystemClock.elapsedRealtime() }
    internal var autoRebuildExecutorForTest: ((Runnable) -> Unit)? = null
    internal val externalTakeoverPauseGuard = ExternalTakeoverPauseGuard()
    internal var pauseActiveAudioSourceOverrideForTest: ((String) -> Boolean)? = null
    internal var requestTileRefreshOverrideForTest: (() -> Unit)? = null
    internal var seamlessPrecheckSdkIntOverrideForTest: Int? = null
    internal var wirelessPairedOverrideForTest: (() -> Boolean)? = null
    internal var shizukuStatusOverrideForTest: (() -> ShizukuAuthClient.StatusSnapshot)? = null
    internal var liveUpdateSdkIntOverrideForTest: Int? = null
    internal var shortCriticalTextApplierForTest: ((Notification.Builder, String) -> Unit)? = null
    internal var volumeNotifDebounceMsForTest: Long = VOLUME_NOTIF_DEBOUNCE_MS
    internal var bluetoothAutoSwitchDebounceMsForTest: Long = BLUETOOTH_AUTOSWITCH_DEBOUNCE_MS
    internal var notificationListenerEnabledOverrideForTest: (() -> Boolean)? = null
    internal enum class DisconnectPolicyMode {
        NONE,
        MANUAL,
        ABNORMAL,
        BLUETOOTH_AUTOSWITCH,
    }

    private val allReceiversErrorAutoStopLatched = AtomicBoolean(false)
    private val bluetoothAutoSwitchLatched = AtomicBoolean(false)
    private val pendingBluetoothDevices = linkedMapOf<Int, BluetoothAudioDeviceCompat.AudioDeviceSnapshot>()
    private var pendingBluetoothAutoSwitchRunnable: Runnable? = null
    private var pendingBluetoothAutoSwitchGeneration: Long = 0L
    internal val bluetoothAutoSwitchTracker = BluetoothAudioDeviceCompat.AutoSwitchTracker()
    @Volatile private var bluetoothAudioCallbackRegistered = false
    private val bluetoothAudioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val list = addedDevices?.map(BluetoothAudioDeviceCompat::fromAudioDeviceInfo).orEmpty()
            handleAudioDevicesAddedForBluetoothAutoSwitch(list)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val list = removedDevices?.map(BluetoothAudioDeviceCompat::fromAudioDeviceInfo).orEmpty()
            handleAudioDevicesRemovedForBluetoothAutoSwitch(list)
        }
    }
    @Volatile private var lastTileAggregateKey: String = ""
    internal fun setSessionTrackerForTest(tracker: NowPlayingTracker?) {
        sessionTracker = tracker
    }
    @Volatile private var activeSilenceHint: String = ""
    /**
     * 禁止在属性初始化器里 `AndroidStreamMusicVolume(this)`：Service 构造时 base context
     * 尚未 attach，getApplicationContext() 会 NPE（真机 0.9.1 已复现）。
     * 仅在 [onCreate] 之后赋值。
     */
    private lateinit var localMute: LocalOutputMute
    private lateinit var settingsStore: PrefsCastSettingsStore
    private lateinit var targetStore: PrefsTargetAppStore
    private lateinit var deviceStore: PrefsDiscoveredDeviceStore
    @Volatile private var activeInitialIps: List<String> = emptyList()
    @Volatile private var lastNotificationSignature: String = ""
    @Volatile private var latestNowPlaying: NowPlayingInfo = NowPlayingInfo.unavailable("")
    @Volatile private var currentNotificationVolume: Int = 35
    @Volatile private var displayedNotificationVolume: Int = 35
    @Volatile private var volumeNotifDebouncePending: Boolean = false
    private val trackedSpeakerVolumesLock = Any()
    private val trackedSpeakerVolumes = linkedMapOf<String, Int>()
    private val notifVolumeSyncController = SpeakerVolumeSyncController()
    private val debouncedVolumeNotifRunnable = Runnable {
        volumeNotifDebouncePending = false
        if (!running.get()) return@Runnable
        displayedNotificationVolume = currentNotificationVolume
        updateNotification(force = false)
    }

    internal fun setLatestNowPlayingForTest(info: NowPlayingInfo) {
        latestNowPlaying = info
    }

    internal fun setNotificationVolumeForTest(volume: Int) {
        val clamped = volume.coerceIn(0, 100)
        currentNotificationVolume = clamped
        displayedNotificationVolume = clamped
        volumeNotifDebouncePending = false
    }

    private fun currentLiveUpdateSdkInt(): Int =
        liveUpdateSdkIntOverrideForTest ?: Build.VERSION.SDK_INT

    private fun isLiveUpdateCapsuleEnabled(): Boolean =
        if (::settingsStore.isInitialized) settingsStore.liveUpdateCapsuleEnabled else true

    private fun currentDefaultMasterVolume(): Int {
        val defaultVol = AcceptanceAudioDefaults.speakerPremutePercent(BuildConfig.IS_ACCEPTANCE)
        return if (::settingsStore.isInitialized) settingsStore.loadMasterVolume(defaultVol) else defaultVol
    }

    private fun recomputeTrackedAverageVolume(
        fallback: Int = currentNotificationVolume,
        ipsOverride: Set<String>? = null,
    ): Int {
        val activeIps = ipsOverride?.takeIf { it.isNotEmpty() }
            ?: activeReceiverIps().ifEmpty { activeInitialIps.toSet() }
        synchronized(trackedSpeakerVolumesLock) {
            if (activeIps.isEmpty()) {
                return trackedSpeakerVolumes.values.takeIf { it.isNotEmpty() }
                    ?.let { vals -> (vals.sum().toDouble() / vals.size.toDouble()).roundToInt().coerceIn(0, 100) }
                    ?: fallback.coerceIn(0, 100)
            }
            val vals = activeIps.map { ip -> (trackedSpeakerVolumes[ip] ?: fallback).coerceIn(0, 100) }
            return (vals.sum().toDouble() / vals.size.toDouble()).roundToInt().coerceIn(0, 100)
        }
    }

    internal fun seedNotificationVolumes(
        ips: Collection<String>,
        premute: Int,
        speakerVolumesMap: Map<String, Int>,
    ) {
        val clampedPremute = premute.coerceIn(0, 100)
        val normalizedIps = linkedSetOf<String>()
        val seededVolumes: Map<String, Int>
        synchronized(trackedSpeakerVolumesLock) {
            trackedSpeakerVolumes.clear()
            ips.map { it.trim() }.filter { it.isNotEmpty() }.forEach { ip ->
                normalizedIps += ip
                trackedSpeakerVolumes[ip] = (speakerVolumesMap[ip] ?: clampedPremute).coerceIn(0, 100)
            }
            speakerVolumesMap.forEach { (ip, vol) ->
                val clean = ip.trim()
                if (clean.isNotEmpty()) {
                    normalizedIps += clean
                    trackedSpeakerVolumes[clean] = vol.coerceIn(0, 100)
                }
            }
            seededVolumes = trackedSpeakerVolumes.toMap()
        }
        val avg = recomputeTrackedAverageVolume(fallback = clampedPremute, ipsOverride = normalizedIps)
        currentNotificationVolume = avg
        displayedNotificationVolume = avg
        volumeNotifDebouncePending = false
        main.removeCallbacks(debouncedVolumeNotifRunnable)
        if (normalizedIps.isNotEmpty()) {
            SharedMasterVolumeMuteState.onCastSpeakersActivated(
                speakerIds = normalizedIps,
                currentMasterVolume = avg,
                currentSpeakerVolumes = seededVolumes,
            )
        }
    }

    internal fun applySpeakerAddedForNotification(ip: String, reqVol: Int) {
        val cleanIp = ip.trim()
        if (cleanIp.isEmpty()) return
        addActiveReceiverIps(listOf(cleanIp))
        val targetIps = activeReceiverIps().ifEmpty { activeInitialIps.toSet() } + cleanIp
        activeInitialIps = targetIps.toList()
        val addedVol = if (reqVol in 0..100) reqVol else currentNotificationVolume
        val spkSnapshot = synchronized(trackedSpeakerVolumesLock) {
            trackedSpeakerVolumes[cleanIp] = addedVol.coerceIn(0, 100)
            trackedSpeakerVolumes.toMap()
        }
        currentNotificationVolume = recomputeTrackedAverageVolume(fallback = addedVol, ipsOverride = targetIps)
        displayedNotificationVolume = currentNotificationVolume
        cancelDebouncedVolumeNotificationRefresh()
        SharedMasterVolumeMuteState.onCastSpeakersActivated(
            speakerIds = setOf(cleanIp),
            currentMasterVolume = currentNotificationVolume,
            currentSpeakerVolumes = spkSnapshot,
        )
    }

    private fun scheduleDebouncedVolumeNotificationRefresh() {
        if (!running.get()) return
        main.removeCallbacks(debouncedVolumeNotifRunnable)
        volumeNotifDebouncePending = true
        main.postDelayed(debouncedVolumeNotifRunnable, volumeNotifDebounceMsForTest.coerceAtLeast(0L))
    }

    private fun cancelDebouncedVolumeNotificationRefresh() {
        volumeNotifDebouncePending = false
        main.removeCallbacks(debouncedVolumeNotifRunnable)
    }

    private fun onNotificationNowPlayingUpdated(info: NowPlayingInfo) {
        latestNowPlaying = info
        if (!running.get()) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateNotification(force = false)
        } else {
            main.post {
                if (running.get()) updateNotification(force = false)
            }
        }
    }

    private fun hasControllableMediaSession(): Boolean =
        source == "app" && (sessionTracker?.hasControllableSession() == true)

    private fun isNotificationMediaPlaying(): Boolean =
        sessionTracker?.currentPlaybackIsPlaying() ?: (latestNowPlaying.isPlaying == true)

    private fun isNotificationEffectivelyMuted(): Boolean {
        val activeIps = activeReceiverIps().ifEmpty { activeInitialIps.toSet() }
        val spkVols = synchronized(trackedSpeakerVolumesLock) { trackedSpeakerVolumes.toMap() }
        return SharedMasterVolumeMuteState.isEffectivelyMuted(
            currentMasterVolume = displayedNotificationVolume,
            selectedSpeakerIds = activeIps,
            currentSpeakerVolumes = spkVols,
        )
    }

    private fun handleNotificationMuteToggle(h: Long) {
        val activeIps = activeReceiverIps().ifEmpty { activeInitialIps.toSet() }
        val policy = if (::settingsStore.isInitialized) settingsStore.volumeGuardPolicy() else VolumeSafetyGuard.Policy()
        val sharedSnap = SharedMasterVolumeMuteState.snapshot()
        val spkVols = synchronized(trackedSpeakerVolumesLock) {
            if (trackedSpeakerVolumes.isNotEmpty()) {
                trackedSpeakerVolumes.toMap()
            } else {
                sharedSnap.speakerVolumes.ifEmpty {
                    if (::settingsStore.isInitialized) settingsStore.loadSpeakerVolumes() else emptyMap()
                }
            }
        }
        val currentMaster = sharedSnap.masterVolume ?: currentNotificationVolume
        val action = SharedMasterVolumeMuteState.toggle(
            currentMasterVolume = currentMaster,
            selectedSpeakerIds = activeIps,
            currentSpeakerVolumes = spkVols,
            policy = policy,
        )
        val targetMaster: Int
        val targetSpeakers: Map<String, Int>
        val sendGroupZero: Boolean
        when (action) {
            is MasterVolumeMuteController.ToggleAction.ApplyMute -> {
                targetMaster = action.targetMasterVolume
                targetSpeakers = action.targetSpeakerVolumes
                sendGroupZero = true
            }
            is MasterVolumeMuteController.ToggleAction.ApplyUnmute -> {
                targetMaster = action.targetMasterVolume
                targetSpeakers = action.targetSpeakerVolumes
                sendGroupZero = false
            }
            is MasterVolumeMuteController.ToggleAction.RequireConfirmUnmute -> {
                // 通知栏无弹窗上下文，绝不静默绕过高音量安全上限：安全钳制到上限值
                val safeVol = action.safeLimit.coerceIn(1, 100)
                val safeSpeakers = activeIps.associateWith { id ->
                    (action.targetSpeakerVolumes[id] ?: safeVol).coerceAtMost(safeVol)
                }
                SharedMasterVolumeMuteState.recordMasterVolumeCommit(safeVol, safeSpeakers)
                targetMaster = safeVol
                targetSpeakers = safeSpeakers
                sendGroupZero = false
            }
        }

        cancelDebouncedVolumeNotificationRefresh()
        synchronized(trackedSpeakerVolumesLock) {
            if (targetSpeakers.isNotEmpty()) {
                targetSpeakers.forEach { (ip, vol) -> trackedSpeakerVolumes[ip] = vol.coerceIn(0, 100) }
            } else {
                activeIps.forEach { ip -> trackedSpeakerVolumes[ip] = targetMaster.coerceIn(0, 100) }
            }
        }
        currentNotificationVolume = targetMaster.coerceIn(0, 100)
        displayedNotificationVolume = currentNotificationVolume

        if (::settingsStore.isInitialized && !BuildConfig.IS_ACCEPTANCE) {
            settingsStore.saveMasterVolume(currentNotificationVolume)
            if (targetSpeakers.isNotEmpty()) {
                val merged = LinkedHashMap(settingsStore.loadSpeakerVolumes())
                merged.putAll(targetSpeakers)
                settingsStore.saveSpeakerVolumes(merged)
            }
        }

        val nowMs = clockMsProvider()
        val syncTargets = if (targetSpeakers.isNotEmpty()) targetSpeakers else activeIps.associateWith { currentNotificationVolume }
        SharedSpeakerVolumeSyncState.recordLocalGroupCommand(syncTargets)
        notifVolumeSyncController.recordLocalGroupCommand(syncTargets, nowMs)

        if (h != 0L) {
            VolumeSafetyGuard.syncToNative(policy)
            if (sendGroupZero || targetSpeakers.isEmpty()) {
                NativeBridge.queueSetVolumeChecked(h, "", currentNotificationVolume, false)
            } else {
                targetSpeakers.forEach { (ip, vol) ->
                    NativeBridge.queueSetVolumeChecked(h, ip, vol.coerceIn(0, 100), false)
                }
            }
        }
        event(if (currentNotificationVolume == 0) "通知栏一键静音" else "通知栏取消静音（音量 $currentNotificationVolume%）")
        updateNotification(force = true)
        requestTileRefresh()
    }

    internal fun syncNotificationVolumeFromStats(rawStats: String) {
        if (!running.get() || rawStats.isBlank()) return
        val statsObj = runCatching { JSONObject(rawStats) }.getOrNull() ?: return
        val activeIps = activeReceiverIps().ifEmpty { activeInitialIps.toSet() }
        if (activeIps.isEmpty()) return
        val spkSnapshot = synchronized(trackedSpeakerVolumesLock) { trackedSpeakerVolumes.toMap() }
        val result = notifVolumeSyncController.reconcile(
            isCasting = true,
            selectedSpeakerIds = activeIps,
            samples = SpeakerVolumeSyncController.parseReceiverSamples(statsObj),
            currentMasterVolume = currentNotificationVolume,
            currentSpeakerVolumes = spkSnapshot,
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = clockMsProvider(),
        )
        if (!result.hasChanges) return
        val wasMuted = isNotificationEffectivelyMuted()
        synchronized(trackedSpeakerVolumesLock) {
            result.updatedSpeakerVolumes.forEach { (ip, vol) -> trackedSpeakerVolumes[ip] = vol }
        }
        val nextVol = result.newMasterVolume ?: recomputeTrackedAverageVolume()
        SharedMasterVolumeMuteState.recordExternalVolumeSync(
            masterVolume = nextVol,
            updatedSpeakerVolumes = result.updatedSpeakerVolumes,
        )
        val volChanged = nextVol != currentNotificationVolume
        if (volChanged) {
            currentNotificationVolume = nextVol
        }
        val muteChanged = isNotificationEffectivelyMuted() != wasMuted
        if (volChanged || muteChanged) {
            main.post { scheduleDebouncedVolumeNotificationRefresh() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppLog.init(applicationContext)
        settingsStore = PrefsCastSettingsStore(applicationContext)
        targetStore = PrefsTargetAppStore(applicationContext)
        deviceStore = PrefsDiscoveredDeviceStore(applicationContext)
        localMute = LocalOutputMute(
            AndroidStreamMusicVolume.fromAttachedContext(applicationContext),
            restoreVolumeIndex = AcceptanceAudioDefaults.restoreLocalVolumeIndex(BuildConfig.IS_ACCEPTANCE),
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun publishMute(snap: LocalOutputMute.Snapshot) {
        localMuteStatus = snap.status
        localMuteStatusZh = snap.messageZh
        AppLog.i(
            TAG,
            "LOCAL_MUTE status=${snap.status} isStreamMute=${snap.streamMuted} " +
                "probeLocked=${snap.probeLocked} policy=${snap.policy} api=${snap.api} msg=${snap.messageZh}",
        )
    }

    private fun event(s: String) {
        lastEvent = s.substringBefore('{').trim().trimEnd('：', ':').take(80).ifEmpty { s.take(80) }
        val opsFile = runCatching { applicationContext?.filesDir?.let { File(it, "cast_ops.log") } }.getOrNull()
        val stamped = recordOperationEvent(s, opsFile)
        AppLog.i(TAG, "OP_EVENT $stamped")
    }

    private fun bg(name: String, f: () -> Unit) = Thread(f, name).start()

    private fun requestTileRefresh() {
        requestTileRefreshOverrideForTest?.let {
            it()
            return
        }
        QuickSettingsTileCompat.requestListeningState(this)
    }

    private fun currentManualDisconnectPlaybackAction(): PostDisconnectPlaybackAction =
        if (::settingsStore.isInitialized) {
            settingsStore.manualDisconnectPlaybackAction
        } else {
            PostDisconnectPlaybackAction.RESUME_LOCAL
        }

    private fun currentAbnormalDisconnectPlaybackAction(): PostDisconnectPlaybackAction =
        if (::settingsStore.isInitialized) {
            settingsStore.abnormalDisconnectPlaybackAction
        } else {
            PostDisconnectPlaybackAction.PAUSE_PLAYBACK
        }

    private fun isBluetoothAutoSwitchEnabled(): Boolean =
        if (::settingsStore.isInitialized) {
            settingsStore.autoSwitchOnBluetoothHeadphones
        } else {
            false
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val h = handle
        when (intent?.action) {
            ACTION_STOP -> {
                val stopSource = CastStopDiagnostics.normalizeActionStopSource(
                    intent.getStringExtra(EXTRA_STOP_SOURCE),
                )
                val skipPostDisconnectPause = intent.getBooleanExtra(EXTRA_SKIP_POST_DISCONNECT_PAUSE, false)
                if (stopSource == STOP_SOURCE_NOTIFICATION) {
                    AutoConnectSessionGuard.onManualLocalPlaybackStop()
                }
                event(CastStopDiagnostics.actionStopEvent(stopSource, running.get()))
                stopCast(
                    trigger = CastStopDiagnostics.actionStopTriggerLabel(stopSource),
                    policyMode = if (skipPostDisconnectPause) {
                        DisconnectPolicyMode.NONE
                    } else {
                        DisconnectPolicyMode.MANUAL
                    },
                )
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_VOLUME -> {
                val v = intent.getIntExtra(EXTRA_VOLUME, 0).coerceIn(0, 100)
                val confirmed = intent.getBooleanExtra(EXTRA_VOLUME_CONFIRMED, false)
                val ip = intent.getStringExtra(EXTRA_IP).orEmpty().trim()
                if (running.get()) {
                    val activeIps = activeReceiverIps().ifEmpty { activeInitialIps.toSet() }
                    val nowMs = clockMsProvider()
                    if (ip.isNotEmpty()) {
                        synchronized(trackedSpeakerVolumesLock) {
                            trackedSpeakerVolumes[ip] = v
                        }
                        currentNotificationVolume = recomputeTrackedAverageVolume(fallback = v)
                        SharedSpeakerVolumeSyncState.recordLocalCommand(ip, v)
                        notifVolumeSyncController.recordLocalCommand(ip, v, nowMs)
                    } else {
                        val targets = activeIps.associateWith { v }
                        synchronized(trackedSpeakerVolumesLock) {
                            activeIps.forEach { spkIp -> trackedSpeakerVolumes[spkIp] = v }
                        }
                        currentNotificationVolume = v
                        SharedSpeakerVolumeSyncState.recordLocalGroupCommand(targets)
                        notifVolumeSyncController.recordLocalGroupCommand(targets, nowMs)
                    }
                    if (h != 0L) {
                        VolumeSafetyGuard.syncToNative(settingsStore.volumeGuardPolicy())
                        val res = NativeBridge.queueSetVolumeChecked(h, ip, v, confirmed)
                        event("协调音量(${ip.ifEmpty { "全组" }}, $v, confirmed=$confirmed): $res")
                    }
                    scheduleDebouncedVolumeNotificationRefresh()
                    requestTileRefresh()
                }
                return START_NOT_STICKY
            }
            ACTION_MEDIA_PREVIOUS -> {
                if (running.get() && source == "app") {
                    val dispatched = sessionTracker?.skipPrevious() == true
                    AppLog.i(TAG, "NOTIF_ACTION action=media_previous dispatched=$dispatched")
                }
                return START_NOT_STICKY
            }
            ACTION_MEDIA_PLAY_PAUSE -> {
                if (running.get() && source == "app") {
                    val wasPlaying = sessionTracker?.currentPlaybackIsPlaying() == true
                    val dispatched = sessionTracker?.playPause() == true
                    AppLog.i(TAG, "NOTIF_ACTION action=media_play_pause wasPlaying=$wasPlaying dispatched=$dispatched")
                    if (paused && !wasPlaying && h != 0L) {
                        bg("notif-resume") {
                            externalTakeoverPauseGuard.onManualResumeOrReconnect()
                            encoder?.clearPending()
                            lifecycleTelemetry.resetCaptureTiming()
                            event("恢复: " + NativeBridge.resume(h))
                            paused = false
                            main.post {
                                updateNotification(force = true)
                                requestTileRefresh()
                            }
                        }
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_MEDIA_NEXT -> {
                if (running.get() && source == "app") {
                    val dispatched = sessionTracker?.skipNext() == true
                    AppLog.i(TAG, "NOTIF_ACTION action=media_next dispatched=$dispatched")
                }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                if (running.get()) {
                    handleNotificationMuteToggle(h)
                }
                return START_NOT_STICKY
            }
            ACTION_REFRESH_NOTIFICATION -> {
                if (running.get()) {
                    updateNotification(force = true)
                }
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                bg("pause") {
                    paused = true
                    encoder?.clearPending()
                    lifecycleTelemetry.resetCaptureTiming()
                    silenceRecoveryPolicy.onPlaybackPausedOrInactive()?.let { cleared ->
                        silenceRecoveryState = cleared
                        main.post {
                            if (running.get()) {
                                targetChangeListener?.invoke()
                            }
                        }
                    }
                    event("暂停: " + NativeBridge.pause(h))
                    updateNotification()
                    QuickSettingsTileCompat.requestListeningState(this)
                }
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                bg("resume") {
                    externalTakeoverPauseGuard.onManualResumeOrReconnect()
                    encoder?.clearPending()
                    lifecycleTelemetry.resetCaptureTiming()
                    event("恢复: " + NativeBridge.resume(h))
                    paused = false
                    updateNotification()
                    QuickSettingsTileCompat.requestListeningState(this)
                }
                return START_NOT_STICKY
            }
            ACTION_ADD -> {
                val ip = intent.getStringExtra(EXTRA_IP).orEmpty().trim()
                val reqVol = intent.getIntExtra(EXTRA_VOLUME, -1)
                val confirmed = intent.getBooleanExtra(EXTRA_VOLUME_CONFIRMED, false)
                if (ip.isNotEmpty() && running.get() && h != 0L) {
                    externalTakeoverPauseGuard.onManualResumeOrReconnect()
                    if (paused && parseCoreTakeoverPauseSignal(lastStats).isExternalTakeoverPaused) {
                        paused = false
                    }
                    applySpeakerAddedForNotification(ip, reqVol)
                    val res = NativeBridge.queueAddReceiver(h, ip)
                    if (reqVol in 0..100) {
                        VolumeSafetyGuard.syncToNative(settingsStore.volumeGuardPolicy())
                        SharedSpeakerVolumeSyncState.recordLocalCommand(ip, reqVol)
                        notifVolumeSyncController.recordLocalCommand(ip, reqVol, clockMsProvider())
                        NativeBridge.queueSetVolumeChecked(h, ip, reqVol, confirmed)
                    }
                    lastStats = NativeBridge.stats(h)
                    event("协调加入 $ip: $res")
                    updateNotification(force = true)
                    QuickSettingsTileCompat.requestListeningState(this)
                }
                return START_NOT_STICKY
            }
            ACTION_REMOVE -> {
                val ip = intent.getStringExtra(EXTRA_IP).orEmpty().trim()
                if (ip.isNotEmpty() && h != 0L) {
                    SharedSpeakerVolumeSyncState.clearSpeaker(ip)
                    notifVolumeSyncController.clearSpeaker(ip)
                    synchronized(trackedSpeakerVolumesLock) {
                        trackedSpeakerVolumes.remove(ip)
                    }
                    removeActiveReceiverIp(ip)
                    activeInitialIps = activeReceiverIps().toList()
                    currentNotificationVolume = recomputeTrackedAverageVolume()
                    displayedNotificationVolume = currentNotificationVolume
                    cancelDebouncedVolumeNotificationRefresh()
                    NativeBridge.queueRemoveReceiver(h, ip)
                    lastStats = NativeBridge.stats(h)
                    event("协调移除 $ip")
                    updateNotification(force = true)
                    QuickSettingsTileCompat.requestListeningState(this)
                }
                return START_NOT_STICKY
            }
            ACTION_SWITCH_SOURCE -> {
                val pkg = intent.getStringExtra(EXTRA_TARGET_PACKAGE).orEmpty().trim()
                val label = intent.getStringExtra(EXTRA_TARGET_LABEL).orEmpty().trim()
                val blocked = intent.getStringExtra(EXTRA_MANUAL_OVERRIDE_BLOCKED_PKG)?.trim()
                    ?.takeIf { it.isNotEmpty() }
                if (running.get() && source == "app" && pkg.isNotEmpty()) {
                    val currentSnaps = sessionTracker?.currentSessionsSnapshot().orEmpty()
                    if (blocked != null) {
                        val blockedSeq = currentSnaps
                            .filter { it.packageName == blocked && it.isPlaying }
                            .maxOfOrNull { it.lastBecamePlayingSeq }
                            ?: Long.MAX_VALUE
                        blockedUntilNewPlaySeq = blockedUntilNewPlaySeq + (blocked to blockedSeq)
                    }
                    val prevPkg = targetPackage
                    if (prevPkg.isNotBlank() && prevPkg != pkg) {
                        val prevSeq = currentSnaps
                            .filter { it.packageName == prevPkg && it.isPlaying }
                            .maxOfOrNull { it.lastBecamePlayingSeq }
                        if (prevSeq != null) {
                            blockedUntilNewPlaySeq = blockedUntilNewPlaySeq + (prevPkg to prevSeq)
                        }
                    }
                    activeAudioUidSelector.onManualSwitchRequested(
                        currentUid = captureUid,
                        blockedUid = blocked?.let { uidForPackage(it) } ?: -1,
                        newTargetUid = uidForPackage(pkg),
                    )
                    if (pkg != targetPackage && pkg != switchingToPackage) {
                        requestHotSwitchTarget(
                            newPackage = pkg,
                            newLabel = label.ifEmpty { resolveAppLabel(pkg) },
                            trigger = HotSwitchTrigger.MANUAL,
                        )
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_SET_DELAY -> {
                val reqDelay = intent.getIntExtra(EXTRA_DELAY, 0)
                val effectiveMs = if (reqDelay > 0) reqDelay else autoDelayMs(this)
                if (h != 0L && running.get()) {
                    bg("set-delay") {
                        val res = NativeBridge.setPlaybackDelay(h, effectiveMs)
                        if (handle == h && running.get()) {
                            lastStats = NativeBridge.stats(h)
                            event("热更新播放缓冲延迟(${effectiveMs}ms): $res")
                            main.post { updateNotification() }
                        }
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_DISABLE_LOCAL_MUTE -> {
                if (::settingsStore.isInitialized) {
                    settingsStore.keepLocalOutput = true
                }
                if (running.get() && source == "app" && activeEngineMode == CaptureEngineMode.STANDARD) {
                    runRecoveryWork { disableLocalMuteAndRebuildCapture() }
                }
                return START_NOT_STICKY
            }
        }

        source = intent?.getStringExtra(EXTRA_SOURCE) ?: "silent"
        val requestedEngine = CaptureEngineMode.fromId(
            intent?.getStringExtra(EXTRA_CAPTURE_ENGINE) ?: settingsStore.captureEngineMode.id,
        )
        val requestedScope = CaptureScopeMode.fromId(
            intent?.getStringExtra(EXTRA_CAPTURE_SCOPE) ?: settingsStore.captureScopeMode.id,
        )
        val requestedShellAuth = ShellAuthMethod.fromId(
            intent?.getStringExtra(EXTRA_SHELL_AUTH_METHOD) ?: settingsStore.shellAuthMethod.id,
        )
        val policyArgEarly = intent?.getStringExtra(EXTRA_LOCAL_MUTE_POLICY).orEmpty()
        activeKeepLocalOutput = policyArgEarly == "keep_local"
        activeEngineMode = if (source == "app") requestedEngine else CaptureEngineMode.STANDARD
        activeScopeMode = if (source == "app" && activeEngineMode == CaptureEngineMode.WIRELESS_DEBUG) {
            requestedScope
        } else {
            CaptureScopeMode.SINGLE_APP
        }
        activeShellAuthMethod = requestedShellAuth
        val ips = intent?.getStringExtra(EXTRA_IPS).orEmpty()
        val initialIps = parseIps(ips)
        if (!running.get()) {
            activeInitialIps = initialIps
            setActiveReceiverIps(initialIps)
            val earlyVol = if (intent?.hasExtra(EXTRA_PREMUTE) == true) {
                intent.getIntExtra(EXTRA_PREMUTE, currentDefaultMasterVolume())
            } else {
                currentDefaultMasterVolume()
            }
            seedNotificationVolumes(initialIps, earlyVol, emptyMap())
            if (source == "app" && activeScopeMode == CaptureScopeMode.SINGLE_APP) {
                val earlyPkg = intent?.getStringExtra(EXTRA_TARGET_PACKAGE).orEmpty().trim()
                val earlyLabel = intent?.getStringExtra(EXTRA_TARGET_LABEL).orEmpty().trim()
                if (earlyPkg.isNotEmpty()) targetPackage = earlyPkg
                if (earlyLabel.isNotEmpty()) targetLabel = earlyLabel
            }
        }
        // 无感模式无需 mediaProjection 前台类型，彻底避免「正在投屏」系统状态栏提示
        projectionType = source == "app" && activeEngineMode == CaptureEngineMode.STANDARD

        // Android 14+：先进入对应类型的 FGS，再 getMediaProjection（无感模式仅用 mediaPlayback）
        startForegroundCompat()

        localContinuityGuard.cancel("new_cast_started")
        if (running.getAndSet(true)) {
            if (initialIps.isNotEmpty() && h != 0L) {
                externalTakeoverPauseGuard.onManualResumeOrReconnect()
                if (paused && parseCoreTakeoverPauseSignal(lastStats).isExternalTakeoverPaused) {
                    paused = false
                }
                addActiveReceiverIps(initialIps)
                activeInitialIps = activeReceiverIps().toList()
                initialIps.forEach { ip -> NativeBridge.queueAddReceiver(h, ip) }
                lastStats = NativeBridge.stats(h)
                event("已在投送中，合并目标音箱: ${initialIps.joinToString(",")}")
                updateNotification(force = true)
            } else {
                event("已在投送中，忽略重复开始")
            }
            return START_NOT_STICKY
        }
        paused = false
        lastFailMessage = ""
        resetSessionCounters()
        lastStats = mergeConnectingReceivers("", initialIps.toSet())
        updateNotification(force = true)
        acquireLocks()
        registerLifecycleTelemetryReceiver()
        registerBluetoothHeadphoneCallback()

        if (source == "app") {
            if (activeEngineMode == CaptureEngineMode.WIRELESS_DEBUG) {
                val validation = validateSeamlessCapturePrecheck()
                if (validation is CaptureEngineCapabilities.ValidationResult.Rejected) {
                    val locCtx = AppLocaleManager.localizedContext(this)
                    lastFailMessage = validation.message(locCtx)
                    event("无感采集前置校验拒绝：${validation.messageZh}")
                    abortEarlyStart()
                    return START_NOT_STICKY
                }
            }

            if (activeScopeMode == CaptureScopeMode.SINGLE_APP) {
                val pkg = intent?.getStringExtra(EXTRA_TARGET_PACKAGE).orEmpty()
                val cert = intent?.getStringExtra(EXTRA_TARGET_CERT).orEmpty()
                val resolved = resolveTargetOrFail(pkg, cert)
                if (resolved == null) {
                    abortEarlyStart()
                    return START_NOT_STICKY
                }
                targetPackage = resolved.packageName
                targetLabel = intent?.getStringExtra(EXTRA_TARGET_LABEL)?.takeIf { it.isNotBlank() }
                    ?: resolveAppLabel(resolved.packageName)
                targetAutoDetected = intent?.getBooleanExtra(EXTRA_TARGET_AUTO_DETECTED, false) ?: false
                initialBlockedPackage = intent?.getStringExtra(EXTRA_MANUAL_OVERRIDE_BLOCKED_PKG)?.trim()
                    ?.takeIf { it.isNotEmpty() && it != resolved.packageName }
                captureUid = resolved.uid
                event(CaptureSelectionLayers.statusLine(targetPackage, captureUid))
            } else {
                targetPackage = ""
                targetLabel = AppLocaleManager.localizedContext(this).getString(R.string.cast_notif_global_media)
                targetAutoDetected = false
                initialBlockedPackage = null
                captureUid = -1
                event("已显式启用无感全局媒体捕获模式")
            }

            if (activeEngineMode == CaptureEngineMode.STANDARD) {
                val code = intent!!.getIntExtra(EXTRA_PROJ_CODE, 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_PROJ_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_PROJ_DATA)
                }
                val grantSession = intent.getStringExtra(EXTRA_GRANT_SESSION) ?: UUID.randomUUID().toString()
                val decision = sessionPolicy.beginAfterUserGrant(grantSession, code)
                if (decision !is ProjectionSessionPolicy.Decision.ProceedToFgsThenGetProjection ||
                    code != Activity.RESULT_OK || data == null
                ) {
                    event("缺少或无效的 MediaProjection 授权（每次会话需重新授权）")
                    lastFailMessage = AppLocaleManager.localizedContext(this).getString(R.string.cast_err_projection_invalid)
                    abortEarlyStart()
                    return START_NOT_STICKY
                }
                activeGrantSession = grantSession
                // FGS 已启动 → 现在才 getMediaProjection
                val createdProjection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
                if (createdProjection == null) {
                    event("getMediaProjection 返回 null")
                    lastFailMessage = AppLocaleManager.localizedContext(this).getString(R.string.cast_err_projection_null)
                    abortEarlyStart()
                    return START_NOT_STICKY
                }
                registerProjectionCallback(createdProjection)
            }
        }

        val reqDelay = intent?.getIntExtra(EXTRA_DELAY, 0) ?: 0
        val delay = if (reqDelay > 0) reqDelay else autoDelayMs(this)
        val premute = intent?.getIntExtra(EXTRA_PREMUTE, 0) ?: 0
        val volumeConfirmed = intent?.getBooleanExtra(EXTRA_VOLUME_CONFIRMED, false) ?: false
        val speakerVolumesMap = linkedMapOf<String, Int>()
        intent?.getStringExtra(EXTRA_SPEAKER_VOLUMES)?.takeIf { it.isNotBlank() }?.let { rawJson ->
            runCatching {
                val obj = JSONObject(rawJson)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next().trim()
                    val v = obj.optInt(key, -1)
                    if (key.isNotEmpty() && v in 0..100) {
                        speakerVolumesMap[key] = v
                    }
                }
            }
        }
        val ref = intent?.getStringExtra(EXTRA_REF).orEmpty()
        val secs = intent?.getIntExtra(EXTRA_SECS, 0) ?: 0
        seedNotificationVolumes(initialIps, premute, speakerVolumesMap)
        val sessionHandle = NativeBridge.create(source == "silent")
        handle = sessionHandle
        bg("cast-start") {
            val srcLabel = if (source == "app") "app=$targetPackage uid=$captureUid" else "silent"
            event("连接音箱 $ips（source=$srcLabel, delay=${delay}ms${if (reqDelay <= 0) "(自动)" else ""}, 音量=$premute）")
            if (source == "app") {
                val started = synchronized(captureLock) { startCaptureLocked(captureUid, reuseEncoder = false) }
                if (!started) {
                    if (handle == sessionHandle) {
                        stopCast(CastStopDiagnostics.TRIGGER_CAPTURE_START_FAILED)
                        stopSelf()
                    }
                    return@bg
                }
            }
            val authReq = intent?.getIntExtra(EXTRA_AUTH, 0) ?: 0
            event("auth_mode_requested=$authReq (${AuthModeResolve.label(authReq)})")
            NativeBridge.setAuthMode(authReq)
            VolumeSafetyGuard.syncToNative(settingsStore.volumeGuardPolicy())
            val st = NativeBridge.connectWithVolumeConfirm(
                sessionHandle,
                ips,
                delay,
                premute,
                premute,
                ref,
                Build.MODEL ?: "Android",
                volumeConfirmed,
            )
            if (!running.get() || handle != sessionHandle) {
                return@bg
            }
            event("connect 返回：$st")
            if (st.contains("\"error\"") && !st.contains("\"receivers\"")) {
                stopCast(CastStopDiagnostics.TRIGGER_CONNECT_FAILED); stopSelf(); return@bg
            }
            if (::settingsStore.isInitialized) {
                settingsStore.incrementCastSuccessCount()
            }
            speakerVolumesMap.forEach { (ip, vol) ->
                if (vol != premute) {
                    SharedSpeakerVolumeSyncState.recordLocalCommand(ip, vol)
                    NativeBridge.queueSetVolumeChecked(sessionHandle, ip, vol, volumeConfirmed)
                }
            }
            lastStats = st
            if (source == "app") {
                applyLocalMuteForActiveBackend()
                event(localMuteStatusZh)
                main.post { startAutoSourceMonitor() }
            } else {
                publishMute(localMute.skip("silent source"))
            }
            statsLoop()
            if (secs > 0) {
                main.postDelayed(
                    {
                        event("定时 ${secs}s 到，停止")
                        stopCast(
                            trigger = CastStopDiagnostics.TRIGGER_TIMER_EXPIRED,
                            policyMode = DisconnectPolicyMode.MANUAL,
                        )
                        stopSelf()
                    },
                    secs * 1000L,
                )
            }
        }
        return START_NOT_STICKY
    }

    internal fun validateSeamlessCapturePrecheck(
        sdkInt: Int = seamlessPrecheckSdkIntOverrideForTest ?: Build.VERSION.SDK_INT,
        requestedEngine: CaptureEngineMode = activeEngineMode,
        requestedScope: CaptureScopeMode = activeScopeMode,
        shellAuthMethod: ShellAuthMethod = activeShellAuthMethod,
        keepLocalOutput: Boolean = activeKeepLocalOutput,
    ): CaptureEngineCapabilities.ValidationResult {
        val shizukuSnap = if (shellAuthMethod == ShellAuthMethod.SHIZUKU) {
            shizukuStatusOverrideForTest?.invoke() ?: ShizukuAuthClient.queryStatus(this)
        } else {
            null
        }
        val hasPairedCertificate = wirelessPairedOverrideForTest?.invoke()
            ?: if (shellAuthMethod == ShellAuthMethod.WIRELESS_DEBUG) {
                PairingNotificationGuide.keyStore(this).isPaired()
            } else {
                false
            }
        return CaptureEngineCapabilities.forSdkInt(sdkInt).validate(
            requestedEngine = requestedEngine,
            requestedScope = requestedScope,
            hasPairedCertificate = hasPairedCertificate,
            keepLocalOutput = keepLocalOutput,
            shellAuthMethod = shellAuthMethod,
            shizukuBinderReady = shizukuSnap?.binderReady == true,
            shizukuPermissionGranted = shizukuSnap?.permissionGranted == true,
        )
    }

    private fun resolveTargetOrFail(pkgExtra: String, certExtra: String): CaptureTargetResult.Ok? {
        val store = PrefsTargetAppStore(this)
        val saved = store.loadSelection()
        val pkg = pkgExtra.ifBlank { saved?.packageName }
        val expectCert = certExtra.ifBlank { saved?.signingCertSha256 }
        val approvedShared = pkg?.let { store.loadSharedUidConsent(it) }
        val locCtx = com.cozyting.app.ui.AppLocaleManager.localizedContext(this)
        val resolver = CaptureTargetResolver(AndroidPackageIdentityLookup(this))
        return when (val r = resolver.resolveForCapture(pkg, expectCert, approvedShared)) {
            is CaptureTargetResult.Ok -> {
                // 开始时写回最新签名摘要（仍不存 UID）
                val label = saved?.label?.ifBlank { r.packageName } ?: r.packageName
                store.saveSelection(
                    com.cozyting.app.capture.TargetAppSelection(
                        packageName = r.packageName,
                        label = label,
                        signingCertSha256 = r.signingCertSha256,
                    ),
                )
                r
            }
            is CaptureTargetResult.Fail -> {
                lastFailMessage = r.localizedMessage(locCtx)
                event("目标解析失败[${r.reason}]: ${r.messageZh}")
                // 身份变化/卸载时清掉过期选择与旧授权
                if (r.reason == CaptureFailReason.NOT_FOUND ||
                    r.reason == CaptureFailReason.IDENTITY_CHANGED
                ) {
                    pkg?.let { store.clearSharedUidConsent(it) }
                    store.clearSelection()
                }
                null
            }
        }
    }

    @Volatile internal var statsTick = 0

    internal fun resetSessionCounters() {
        pushed = 0L
        dropped = 0L
        statsTick = 0
        pcmBlocks.set(0)
        pcmPeak = 0
        noAudioHintPosted = false
        externalTakeoverPauseGuard.reset()
        allReceiversErrorAutoStopLatched.set(false)
        bluetoothAutoSwitchLatched.set(false)
        cancelPendingBluetoothAutoSwitch("session_reset")
        lastTileAggregateKey = ""
        latestNowPlaying = NowPlayingInfo.unavailable("")
        notifVolumeSyncController.reset()
        cancelDebouncedVolumeNotificationRefresh()
        silenceTracker.reset()
        silenceRecoveryPolicy.reset()
        lifecycleTelemetry.reset()
        activeSilenceHint = ""
        silenceHintMessage = ""
        silenceRecoveryState = SilenceRecoverySnapshot()
    }

    internal fun setCaptureBackendForTest(
        backend: AudioCaptureBackend?,
        uid: Int = 10001,
        keepLocalOutput: Boolean = false,
    ) {
        synchronized(captureLock) {
            captureBackend = backend
            captureUid = uid
            activeKeepLocalOutput = keepLocalOutput
        }
    }

    internal fun setEncoderForTest(enc: AsyncAacEncoder?) {
        synchronized(captureLock) {
            encoder = enc
        }
    }

    private fun runRecoveryWork(task: () -> Unit) {
        val testExec = autoRebuildExecutorForTest
        if (testExec != null) {
            testExec(Runnable { task() })
        } else {
            switchExecutor.execute(task)
        }
    }

    private fun isTargetSessionPlayingOnMain(): Boolean = runCatching {
        val sessions = sessionTracker?.currentSessionsSnapshot().orEmpty()
        when {
            activeScopeMode == CaptureScopeMode.GLOBAL_MEDIA -> sessions.any { it.isPlaying }
            targetPackage.isNotBlank() -> sessions.any { it.packageName == targetPackage && it.isPlaying }
            else -> false
        }
    }.getOrDefault(false)

    internal fun buildPeakZeroDiagSnapshot(phase: String, evidence: PlaybackEvidence): String {
        val am = runCatching { getSystemService(AudioManager::class.java) }.getOrNull()
        val pm = runCatching { getSystemService(PowerManager::class.java) }.getOrNull()
        val audioMode = runCatching { am?.mode ?: -1 }.getOrDefault(-1)
        val musicVol = runCatching { am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1 }.getOrDefault(-1)
        val musicMaxVol = runCatching { am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: -1 }.getOrDefault(-1)
        val musicMuted = runCatching { am?.isStreamMute(AudioManager.STREAM_MUSIC) ?: false }.getOrDefault(false)
        val playbacks = runCatching { am?.activePlaybackConfigurations.orEmpty() }.getOrDefault(emptyList())
        val playbackUsages = runCatching {
            playbacks.map { it.audioAttributes.usage }.distinct().sorted().joinToString(",")
        }.getOrDefault("")
        val interactive = runCatching { pm?.isInteractive }.getOrNull()
        val powerSave = runCatching { pm?.isPowerSaveMode }.getOrNull()
        val batteryExempt = runCatching { pm?.isIgnoringBatteryOptimizations(packageName) }.getOrNull()
        val authLabel = if (activeEngineMode == CaptureEngineMode.WIRELESS_DEBUG) {
            activeShellAuthMethod.id
        } else {
            "n/a"
        }
        return "PEAK_ZERO_DIAG phase=$phase engine=${activeEngineMode.id} scope=${activeScopeMode.id} " +
            "auth=$authLabel target=${targetPackage.ifBlank { "-" }} uid=$captureUid " +
            "keepLocal=$activeKeepLocalOutput muteHandling=${activeMuteHandling.name} " +
            "localMute=${localMuteStatus.name} paused=$paused tick=$statsTick " +
            "silentSecs=${silenceTracker.consecutiveSilentTicks} blocks=${pcmBlocks.get()} " +
            "pushed=$pushed dropped=$dropped everAudible=${silenceTracker.everHadAudiblePcm} " +
            "targetSessionPlaying=${evidence.targetSessionPlaying} isMusicActive=${evidence.isMusicActive} " +
            "audioMode=$audioMode musicVol=$musicVol/$musicMaxVol musicMuted=$musicMuted " +
            "activePlaybacks=${playbacks.size} usages=${playbackUsages.ifBlank { "-" }} " +
            "interactive=$interactive powerSave=$powerSave batteryExempt=$batteryExempt"
    }

    internal fun evaluateSilenceTick(
        targetSessionPlaying: Boolean,
        isMusicActiveOverride: Boolean? = null,
    ): SilenceTickResult {
        if (!running.get() ||
            allReceiversErrorAutoStopLatched.get() ||
            CastReceiverAggregate.evaluate(
                running = true,
                paused = paused,
                statsJson = lastStats,
            ).shouldAutoStopOnAllError
        ) {
            return SilenceTickResult()
        }
        var cachedEvidence: PlaybackEvidence? = null
        fun resolveEvidence(): PlaybackEvidence {
            cachedEvidence?.let { return it }
            val musicActive = isMusicActiveOverride ?: runCatching {
                getSystemService(AudioManager::class.java)?.isMusicActive ?: false
            }.getOrDefault(false)
            return PlaybackEvidence(
                targetSessionPlaying = targetSessionPlaying,
                isMusicActive = musicActive,
            ).also { cachedEvidence = it }
        }

        val result = silenceTracker.onStatsTick(
            isAppSource = source == "app",
            isPaused = paused,
            playbackEvidenceProvider = { resolveEvidence() },
        )
        if (source == "app" && activeEngineMode == CaptureEngineMode.STANDARD) {
            val snap = silenceRecoveryPolicy.snapshot()
            if (snap.active && snap.action == SilenceRecoveryAction.AUTO_REBUILDING && !snap.rebuildInProgress) {
                val inactive = paused || !resolveEvidence().hasPositiveEvidence
                if (inactive) {
                    silenceRecoveryPolicy.onPlaybackPausedOrInactive()?.let { cleared ->
                        silenceRecoveryState = cleared
                        main.post {
                            if (running.get()) {
                                updateNotification(force = false)
                                targetChangeListener?.invoke()
                            }
                        }
                    }
                }
            }
        }
        val phase = result.snapshotPhase
        if (phase != null) {
            val ev = result.playbackEvidence ?: PlaybackEvidence(targetSessionPlaying, false)
            runCatching { AppLog.w(TAG, buildPeakZeroDiagSnapshot(phase, ev)) }
        }
        val hintKind = result.showHint
        if (hintKind != null && hintKind != SilenceHint.NONE) {
            val locCtx = runCatching { AppLocaleManager.localizedContext(this) }.getOrDefault(this)
            val hintRes = when (hintKind) {
                SilenceHint.STARTUP_SILENT -> R.string.cast_hint_startup_silent
                SilenceHint.MID_STREAM_SILENT -> R.string.cast_hint_midstream_silent
                SilenceHint.NONE -> 0
            }
            if (hintRes != 0) {
                val hintText = locCtx.getString(hintRes)
                noAudioHintPosted = true
                activeSilenceHint = hintText
                silenceHintMessage = hintText
                event(hintText)
                main.post {
                    if (running.get()) {
                        updateNotification(force = false)
                        targetChangeListener?.invoke()
                    }
                }
            }
        }
        val sustainedPhase = result.sustainedSilencePhase
        if (sustainedPhase != null) {
            val ev = result.playbackEvidence ?: PlaybackEvidence(targetSessionPlaying, false)
            handleSustainedSilenceRecovery(sustainedPhase, ev)
        }
        return result
    }

    private fun handleSustainedSilenceRecovery(phase: String, evidence: PlaybackEvidence) {
        val nowMs = clockMsProvider()
        when (
            val decision = silenceRecoveryPolicy.onSustainedSilence(
                engineMode = activeEngineMode,
                phase = phase,
                hasPositivePlaybackEvidence = evidence.hasPositiveEvidence,
                keepLocalOutput = activeKeepLocalOutput,
                nowMs = nowMs,
            )
        ) {
            is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild -> {
                silenceRecoveryState = decision.snapshot
                main.post {
                    if (running.get()) {
                        targetChangeListener?.invoke()
                    }
                }
                runRecoveryWork {
                    executeCompatibilityAutoRebuild(decision.attempt, decision.maxAttempts)
                }
            }
            is SilenceRecoveryPolicy.Decision.Exhausted -> {
                silenceRecoveryState = decision.snapshot
                val diagLine = "SILENCE_RECOVERY action=auto_rebuild_exhausted " +
                    "attempts=${decision.snapshot.autoRebuildAttempts}/${decision.snapshot.maxAutoRebuildAttempts} " +
                    "engine=${activeEngineMode.id} keepLocal=$activeKeepLocalOutput " +
                    "localMute=${localMuteStatus.name} suggestedAction=${decision.snapshot.action.name}"
                runCatching { AppLog.w(TAG, diagLine) }
                event(diagLine)
                main.post {
                    if (running.get()) {
                        updateNotification(force = false)
                        targetChangeListener?.invoke()
                    }
                }
            }
            is SilenceRecoveryPolicy.Decision.ShowFallbackOnly -> {
                silenceRecoveryState = decision.snapshot
                val diagLine = "SILENCE_RECOVERY action=suggest_compat_fallback " +
                    "phase=$phase engine=${activeEngineMode.id} scope=${activeScopeMode.id} " +
                    "auth=${activeShellAuthMethod.id} keepLocal=$activeKeepLocalOutput"
                runCatching { AppLog.w(TAG, diagLine) }
                event(diagLine)
                main.post {
                    if (running.get()) {
                        targetChangeListener?.invoke()
                    }
                }
            }
            is SilenceRecoveryPolicy.Decision.Cleared -> {
                silenceRecoveryState = decision.snapshot
                main.post {
                    if (running.get()) {
                        updateNotification(force = false)
                        targetChangeListener?.invoke()
                    }
                }
            }
            is SilenceRecoveryPolicy.Decision.CooldownActive,
            SilenceRecoveryPolicy.Decision.NoOp,
            -> Unit
        }
    }

    private fun executeCompatibilityAutoRebuild(attempt: Int, maxAttempts: Int) {
        synchronized(captureLock) {
            if (!running.get() || source != "app" || activeEngineMode != CaptureEngineMode.STANDARD || paused) {
                silenceRecoveryState = silenceRecoveryPolicy.onRebuildAborted()
                main.post {
                    if (running.get()) {
                        updateNotification(force = false)
                        targetChangeListener?.invoke()
                    }
                }
                return
            }
            val backend = captureBackend
            if (backend == null) {
                val failLine = "SILENCE_RECOVERY action=auto_rebuild_result " +
                    "attempt=$attempt/$maxAttempts ok=false keepLocal=$activeKeepLocalOutput " +
                    "localMute=${localMuteStatus.name} reason=no_backend"
                runCatching { AppLog.w(TAG, failLine) }
                event(failLine)
                silenceRecoveryState = silenceRecoveryPolicy.onRebuildFinished(
                    succeeded = false,
                    keepLocalOutput = activeKeepLocalOutput,
                    nowMs = clockMsProvider(),
                )
                main.post {
                    if (running.get()) {
                        updateNotification(force = false)
                        targetChangeListener?.invoke()
                    }
                }
                return
            }
            val startLine = "SILENCE_RECOVERY action=auto_rebuild_start " +
                "attempt=$attempt/$maxAttempts engine=${activeEngineMode.id} uid=$captureUid " +
                "keepLocal=$activeKeepLocalOutput localMute=${localMuteStatus.name}"
            runCatching { AppLog.w(TAG, startLine) }
            event(startLine)

            // 仅原地重建音频捕获后端，保持 Rust RTSP 会话与 AAC 编码器不断线。
            val result = backend.rebuildCapture(captureUid, activeKeepLocalOutput)
            val finishedAtMs = clockMsProvider()
            when (result) {
                is AudioCaptureBackend.StartResult.Started -> {
                    activeMuteHandling = result.muteHandling
                    encoder?.clearPending()
                    silenceTracker.resetForRecoveryProbe()
                    lifecycleTelemetry.resetCaptureTiming()
                    silenceRecoveryState = silenceRecoveryPolicy.onRebuildFinished(
                        succeeded = true,
                        keepLocalOutput = activeKeepLocalOutput,
                        nowMs = finishedAtMs,
                    )
                    val okLine = "SILENCE_RECOVERY action=auto_rebuild_result " +
                        "attempt=$attempt/$maxAttempts ok=true keepLocal=$activeKeepLocalOutput " +
                        "localMute=${localMuteStatus.name} detail=${result.statusLine}"
                    runCatching { AppLog.i(TAG, okLine) }
                    event(okLine)
                }
                is AudioCaptureBackend.StartResult.Failed -> {
                    silenceRecoveryState = silenceRecoveryPolicy.onRebuildFinished(
                        succeeded = false,
                        keepLocalOutput = activeKeepLocalOutput,
                        nowMs = finishedAtMs,
                    )
                    val errLine = "SILENCE_RECOVERY action=auto_rebuild_result " +
                        "attempt=$attempt/$maxAttempts ok=false keepLocal=$activeKeepLocalOutput " +
                        "localMute=${localMuteStatus.name} detail=${result.messageZh}"
                    runCatching { AppLog.w(TAG, errLine) }
                    event(errLine)
                }
            }
            if (paused) {
                silenceRecoveryPolicy.onPlaybackPausedOrInactive()?.let { cleared ->
                    silenceRecoveryState = cleared
                }
            }
            main.post {
                if (running.get()) {
                    updateNotification(force = false)
                    targetChangeListener?.invoke()
                }
            }
        }
    }

    private fun publishManualRebuildFailure() {
        silenceRecoveryState = silenceRecoveryPolicy.onManualRebuildFailed(keepLocalOutput = true)
        val locCtx = runCatching { AppLocaleManager.localizedContext(this) }.getOrDefault(this)
        val failHint = locCtx.getString(R.string.silence_recovery_compat_reconnect_title)
        activeSilenceHint = failHint
        silenceHintMessage = failHint
    }

    private fun disableLocalMuteAndRebuildCapture() {
        synchronized(captureLock) {
            if (!running.get() || source != "app" || activeEngineMode != CaptureEngineMode.STANDARD) return
            activeKeepLocalOutput = true
            localMute.restore()
            activeMuteHandling = AudioCaptureBackend.LocalMuteHandling.KEEP_LOCAL_OUTPUT
            localMuteStatusResId = 0
            publishMute(localMute.beginMuteForCast(LocalOutputMute.Policy.KEEP_LOCAL_OUTPUT))
            silenceTracker.reset()
            silenceRecoveryPolicy.reset()
            activeSilenceHint = ""
            silenceHintMessage = ""
            silenceRecoveryState = SilenceRecoverySnapshot()

            val startLine = "SILENCE_RECOVERY action=disable_local_mute_start " +
                "engine=${activeEngineMode.id} uid=$captureUid keepLocal=true"
            runCatching { AppLog.i(TAG, startLine) }
            event(startLine)

            val backend = captureBackend
            if (backend == null) {
                val errLine = "SILENCE_RECOVERY action=disable_local_mute_result " +
                    "ok=false keepLocal=true reason=no_backend"
                runCatching { AppLog.w(TAG, errLine) }
                event(errLine)
                publishManualRebuildFailure()
            } else {
                val result = backend.rebuildCapture(captureUid, keepLocalOutput = true)
                when (result) {
                    is AudioCaptureBackend.StartResult.Started -> {
                        activeMuteHandling = result.muteHandling
                        encoder?.clearPending()
                        lifecycleTelemetry.resetCaptureTiming()
                        val okLine = "SILENCE_RECOVERY action=disable_local_mute_result " +
                            "ok=true keepLocal=true detail=${result.statusLine}"
                        runCatching { AppLog.i(TAG, okLine) }
                        event(okLine)
                    }
                    is AudioCaptureBackend.StartResult.Failed -> {
                        val errLine = "SILENCE_RECOVERY action=disable_local_mute_result " +
                            "ok=false keepLocal=true detail=${result.messageZh}"
                        runCatching { AppLog.w(TAG, errLine) }
                        event(errLine)
                        publishManualRebuildFailure()
                    }
                }
            }
            main.post {
                if (running.get()) {
                    updateNotification(force = true)
                    targetChangeListener?.invoke()
                }
            }
        }
    }

    internal fun recordCapturedPcmPeak(framePeak: Int) {
        if (framePeak > pcmPeak) pcmPeak = framePeak
        val hintCleared = silenceTracker.onPcmPeak(framePeak)
        val recoveryResumed = silenceRecoveryPolicy.onAudiblePcm(framePeak, clockMsProvider())
        if (recoveryResumed != null) {
            silenceRecoveryState = recoveryResumed.snapshot
            if (recoveryResumed.resumedAfterRebuild) {
                val resumedLine = "SILENCE_RECOVERY action=audible_resumed " +
                    "attempt=${recoveryResumed.attempt}/${silenceRecoveryPolicy.maxAutoRebuilds} " +
                    "peak=$framePeak keepLocal=$activeKeepLocalOutput " +
                    "localMute=${localMuteStatus.name} afterMs=${recoveryResumed.elapsedSinceRebuildMs}"
                runCatching { AppLog.i(TAG, resumedLine) }
                event(resumedLine)
            }
        }
        if (hintCleared || recoveryResumed != null) {
            if (hintCleared) {
                activeSilenceHint = ""
                silenceHintMessage = ""
            }
            main.post {
                if (running.get()) {
                    updateNotification(force = false)
                    targetChangeListener?.invoke()
                }
            }
        }
    }

    internal fun parseCoreTakeoverPauseSignal(rawStats: String): CoreTakeoverPauseSignal {
        if (rawStats.isBlank()) return CoreTakeoverPauseSignal(isExternalTakeoverPaused = false, epoch = 0L)
        return runCatching {
            val root = JSONObject(rawStats)
            val corePaused = root.optBoolean("paused", false)
            val reason = root.optString("pause_reason", "").trim()
            val extFlag = root.optBoolean("external_takeover_paused", false) ||
                reason.equals("external_takeover", ignoreCase = true)
            val epoch = root.optLong("external_takeover_epoch", 0L).coerceAtLeast(0L)
            CoreTakeoverPauseSignal(isExternalTakeoverPaused = corePaused && extFlag, epoch = epoch)
        }.getOrDefault(CoreTakeoverPauseSignal(isExternalTakeoverPaused = false, epoch = 0L))
    }

    /**
     * 消费 L1 核心 `stats_json` 中的外部接管全员暂停状态：
     * - 首次观测到新一次外部接管暂停时，立即将本地投送状态同步为 `paused = true` 并向当前活跃音源下发一次显式暂停控制；
     * - 后续轮询命中重入守卫直接忽略，绝不重复发送暂停或误触发播放/恢复。
     */
    internal fun syncExternalTakeoverPauseFromStats(rawStats: String): Boolean {
        val signal = parseCoreTakeoverPauseSignal(rawStats)
        if (!externalTakeoverPauseGuard.onStatsSignal(signal)) {
            return false
        }
        paused = true
        encoder?.clearPending()
        lifecycleTelemetry.resetCaptureTiming()
        silenceRecoveryPolicy.onPlaybackPausedOrInactive()?.let { cleared ->
            silenceRecoveryState = cleared
        }
        event("音箱已被语音或外部设备接管，已自动暂停投送（epoch=${signal.epoch}）")
        main.post {
            if (!running.get()) return@post
            if (source == "app") {
                val preferredPkg = if (activeScopeMode == CaptureScopeMode.SINGLE_APP) targetPackage else ""
                val sent = dispatchPauseToActiveAudioSource(preferredPkg)
                AppLog.i(
                    TAG,
                    "EXTERNAL_TAKEOVER_PAUSE_SYNC epoch=${signal.epoch} preferredPkg=${preferredPkg.ifBlank { "-" }} mediaSessionPaused=$sent",
                )
            }
            updateNotification(force = true)
            requestTileRefresh()
            targetChangeListener?.invoke()
        }
        return true
    }

    /**
     * 对比接收端聚合状态（正常 / 暂停 / 重连中 / 部分异常 / 全员异常），仅在状态跃迁时触发快捷磁贴刷新。
     */
    internal fun syncTileStateFromStats(rawStats: String): Boolean {
        if (!running.get()) return false
        val aggregate = CastReceiverAggregate.evaluate(
            running = true,
            paused = paused,
            statsJson = rawStats,
        )
        val key = aggregate.transitionKey(paused)
        if (key == lastTileAggregateKey) return false
        lastTileAggregateKey = key
        requestTileRefresh()
        return true
    }

    /**
     * 检测全部活跃音箱是否进入重连熔断异常（排除外部接管与部分异常）：
     * - 一次性自动结束无效投送、立即释放本机静音/无感单 App 环回采集；
     * - 抑制误报 `SILENCE_RECOVERY`；
     * - 遵循用户「断连后音源行为」偏好（暂停播放 vs 切回本机）；
     * - 通过独立高优先级渠道发送一次性断连提醒通知（绝不在手动停投时发送）。
     */
    internal fun evaluateAllReceiversErrorFromStats(rawStats: String): Boolean {
        if (!running.get()) return false
        val aggregate = CastReceiverAggregate.evaluate(
            running = true,
            paused = paused,
            statsJson = rawStats,
        )
        if (!aggregate.shouldAutoStopOnAllError) {
            return false
        }
        if (!allReceiversErrorAutoStopLatched.compareAndSet(false, true)) {
            return false
        }
        // 立即清空并抑制误报 SILENCE_RECOVERY
        silenceTracker.reset()
        silenceRecoveryPolicy.reset()
        activeSilenceHint = ""
        silenceHintMessage = ""
        silenceRecoveryState = SilenceRecoverySnapshot()

        val snapshotStats = rawStats
        val snapshotFallbackIps = activeInitialIps
        val snapshotDeviceNames = cachedDeviceNamesByIp()
        val policy = currentAbnormalDisconnectPlaybackAction()
        val playbackPaused = source == "app" && policy == PostDisconnectPlaybackAction.PAUSE_PLAYBACK
        event(
            "全部活跃音箱连接异常（${aggregate.errorCount}/${aggregate.totalCount}），" +
                "自动停止投送并释放本机静音[policy=${policy.id}]",
        )
        main.post {
            if (!running.get()) return@post
            val locCtx = runCatching { AppLocaleManager.localizedContext(this) }.getOrDefault(this)
            val alertCopy = CastNotificationFormatter.formatDisconnectAlert(
                statsJson = snapshotStats,
                fallbackIps = snapshotFallbackIps,
                deviceNamesByIp = snapshotDeviceNames,
                playbackPaused = playbackPaused,
                strings = CastNotificationFormatter.DisconnectAlertStrings.fromContext(locCtx),
            )
            lastFailMessage = alertCopy.body
            stopCast(
                trigger = CastStopDiagnostics.TRIGGER_ALL_RECEIVERS_ERROR,
                policyMode = DisconnectPolicyMode.ABNORMAL,
            )
            postDisconnectAlertNotification(alertCopy)
            stopSelf()
        }
        return true
    }

    internal fun seedBluetoothAutoSwitchDevices(
        devices: List<BluetoothAudioDeviceCompat.AudioDeviceSnapshot>,
    ) {
        bluetoothAutoSwitchTracker.seedInitialDevices(devices)
    }

    internal fun handleAudioDevicesRemovedForBluetoothAutoSwitch(
        devices: List<BluetoothAudioDeviceCompat.AudioDeviceSnapshot>,
    ) {
        bluetoothAutoSwitchTracker.onDevicesRemoved(devices)
        val removedIds = devices.mapTo(hashSetOf()) { it.id }
        if (removedIds.isNotEmpty() && pendingBluetoothDevices.keys.removeAll(removedIds)) {
            if (pendingBluetoothDevices.isEmpty() && pendingBluetoothAutoSwitchRunnable != null) {
                cancelPendingBluetoothAutoSwitch("device_removed")
            }
        }
    }

    private fun cancelPendingBluetoothAutoSwitch(reason: String) {
        pendingBluetoothAutoSwitchGeneration++
        val hadPending = pendingBluetoothAutoSwitchRunnable != null || pendingBluetoothDevices.isNotEmpty()
        pendingBluetoothAutoSwitchRunnable?.let { main.removeCallbacks(it) }
        pendingBluetoothAutoSwitchRunnable = null
        pendingBluetoothDevices.clear()
        if (hadPending) {
            AppLog.i(TAG, "BT_HEADPHONE_AUTOSWITCH_CANCELLED reason=$reason")
        }
    }

    /**
     * 处理 `AudioManager.AudioDeviceCallback.onAudioDevicesAdded`：
     * - 严格忽略起投前存量设备与非蓝牙媒体输出设备（SCO/有线/USB/输入源）；
     * - 仅在活跃投送中且用户开启开关时启动可取消短防抖（默认 350ms），避开系统 A2DP 活跃设备切换与 AVRCP 握手竞态；
     * - 若防抖窗口内蓝牙断开、投送已停止或开关关闭则自动取消；窗口稳定后自动停投、释放本机静音/环回并强制继续在蓝牙耳机播放，
     *   且绝不触发异常断连提醒横幅或静音恢复告警。
     */
    internal fun handleAudioDevicesAddedForBluetoothAutoSwitch(
        devices: List<BluetoothAudioDeviceCompat.AudioDeviceSnapshot>,
    ): Boolean {
        if (bluetoothAutoSwitchLatched.get()) return false
        val triggered = bluetoothAutoSwitchTracker.onDevicesAdded(
            devices = devices,
            isCasting = running.get(),
            toggleEnabled = isBluetoothAutoSwitchEnabled(),
        ) ?: return false
        if (!running.get()) return false

        pendingBluetoothDevices[triggered.id] = triggered
        val delayMs = bluetoothAutoSwitchDebounceMsForTest.coerceAtLeast(0L)
        val myGen = ++pendingBluetoothAutoSwitchGeneration
        pendingBluetoothAutoSwitchRunnable?.let { main.removeCallbacks(it) }
        val runnable = Runnable {
            if (pendingBluetoothAutoSwitchGeneration != myGen) return@Runnable
            pendingBluetoothAutoSwitchRunnable = null
            val activeDevice = pendingBluetoothDevices.values.lastOrNull()
            pendingBluetoothDevices.clear()
            if (activeDevice == null || !running.get()) {
                AppLog.i(TAG, "BT_HEADPHONE_AUTOSWITCH_CANCELLED reason=not_running")
                return@Runnable
            }
            if (!isBluetoothAutoSwitchEnabled()) {
                AppLog.i(TAG, "BT_HEADPHONE_AUTOSWITCH_CANCELLED reason=toggle_disabled")
                return@Runnable
            }
            if (!bluetoothAutoSwitchLatched.compareAndSet(false, true)) return@Runnable

            silenceTracker.reset()
            silenceRecoveryPolicy.reset()
            activeSilenceHint = ""
            silenceHintMessage = ""
            silenceRecoveryState = SilenceRecoverySnapshot()
            AutoConnectSessionGuard.onManualLocalPlaybackStop()

            event("检测到新连接蓝牙耳机（type=${activeDevice.type}），已自动停止投送并切回蓝牙耳机播放")
            AppLog.i(
                TAG,
                "BT_HEADPHONE_AUTOSWITCH_STOP deviceId=${activeDevice.id} deviceType=${activeDevice.type} debounceMs=$delayMs",
            )
            stopCast(
                trigger = CastStopDiagnostics.TRIGGER_BLUETOOTH_HEADPHONES_CONNECTED,
                policyMode = DisconnectPolicyMode.BLUETOOTH_AUTOSWITCH,
            )
            stopSelf()
        }
        pendingBluetoothAutoSwitchRunnable = runnable
        main.postDelayed(runnable, delayMs)
        AppLog.i(
            TAG,
            "BT_HEADPHONE_AUTOSWITCH_SCHEDULED deviceId=${triggered.id} deviceType=${triggered.type} debounceMs=$delayMs",
        )
        return true
    }

    internal fun registerBluetoothHeadphoneCallback() {
        if (bluetoothAudioCallbackRegistered) return
        val am = runCatching { getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        bluetoothAutoSwitchTracker.reset()
        runCatching {
            val initialOutputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                ?.map(BluetoothAudioDeviceCompat::fromAudioDeviceInfo)
                .orEmpty()
            bluetoothAutoSwitchTracker.seedInitialDevices(initialOutputs)
        }
        val registered = runCatching {
            am.registerAudioDeviceCallback(bluetoothAudioDeviceCallback, main)
            true
        }.getOrDefault(false)
        if (registered) {
            bluetoothAudioCallbackRegistered = true
        }
    }

    internal fun unregisterBluetoothHeadphoneCallback() {
        cancelPendingBluetoothAutoSwitch("callback_unregistered")
        if (!bluetoothAudioCallbackRegistered) return
        bluetoothAudioCallbackRegistered = false
        val am = runCatching { getSystemService(AudioManager::class.java) }.getOrNull()
        if (am != null) {
            runCatching { am.unregisterAudioDeviceCallback(bluetoothAudioDeviceCallback) }
        }
        bluetoothAutoSwitchTracker.reset()
    }

    private fun isNotificationListenerPermissionGranted(): Boolean =
        notificationListenerEnabledOverrideForTest?.invoke()
            ?: NowPlayingTracker.isNotificationListenerEnabled(applicationContext)

    private fun findPlayingTargetSessionBeforeStop(
        preferredPackage: String,
    ): ActiveMediaSessionSelector.SessionSnapshot? {
        val existing = sessionTracker
        if (existing != null) {
            return runCatching { existing.findPlayingTargetSession(preferredPackage) }.getOrNull()
        }
        val transient = NowPlayingTracker(
            context = applicationContext,
            onUpdate = {},
            publishMetadata = false,
        )
        return try {
            runCatching { transient.findPlayingTargetSession(preferredPackage) }.getOrNull()
        } finally {
            runCatching { transient.stop() }
        }
    }

    private fun dispatchPauseToActiveAudioSource(preferredPackage: String): Boolean {
        pauseActiveAudioSourceOverrideForTest?.let { return it(preferredPackage) }
        val existing = sessionTracker
        if (existing != null) {
            return runCatching { existing.pauseActiveSession(preferredPackage) }.getOrDefault(false)
        }
        val transient = NowPlayingTracker(
            context = this,
            onUpdate = {},
            publishMetadata = false,
        )
        return try {
            runCatching { transient.pauseActiveSession(preferredPackage) }.getOrDefault(false)
        } finally {
            runCatching { transient.stop() }
        }
    }

    private fun statsLoop() {
        main.post(object : Runnable {
            override fun run() {
                if (!running.get() || handle == 0L) return
                val h = handle
                val targetSessionPlaying = isTargetSessionPlayingOnMain()
                bg("stats") {
                    if (!running.get() || handle != h) return@bg
                    val rawStats = NativeBridge.stats(h)
                    if (!running.get() || handle != h) return@bg
                    lastStats = rawStats
                    syncExternalTakeoverPauseFromStats(rawStats)
                    syncTileStateFromStats(rawStats)
                    syncNotificationVolumeFromStats(rawStats)
                    AppLog.i(TAG, "STATS pushed=$pushed dropped=$dropped " + lastStats)
                    if (evaluateAllReceiversErrorFromStats(rawStats)) {
                        return@bg
                    }
                    runCatching {
                        val lat = JSONObject(lastStats).optJSONObject("latency")
                        if (lat != null) {
                            AppLog.i(
                                TAG,
                                "LATENCY kind=${lat.optString("kind")} e2e=${lat.opt("e2e_est_ms")} " +
                                    "ahead=${lat.opt("schedule_ahead_ms")} delay_ms=${lat.optLong("playback_delay_ms")} " +
                                    "flushed_aus=${lat.optLong("feed_flushed_aus_at_start")} " +
                                    "def=${lat.optString("definition").take(120)}",
                            )
                        }
                    }
                    val tick = ++statsTick
                    evaluateSilenceTick(targetSessionPlaying)
                    val audioMode = runCatching { getSystemService(AudioManager::class.java)?.mode }.getOrNull()
                    if (audioMode != null) {
                        lifecycleTelemetry.recordAudioModeIfChanged(
                            audioMode = audioMode,
                            engine = activeEngineMode.id,
                            nowMs = clockMsProvider(),
                        )?.let { AppLog.i(TAG, it) }
                    }
                    // 主路径为系统 MediaSession 事件回调；此处仅每 10 秒低频兜底一次且仅在快照变化时触发业务
                    if (source == "app" && tick % 10 == 0 && settingsStore.autoDetectAudioSource) {
                        main.post {
                            if (running.get() && source == "app") sessionTracker?.refresh()
                        }
                    }
                    // 文案或设备状态变化时立即刷新通知，无变化时不重复打扰系统通知栏
                    main.post { updateNotification(force = false) }
                }
                // 1s 刷新，供界面持续更新延迟诊断
                main.postDelayed(this, 1000)
            }
        })
    }

    private fun cachedDeviceNamesByIp(): Map<String, String> = runCatching {
        if (!::deviceStore.isInitialized) return@runCatching emptyMap<String, String>()
        deviceStore.loadDevices()
            .filter { it.isCastSink && it.id.isNotBlank() && it.name.isNotBlank() }
            .associate { it.id to it.name }
    }.getOrDefault(emptyMap())

    private fun formatNotificationCopy(): CastNotificationFormatter.NotificationCopy {
        val locCtx = com.cozyting.app.ui.AppLocaleManager.localizedContext(this)
        val np = latestNowPlaying
        return CastNotificationFormatter.format(
            source = source,
            scopeMode = activeScopeMode,
            targetLabel = targetLabel,
            targetPackage = targetPackage,
            paused = paused,
            statsJson = lastStats,
            fallbackIps = activeInitialIps,
            deviceNamesByIp = cachedDeviceNamesByIp(),
            strings = CastNotificationFormatter.Strings.fromContext(locCtx),
            trackTitle = if (source == "app" && np.available) np.title else null,
            trackArtist = if (source == "app" && np.available) np.artist else null,
        )
    }

    private fun formatCapsuleShortText(locCtx: Context, muted: Boolean): String =
        CastNotificationFormatter.formatCapsuleText(
            paused = paused,
            statsJson = lastStats,
            fallbackIps = activeInitialIps,
            volumePercent = displayedNotificationVolume,
            isMuted = muted,
            strings = CastNotificationFormatter.CapsuleStrings.fromContext(locCtx),
        )

    internal fun computeNotificationSignature(
        copy: CastNotificationFormatter.NotificationCopy,
        liveUpdatesActive: Boolean,
        shortCriticalText: String?,
        hasControllableMedia: Boolean,
        mediaPlaying: Boolean,
        muted: Boolean,
    ): String {
        val art = if (source == "app") latestNowPlaying.artwork?.takeUnless { it.isRecycled } else null
        val artKey = NowPlayingInfo.artworkSignature(art)
        return listOf(
            liveUpdatesActive,
            paused,
            copy.title,
            copy.collapsedText,
            copy.expandedText.orEmpty(),
            activeSilenceHint,
            if (liveUpdatesActive) shortCriticalText.orEmpty() else "",
            hasControllableMedia,
            if (hasControllableMedia) mediaPlaying else muted,
            artKey,
        ).joinToString("|")
    }

    internal fun buildNotification(copy: CastNotificationFormatter.NotificationCopy = formatNotificationCopy()): Notification {
        val locCtx = com.cozyting.app.ui.AppLocaleManager.localizedContext(this)
        val sdkInt = currentLiveUpdateSdkInt()
        val liveUpdatesActive = LiveUpdateNotificationCompat.shouldUseLiveUpdates(
            userEnabled = isLiveUpdateCapsuleEnabled(),
            sdkInt = sdkInt,
        )
        val channelId = if (liveUpdatesActive) LIVE_CHANNEL else CHANNEL
        val hasMediaControls = hasControllableMediaSession()
        val mediaPlaying = if (hasMediaControls) isNotificationMediaPlaying() else false
        val muted = isNotificationEffectivelyMuted()
        val shortCriticalText = if (liveUpdatesActive) formatCapsuleShortText(locCtx, muted) else null

        val servicePi = { action: String, code: Int ->
            PendingIntent.getService(
                this,
                code,
                Intent(this, CastService::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            Intent(this, CastService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_STOP_SOURCE, STOP_SOURCE_NOTIFICATION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // 直接以 Activity PendingIntent 拉起透明悬浮控制卡（绝不经 BroadcastReceiver / Service 跳板，规避 Android 12+ 限制）
        val openQuickPanel = PendingIntent.getActivity(
            this,
            9,
            QuickCastPanelActivity.createLaunchIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hint = activeSilenceHint
        val collapsedContent = hint.ifBlank { copy.collapsedText }
        val expandedContent = when {
            hint.isNotBlank() && !copy.expandedText.isNullOrBlank() -> "$hint\n${copy.expandedText}"
            hint.isNotBlank() -> "$hint\n${copy.collapsedText}"
            else -> copy.expandedText
        }
        val builder = Notification.Builder(this, channelId)
            .setContentTitle(copy.title)
            .setContentText(collapsedContent)
            .setSmallIcon(if (paused) android.R.drawable.ic_media_pause else R.drawable.ic_stat_miplay)
            .setContentIntent(openQuickPanel)
            .setOnlyAlertOnce(true)
            .setOngoing(true)

        val art = if (source == "app") latestNowPlaying.artwork?.takeUnless { it.isRecycled } else null
        if (art != null) {
            builder.setLargeIcon(art)
        }
        if (!expandedContent.isNullOrBlank()) {
            builder.setStyle(Notification.BigTextStyle().bigText(expandedContent))
        }

        // 展开态底部快捷操作（严格不超过 3 个按钮）：
        // - 存在可控制活跃媒体会话：上一首 / 播放或暂停 / 下一首（复用 NowPlayingTracker + MediaControlDispatchPolicy）
        // - 无可控制媒体会话：静音或取消静音 / 停止
        if (hasMediaControls) {
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    locCtx.getString(R.string.cast_action_prev),
                    servicePi(ACTION_MEDIA_PREVIOUS, 11),
                ).build(),
            )
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    locCtx.getString(if (mediaPlaying) R.string.cast_action_pause else R.string.cast_action_play),
                    servicePi(ACTION_MEDIA_PLAY_PAUSE, 12),
                ).build(),
            )
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    locCtx.getString(R.string.cast_action_next),
                    servicePi(ACTION_MEDIA_NEXT, 13),
                ).build(),
            )
        } else {
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    locCtx.getString(if (muted) R.string.cast_action_unmute else R.string.cast_action_mute),
                    servicePi(ACTION_TOGGLE_MUTE, 14),
                ).build(),
            )
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    locCtx.getString(R.string.cast_action_stop),
                    stopPi,
                ).build(),
            )
        }

        if (liveUpdatesActive) {
            LiveUpdateNotificationCompat.applyLiveUpdate(
                builder = builder,
                enabled = true,
                shortCriticalText = shortCriticalText,
                sdkInt = sdkInt,
                shortCriticalTextApplier = shortCriticalTextApplierForTest,
            )
        }
        return builder.build()
    }

    internal fun updateNotification(force: Boolean = true) {
        if (!running.get()) return
        val locCtx = com.cozyting.app.ui.AppLocaleManager.localizedContext(this)
        val sdkInt = currentLiveUpdateSdkInt()
        val liveUpdatesActive = LiveUpdateNotificationCompat.shouldUseLiveUpdates(
            userEnabled = isLiveUpdateCapsuleEnabled(),
            sdkInt = sdkInt,
        )
        val copy = formatNotificationCopy()
        val hasMediaControls = hasControllableMediaSession()
        val mediaPlaying = if (hasMediaControls) isNotificationMediaPlaying() else false
        val muted = isNotificationEffectivelyMuted()
        val shortCriticalText = if (liveUpdatesActive) formatCapsuleShortText(locCtx, muted) else null
        val signature = computeNotificationSignature(
            copy = copy,
            liveUpdatesActive = liveUpdatesActive,
            shortCriticalText = shortCriticalText,
            hasControllableMedia = hasMediaControls,
            mediaPlaying = mediaPlaying,
            muted = muted,
        )
        if (!force && signature == lastNotificationSignature) return
        ensureNotificationChannels(locCtx, sdkInt)
        lastNotificationSignature = signature
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(copy))
    }

    private fun resolveAppLabel(pkg: String): String =
        runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg.substringAfterLast('.').ifBlank { pkg })

    private fun packagesForUid(uid: Int): List<String> =
        if (uid <= 0) {
            emptyList()
        } else {
            runCatching { packageManager.getPackagesForUid(uid)?.toList().orEmpty() }.getOrDefault(emptyList())
        }

    private fun uidForPackage(pkg: String): Int =
        if (pkg.isBlank()) {
            -1
        } else {
            runCatching { packageManager.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
        }

    private fun startAutoSourceMonitor() {
        val pendingInitialBlocked = initialBlockedPackage
        stopAutoSourceMonitor()
        if (!running.get() || source != "app") return
        initialBlockedPackage = pendingInitialBlocked
        initialSessionsSnapshotted = false
        blockedUntilNewPlaySeq = emptyMap()
        activeAudioUidSelector.reset()
        if (activeScopeMode == CaptureScopeMode.SINGLE_APP) {
            pendingInitialBlocked?.let { blockedPkg ->
                val blockedUid = uidForPackage(blockedPkg)
                if (blockedUid > 0 && blockedUid != captureUid) {
                    activeAudioUidSelector.suppressUidUntilStopped(blockedUid)
                }
            }
            autoSourceMonitorActive = true
        }
        sessionTracker = NowPlayingTracker(
            context = this,
            onUpdate = { info -> onNotificationNowPlayingUpdated(info) },
            onSessionsChanged = { sessions -> onActiveSessionsChanged(sessions) },
            publishMetadata = true,
            ignoreSameStateProgressUpdates = true,
        ).also { it.start() }
    }

    private fun stopAutoSourceMonitor() {
        autoSourceMonitorActive = false
        sessionTracker?.stop()
        sessionTracker = null
        latestNowPlaying = NowPlayingInfo.unavailable("")
        activeAudioUidSelector.reset()
        blockedUntilNewPlaySeq = emptyMap()
        initialBlockedPackage = null
        initialSessionsSnapshotted = false
    }

    private fun onShellActiveMediaUids(activeMediaUids: List<Int>) {
        if (!autoSourceMonitorActive || !running.get()) {
            activeAudioUidSelector.reset()
            return
        }
        val globalEnabled = if (::settingsStore.isInitialized) settingsStore.autoDetectAudioSource else false
        val configuredSourceMode = if (::settingsStore.isInitialized) settingsStore.sourceMode else source
        val effectiveSourceMode = if (source == "app" && configuredSourceMode == "app") "app" else "silent"
        val favs = if (::targetStore.isInitialized) targetStore.loadFavoriteSources() else emptyList()
        val decision = activeAudioUidSelector.onHeartbeat(
            input = ActiveAudioUidSelector.Input(
                isCasting = running.get(),
                engineMode = activeEngineMode,
                scopeMode = activeScopeMode,
                sourceMode = effectiveSourceMode,
                globalAutoDetectEnabled = globalEnabled,
                currentSelectedPackage = targetPackage,
                currentSelectedUid = captureUid,
                selfPackage = packageName,
                selfUid = Process.myUid(),
                favoriteSources = favs,
                activeMediaUids = activeMediaUids,
                nowMs = clockMsProvider(),
                switchInProgress = switchingToPackage != null,
            ),
            packagesForUid = { uid -> packagesForUid(uid) },
        )
        val switchTo = decision as? ActiveAudioUidSelector.Decision.SwitchTo ?: return
        if (switchTo.packageName == targetPackage || switchTo.packageName == switchingToPackage) return
        requestHotSwitchTarget(
            newPackage = switchTo.packageName,
            newLabel = resolveAppLabel(switchTo.packageName),
            trigger = HotSwitchTrigger.ACTIVE_AUDIO_UID,
            candidateUid = switchTo.uid,
        )
    }

    private fun onActiveSessionsChanged(sessions: List<ActiveMediaSessionSelector.SessionSnapshot>) {
        if (!running.get() || source != "app" || activeScopeMode != CaptureScopeMode.SINGLE_APP) return
        if (!initialSessionsSnapshotted) {
            initialSessionsSnapshotted = true
            val initialBlocked = linkedMapOf<String, Long>()
            for (snap in sessions) {
                if (snap.isPlaying && snap.packageName.isNotBlank() && snap.packageName != targetPackage) {
                    val prev = initialBlocked[snap.packageName]
                    if (prev == null || snap.lastBecamePlayingSeq > prev) {
                        initialBlocked[snap.packageName] = snap.lastBecamePlayingSeq
                    }
                }
            }
            initialBlockedPackage?.let { pkg ->
                if (pkg !in initialBlocked) {
                    val maxSeq = sessions
                        .filter { it.packageName == pkg && it.isPlaying }
                        .maxOfOrNull { it.lastBecamePlayingSeq }
                    if (maxSeq != null) initialBlocked[pkg] = maxSeq
                }
            }
            blockedUntilNewPlaySeq = initialBlocked
        } else {
            blockedUntilNewPlaySeq = ActiveMediaSessionSelector.pruneBlockedPackages(
                blockedUntilNewPlaySeq = blockedUntilNewPlaySeq,
                sessions = sessions,
            )
        }

        if (!settingsStore.autoDetectAudioSource || settingsStore.sourceMode != "app") return
        val favs = targetStore.loadFavoriteSources()
        if (favs.isEmpty()) return

        val candidate = ActiveMediaSessionSelector.selectAutoDetectCandidate(
            sessions = sessions,
            favoriteSources = favs,
            isCasting = true,
            currentSelectedPackage = targetPackage,
            selfPackage = packageName,
            blockedUntilNewPlaySeq = blockedUntilNewPlaySeq,
        ) ?: return

        val decision = AutoSourceSelectionPolicy.decide(
            AutoSourceSelectionPolicy.Input(
                globalAutoDetectEnabled = settingsStore.autoDetectAudioSource,
                isCasting = true,
                sourceMode = settingsStore.sourceMode,
                currentSelectedPackage = targetPackage,
                selfPackage = packageName,
                nowPlayingPackage = candidate.packageName,
                nowPlayingIsPlaying = candidate.isPlaying,
                favoriteSources = favs,
            ),
        )
        val nextPkg = (decision as? AutoSourceSelectionPolicy.Decision.AutoSelect)?.packageName ?: return
        if (nextPkg == targetPackage || nextPkg == switchingToPackage) return
        requestHotSwitchTarget(
            newPackage = nextPkg,
            newLabel = resolveAppLabel(nextPkg),
            trigger = HotSwitchTrigger.MEDIA_SESSION,
        )
    }

    private fun onHotSwitchSucceededOnMain(
        trigger: HotSwitchTrigger,
        previousPackage: String,
        previousUid: Int,
        newPackage: String,
        newUid: Int,
    ) {
        if (!running.get()) return
        activeAudioUidSelector.onTargetSwitched(
            previousUid = previousUid,
            newUid = newUid,
            suppressCurrentlyActiveOthers = trigger == HotSwitchTrigger.MANUAL,
        )
        if (trigger != HotSwitchTrigger.MEDIA_SESSION &&
            previousPackage.isNotBlank() &&
            previousPackage != newPackage
        ) {
            val prevPlayingSeq = sessionTracker?.currentSessionsSnapshot()
                ?.filter { it.packageName == previousPackage && it.isPlaying }
                ?.maxOfOrNull { it.lastBecamePlayingSeq }
            if (prevPlayingSeq != null) {
                blockedUntilNewPlaySeq = blockedUntilNewPlaySeq + (previousPackage to prevPlayingSeq)
            }
        }
    }

    private fun requestHotSwitchTarget(
        newPackage: String,
        newLabel: String,
        trigger: HotSwitchTrigger,
        candidateUid: Int = -1,
    ) {
        switchingToPackage = newPackage
        switchExecutor.execute {
            try {
                hotSwitchCaptureTarget(newPackage, newLabel, trigger, candidateUid)
            } finally {
                main.post {
                    if (switchingToPackage == newPackage) switchingToPackage = null
                }
            }
        }
    }

    private fun applyLocalMuteForActiveBackend() {
        when (activeMuteHandling) {
            AudioCaptureBackend.LocalMuteHandling.ISOLATED_APP_LOOPBACK -> {
                localMute.skip("isolated single-app loopback mute")
                localMuteStatus = LocalOutputMute.Status.ACTIVE_VERIFIED
                localMuteStatusResId = R.string.cast_mute_status_single_app
                localMuteStatusZh = "单 App 本机静音已生效（无感环回，不影响其他 App 手机出声）"
                AppLog.i(TAG, "LOCAL_MUTE mode=ISOLATED_APP_LOOPBACK msg=$localMuteStatusZh")
            }
            AudioCaptureBackend.LocalMuteHandling.SYSTEM_ROUTE_LOOPBACK -> {
                localMute.skip("system route loopback")
                localMuteStatus = LocalOutputMute.Status.ACTIVE_VERIFIED
                localMuteStatusResId = R.string.cast_mute_status_global
                localMuteStatusZh = "全局媒体本机静音已生效（无感环回路由）"
                AppLog.i(TAG, "LOCAL_MUTE mode=SYSTEM_ROUTE_LOOPBACK msg=$localMuteStatusZh")
            }
            AudioCaptureBackend.LocalMuteHandling.KEEP_LOCAL_OUTPUT -> {
                localMuteStatusResId = 0
                publishMute(localMute.beginMuteForCast(LocalOutputMute.Policy.KEEP_LOCAL_OUTPUT))
            }
            AudioCaptureBackend.LocalMuteHandling.MANAGED_BY_GLOBAL_STREAM_MUTE -> {
                localMuteStatusResId = 0
                publishMute(localMute.beginMuteForCast(LocalOutputMute.Policy.GLOBAL_STREAM_MUTE))
            }
        }
    }

    /**
     * 在保持当前采集后端与音箱投送会话不断线的前提下，按严格单 UID 热切换捕获目标。
     * 任何解析或重建失败一律 fail-closed（尝试恢复原 UID，无法恢复则停止会话），绝不退化全系统捕获。
     */
    internal fun hotSwitchCaptureTarget(
        newPackage: String,
        newLabel: String,
        trigger: HotSwitchTrigger,
        candidateUid: Int = -1,
    ) {
        synchronized(captureLock) {
            val backend = captureBackend ?: return
            if (!running.get() || source != "app" || activeScopeMode != CaptureScopeMode.SINGLE_APP) return
            if (newPackage.isBlank() || newPackage == targetPackage) return

            val autoDetected = trigger != HotSwitchTrigger.MANUAL
            val locCtx = com.cozyting.app.ui.AppLocaleManager.localizedContext(this)
            val modeLabel = if (autoDetected) "自动" else "手动"
            val approvedShared = targetStore.loadSharedUidConsent(newPackage)
            val resolver = CaptureTargetResolver(packageIdentityLookupForTest ?: AndroidPackageIdentityLookup(this))
            val resolved = when (val r = resolver.resolveForCapture(newPackage, approvedSharedUidPackages = approvedShared)) {
                is CaptureTargetResult.Ok -> r
                is CaptureTargetResult.Fail -> {
                    event("${modeLabel}切换音源被拒绝[${r.reason}]: ${r.messageZh}")
                    if (trigger == HotSwitchTrigger.ACTIVE_AUDIO_UID && candidateUid > 0) {
                        main.post { activeAudioUidSelector.suppressUidUntilStopped(candidateUid) }
                    }
                    if (!autoDetected) {
                        hotSwitchFeedback.set(locCtx.getString(R.string.cast_hotswitch_rejected, r.localizedMessage(locCtx)))
                        main.post { targetChangeListener?.invoke() }
                    }
                    return
                }
            }
            if (trigger == HotSwitchTrigger.ACTIVE_AUDIO_UID && candidateUid > 0 && resolved.uid != candidateUid) {
                event(
                    "${modeLabel}切换音源被拒绝[UID_MISMATCH]: 活跃发声 uid=$candidateUid 与目标应用解析 uid=${resolved.uid} 不一致（已 Fail-Closed 拒绝）",
                )
                AppLog.w(
                    TAG,
                    "hotSwitchCaptureTarget Fail-Closed rejected UID mismatch: pkg=$newPackage candidateUid=$candidateUid resolvedUid=${resolved.uid}",
                )
                main.post { activeAudioUidSelector.suppressUidUntilStopped(candidateUid) }
                return
            }
            val prevPkg = targetPackage
            val prevUid = captureUid
            val prevLabel = targetLabel.ifBlank { prevPkg.substringAfterLast('.') }
            val triggerTag = when (trigger) {
                HotSwitchTrigger.MANUAL -> "手动"
                HotSwitchTrigger.MEDIA_SESSION -> "自动"
                HotSwitchTrigger.ACTIVE_AUDIO_UID -> "发声自动"
            }
            event("正在${triggerTag}热切换音源：$prevLabel -> $newLabel（uid $prevUid -> ${resolved.uid}）")

            when (val switched = backend.hotSwitchUid(resolved.uid, activeKeepLocalOutput)) {
                is AudioCaptureBackend.StartResult.Started -> {
                    activeMuteHandling = switched.muteHandling
                    encoder?.clearPending()
                    targetPackage = resolved.packageName
                    targetLabel = newLabel
                    targetAutoDetected = autoDetected
                    captureUid = resolved.uid
                    noAudioHintPosted = false
                    silenceTracker.reset()
                    silenceRecoveryPolicy.reset()
                    lifecycleTelemetry.resetCaptureTiming()
                    activeSilenceHint = ""
                    silenceHintMessage = ""
                    silenceRecoveryState = SilenceRecoverySnapshot()
                    lastFailMessage = ""
                    targetStore.saveSelection(
                        TargetAppSelection(
                            packageName = resolved.packageName,
                            label = newLabel,
                            signingCertSha256 = resolved.signingCertSha256,
                        ),
                    )
                    if (!autoDetected) {
                        hotSwitchFeedback.set(locCtx.getString(R.string.cast_hotswitch_ok, newLabel))
                    }
                    event(
                        when (trigger) {
                            HotSwitchTrigger.MANUAL -> "已切换音源：$newLabel（uid=${resolved.uid}）"
                            HotSwitchTrigger.MEDIA_SESSION -> "已自动切换音源：$newLabel（uid=${resolved.uid}）"
                            HotSwitchTrigger.ACTIVE_AUDIO_UID -> "已按活跃发声自动切换音源：$newLabel（uid=${resolved.uid}）"
                        },
                    )
                    main.post {
                        onHotSwitchSucceededOnMain(
                            trigger = trigger,
                            previousPackage = prevPkg,
                            previousUid = prevUid,
                            newPackage = resolved.packageName,
                            newUid = resolved.uid,
                        )
                        updateNotification()
                        targetChangeListener?.invoke()
                    }
                }
                is AudioCaptureBackend.StartResult.Failed -> {
                    if (switched.messageZh.contains("已恢复原音源")) {
                        lastFailMessage = ""
                        event("无法热切换至 $newLabel，已保持当前音源 $prevLabel：${switched.messageZh}")
                        if (trigger == HotSwitchTrigger.ACTIVE_AUDIO_UID) {
                            val failedUid = if (candidateUid > 0) candidateUid else resolved.uid
                            if (failedUid > 0) {
                                main.post { activeAudioUidSelector.suppressUidUntilStopped(failedUid) }
                            }
                        }
                        if (!autoDetected) {
                            hotSwitchFeedback.set(locCtx.getString(R.string.cast_hotswitch_reverted, newLabel, prevLabel))
                        }
                        main.post {
                            updateNotification()
                            targetChangeListener?.invoke()
                        }
                    } else {
                        lastFailMessage = locCtx.getString(R.string.cast_hotswitch_stopped, newLabel, switched.messageZh)
                        event(lastFailMessage)
                        main.post {
                            stopCast(CastStopDiagnostics.TRIGGER_HOT_SWITCH_FAILED)
                            stopSelf()
                            targetChangeListener?.invoke()
                        }
                    }
                }
            }
        }
    }

    /** 仅停止当前采集后端（保留编码器、MediaProjection 与音箱连接）。 */
    private fun stopCaptureOnlyLocked() {
        val oldBackend = captureBackend
        captureBackend = null
        runCatching { oldBackend?.stop() }
    }

    /** 启动当前采集后端（MediaProjectionBackend 或 ShellCaptureBackend）；失败一律 fail-closed。 */
    private fun startCaptureLocked(uid: Int, reuseEncoder: Boolean): Boolean {
        val backend: AudioCaptureBackend = when (activeEngineMode) {
            CaptureEngineMode.STANDARD -> {
                val proj = projection
                if (proj == null) {
                    lastFailMessage = AppLocaleManager.localizedContext(this).getString(R.string.cast_err_projection_unavailable)
                    event(lastFailMessage)
                    return false
                }
                MediaProjectionBackend(
                    projection = proj,
                    isSessionRunning = { running.get() },
                    onEvent = { event(it) },
                )
            }
            CaptureEngineMode.WIRELESS_DEBUG -> {
                ShellCaptureBackend(
                    context = applicationContext,
                    isSessionRunning = { running.get() },
                    onEvent = { event(it) },
                    authMethod = activeShellAuthMethod,
                    onActiveMediaUids = { uids ->
                        if (autoSourceMonitorActive && running.get()) {
                            main.post { onShellActiveMediaUids(uids) }
                        }
                    },
                )
            }
        }

        val sessionHandle = handle
        val existingEncoder = encoder
        val enc = if (reuseEncoder && existingEncoder != null && !existingEncoder.isClosed) {
            existingEncoder
        } else {
            existingEncoder?.stopAndRelease()
            val asyncRef = AtomicReference<AsyncAacEncoder?>(null)
            val rawEncoder = AacEncoder { au ->
                val asyncEnc = asyncRef.get()
                if (running.get() && !paused && sessionHandle != 0L && handle == sessionHandle &&
                    (asyncEnc == null || asyncEnc.canDeliverCurrentAu())
                ) {
                    if (NativeBridge.pushAac(sessionHandle, au) == 0) pushed++ else dropped++
                }
            }
            var lastErrLogMs = Long.MIN_VALUE
            var suppressedErrs = 0
            AsyncAacEncoder(
                encoder = rawEncoder,
                clockMs = { clockMsProvider() },
                onEncodeTiming = { endMs, elapsedMs, queueWaitMs, queueDepth ->
                    lifecycleTelemetry.recordEncodeTiming(
                        nowMs = endMs,
                        encodeElapsedMs = elapsedMs,
                        engine = activeEngineMode.id,
                        queueDepth = queueDepth,
                        queueWaitMs = queueWaitMs,
                    )?.let { AppLog.w(TAG, it) }
                },
                onWorkerError = { err ->
                    val nowMs = clockMsProvider()
                    if (lastErrLogMs == Long.MIN_VALUE ||
                        nowMs - lastErrLogMs >= CastLifecycleTelemetry.DEFAULT_RATE_LIMIT_MS
                    ) {
                        AppLog.w(
                            TAG,
                            "AAC_ENCODE_ERROR suppressed=$suppressedErrs " +
                                "msg=${err.message ?: err.javaClass.simpleName}",
                        )
                        suppressedErrs = 0
                        lastErrLogMs = nowMs
                    } else {
                        suppressedErrs++
                    }
                },
            ).also {
                asyncRef.set(it)
                encoder = it
            }
        }

        pcmBlocks.set(0)
        pcmPeak = 0
        val req = AudioCaptureBackend.CaptureRequest(
            scopeMode = activeScopeMode,
            targetUid = uid,
            keepLocalOutput = activeKeepLocalOutput,
        )
        val result = backend.start(
            request = req,
            onPcmFrame = { buf, len -> onCapturedPcmFrame(enc, buf, len) },
            onFatalError = { reason ->
                lastFailMessage = reason
                event(reason)
                main.post {
                    stopCast(CastStopDiagnostics.TRIGGER_CAPTURE_FATAL_ERROR)
                    stopSelf()
                    targetChangeListener?.invoke()
                }
            },
        )
        return when (result) {
            is AudioCaptureBackend.StartResult.Started -> {
                captureBackend = backend
                activeMuteHandling = result.muteHandling
                true
            }
            is AudioCaptureBackend.StartResult.Failed -> {
                lastFailMessage = result.messageZh
                event(result.messageZh)
                runCatching { backend.stop() }
                if (!reuseEncoder) {
                    enc.stopAndRelease()
                    if (encoder === enc) encoder = null
                }
                false
            }
        }
    }

    internal fun onCapturedPcmFrame(enc: AsyncAacEncoder, buf: ByteArray, len: Int) {
        if (paused || !running.get()) return
        val arrivalMs = clockMsProvider()
        var framePeak = 0
        var i = 0
        while (i + 1 < len) {
            val s = (buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)
            val a = kotlin.math.abs(s.toShort().toInt())
            if (a > framePeak) framePeak = a
            i += 2
        }
        recordCapturedPcmPeak(framePeak)
        val blocks = pcmBlocks.incrementAndGet().toLong()
        if (blocks % 12 == 0L) {
            val snap = PcmProbe.analyzeInterleavedS16LeStereo(buf, len)
            if (BuildConfig.IS_ACCEPTANCE) {
                lastPcmProbe =
                    "RMS=${"%.0f".format(snap.rms)} peak=${snap.peak} " +
                        "A=${"%.2e".format(snap.energyA)} B=${"%.2e".format(snap.energyB)} " +
                        "⇒ ${snap.dominant} | ${snap.verdictZh}"
                AppLog.i(TAG, "PCM_PROBE $lastPcmProbe")
            }
            if (activeMuteHandling == AudioCaptureBackend.LocalMuteHandling.MANAGED_BY_GLOBAL_STREAM_MUTE) {
                val prevLocked = localMute.snapshot().probeLocked
                val muteSnap = localMute.onCaptureEnergy(snap.rms)
                if (muteSnap.status != localMuteStatus || muteSnap.probeLocked != prevLocked) {
                    publishMute(muteSnap)
                    event(muteSnap.messageZh)
                }
            }
        }
        if (blocks % 470 == 0L) {
            AppLog.i(
                TAG,
                "capture blocks=$blocks peak=$pcmPeak aacProduced=${enc.produced} " +
                    "encDropped=${enc.droppedFrames} encQueue=${enc.queueSize}",
            )
            pcmPeak = 0
        }
        val enqueueResult = enc.enqueue(buf, len, enqueuedAtMs = arrivalMs)
        val engineId = activeEngineMode.id
        lifecycleTelemetry.recordCaptureFrameArrival(
            frameArrivalMs = arrivalMs,
            engine = engineId,
        )?.let { AppLog.w(TAG, it) }
        if (enqueueResult.droppedOldest) {
            lifecycleTelemetry.recordEncodeQueueDrop(
                nowMs = arrivalMs,
                queueSize = enqueueResult.queueSize,
                capacity = enc.capacity,
                droppedTotal = enqueueResult.droppedTotal,
                engine = engineId,
            )?.let { AppLog.w(TAG, it) }
        }
    }

    internal fun registerProjectionCallback(createdProjection: MediaProjection): MediaProjection.Callback {
        val token = projectionLifecycleGuard.registerProjection()
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                handleProjectionCallbackStop(token)
            }
        }
        synchronized(captureLock) {
            projection = createdProjection
            projectionCallback = callback
        }
        createdProjection.registerCallback(callback, main)
        return callback
    }

    internal fun handleProjectionCallbackStop(token: Long) {
        when (val decision = projectionLifecycleGuard.onProjectionCallbackStop(token, running.get())) {
            is MediaProjectionLifecycleGuard.StopCallbackDecision.Ignore -> {
                AppLog.i(
                    TAG,
                    "MEDIA_PROJECTION_ON_STOP_IGNORED reason=${decision.reason} token=$token running=${running.get()}",
                )
            }
            MediaProjectionLifecycleGuard.StopCallbackDecision.HandleExternalRevocation -> {
                event(CastStopDiagnostics.externalRevocationEvent())
                lastFailMessage = AppLocaleManager.localizedContext(this@CastService)
                    .getString(R.string.cast_err_projection_revoked)
                stopCast(CastStopDiagnostics.TRIGGER_MEDIA_PROJECTION_REVOKED)
                stopSelf()
            }
        }
    }

    private fun abortEarlyStart() {
        projectionLifecycleGuard.reset()
        SharedSpeakerVolumeSyncState.reset()
        running.set(false)
        resetSessionCounters()
        lastStats = ""
        activeInitialIps = emptyList()
        clearActiveReceiverIps()
        synchronized(trackedSpeakerVolumesLock) { trackedSpeakerVolumes.clear() }
        lastNotificationSignature = ""
        unregisterLifecycleTelemetryReceiver()
        unregisterBluetoothHeadphoneCallback()
        releaseLocks()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIF_ID) }
        QuickSettingsTileCompat.requestListeningState(this)
        stopSelf()
        main.post { targetChangeListener?.invoke() }
    }

    internal fun stopCast(
        trigger: String = CastStopDiagnostics.SOURCE_UNSPECIFIED,
        policyMode: DisconnectPolicyMode = DisconnectPolicyMode.NONE,
    ) {
        if (!running.getAndSet(false)) return
        cancelPendingBluetoothAutoSwitch("cast_stopped")
        projectionLifecycleGuard.beginIntentionalStop()
        event(CastStopDiagnostics.stopCleanupEvent(trigger))
        var continuityTarget: ActiveMediaSessionSelector.SessionSnapshot? = null
        if (source == "app") {
            when (policyMode) {
                DisconnectPolicyMode.NONE -> Unit
                DisconnectPolicyMode.BLUETOOTH_AUTOSWITCH -> {
                    val preferredPkg = if (activeScopeMode == CaptureScopeMode.SINGLE_APP) targetPackage else ""
                    val notifListenerGranted = isNotificationListenerPermissionGranted()
                    continuityTarget = if (notifListenerGranted) {
                        findPlayingTargetSessionBeforeStop(preferredPkg)
                    } else {
                        null
                    }
                    val policySummary = "POST_DISCONNECT_POLICY trigger=$trigger mode=bluetooth_autoswitch " +
                        "action=force_resume_local preferredPkg=${preferredPkg.ifBlank { "-" }} " +
                        "notifListener=$notifListenerGranted playingBeforeStop=${continuityTarget != null} " +
                        "continuityGuard=${continuityTarget != null}"
                    AppLog.i(TAG, policySummary)
                    event(policySummary)
                }
                DisconnectPolicyMode.MANUAL,
                DisconnectPolicyMode.ABNORMAL,
                -> {
                    val policy = if (policyMode == DisconnectPolicyMode.MANUAL) {
                        currentManualDisconnectPlaybackAction()
                    } else {
                        currentAbnormalDisconnectPlaybackAction()
                    }
                    if (policy == PostDisconnectPlaybackAction.PAUSE_PLAYBACK) {
                        val preferredPkg = if (activeScopeMode == CaptureScopeMode.SINGLE_APP) targetPackage else ""
                        val sent = dispatchPauseToActiveAudioSource(preferredPkg)
                        val policySummary = "POST_DISCONNECT_POLICY trigger=$trigger mode=${policyMode.name.lowercase()} " +
                            "policy=${policy.id} preferredPkg=${preferredPkg.ifBlank { "-" }} mediaSessionPaused=$sent"
                        AppLog.i(TAG, policySummary)
                        event(policySummary)
                    } else if (policyMode == DisconnectPolicyMode.MANUAL) {
                        val preferredPkg = if (activeScopeMode == CaptureScopeMode.SINGLE_APP) targetPackage else ""
                        val notifListenerGranted = isNotificationListenerPermissionGranted()
                        continuityTarget = if (notifListenerGranted) {
                            findPlayingTargetSessionBeforeStop(preferredPkg)
                        } else {
                            null
                        }
                        val policySummary = "POST_DISCONNECT_POLICY trigger=$trigger mode=manual " +
                            "policy=${policy.id} action=resume_local preferredPkg=${preferredPkg.ifBlank { "-" }} " +
                            "notifListener=$notifListenerGranted playingBeforeStop=${continuityTarget != null} " +
                            "continuityGuard=${continuityTarget != null}"
                        AppLog.i(TAG, policySummary)
                        event(policySummary)
                    } else {
                        val policySummary = "POST_DISCONNECT_POLICY trigger=$trigger mode=abnormal " +
                            "policy=${policy.id} action=resume_local continuityGuard=false"
                        AppLog.i(TAG, policySummary)
                        event(policySummary)
                    }
                }
            }
        }
        autoSourceMonitorActive = false
        switchingToPackage = null
        hotSwitchFeedback.set("")
        main.post { stopAutoSourceMonitor() }
        val wasLoopbackMute = activeMuteHandling == AudioCaptureBackend.LocalMuteHandling.ISOLATED_APP_LOOPBACK ||
            activeMuteHandling == AudioCaptureBackend.LocalMuteHandling.SYSTEM_ROUTE_LOOPBACK
        if (wasLoopbackMute) {
            localMute.skip("stopped")
            localMuteStatus = LocalOutputMute.Status.IDLE
            localMuteStatusResId = R.string.cast_mute_status_stopped
            localMuteStatusZh = "本机出声（已停止投送）"
        } else {
            localMuteStatusResId = 0
            publishMute(localMute.restore())
        }
        activeMuteHandling = AudioCaptureBackend.LocalMuteHandling.MANAGED_BY_GLOBAL_STREAM_MUTE
        synchronized(captureLock) {
            stopCaptureOnlyLocked()
            encoder?.stopAndRelease()
            encoder = null
            val proj = projection
            val cb = projectionCallback
            projection = null
            projectionCallback = null
            if (proj != null && cb != null) {
                runCatching { proj.unregisterCallback(cb) }
            }
            runCatching { proj?.stop() }
        }
        if (continuityTarget != null) {
            localContinuityGuard.arm(
                context = applicationContext,
                targetPackage = continuityTarget.packageName,
                targetTokenKey = continuityTarget.tokenKey,
                trigger = trigger,
            )
        } else {
            localContinuityGuard.cancel("stop_without_continuity_guard")
        }
        val h = handle
        handle = 0L
        resetSessionCounters()
        SharedSpeakerVolumeSyncState.reset()
        lastStats = ""
        activeInitialIps = emptyList()
        clearActiveReceiverIps()
        synchronized(trackedSpeakerVolumesLock) { trackedSpeakerVolumes.clear() }
        lastNotificationSignature = ""
        if (h != 0L) {
            Thread {
                val finalStats = NativeBridge.stats(h)
                AppLog.i(TAG, "FINAL $finalStats")
                NativeBridge.stop(h)
            }.start()
        }
        activeGrantSession?.let { sessionPolicy.hasReusableGrant(it) }
        activeGrantSession = null
        captureUid = -1
        unregisterLifecycleTelemetryReceiver()
        unregisterBluetoothHeadphoneCallback()
        releaseLocks()
        // 停止投送时立即撤销前台常驻通知与状态栏实时胶囊
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIF_ID) }
        requestTileRefresh()
        main.post { targetChangeListener?.invoke() }
    }

    override fun onDestroy() {
        val wasRunning = running.get()
        if (wasRunning) {
            event(CastStopDiagnostics.onDestroyActiveEvent())
        } else {
            AppLog.i(TAG, "STOP_TRIGGER trigger=${CastStopDiagnostics.TRIGGER_ON_DESTROY} running=false")
        }
        stopCast(CastStopDiagnostics.TRIGGER_ON_DESTROY)
        unregisterLifecycleTelemetryReceiver()
        unregisterBluetoothHeadphoneCallback()
        stopAutoSourceMonitor()
        switchExecutor.shutdownNow()
        super.onDestroy()
    }

    internal fun acquireLocks() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "miplay")
            .apply { setReferenceCounted(false); acquire() }
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "miplay:cast")
            .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        val pm = getSystemService(PowerManager::class.java)
        val exempt = pm.isIgnoringBatteryOptimizations(packageName)
        AppLog.i(
            TAG,
            "locks acquired; wakeHeld=${wakeLock?.isHeld} wifiHeld=${wifiLock?.isHeld} battery-exempt=$exempt" +
                if (exempt) "" else "（部分品牌后台仍可能冻结，省电豁免≠保活保证）",
        )
    }

    internal fun releaseLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wifiLock = null
        wakeLock = null
        AppLog.i(TAG, "locks released")
    }

    private fun registerLifecycleTelemetryReceiver() {
        if (lifecycleReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(this, lifecycleReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        }.getOrDefault(false)
        if (registered) {
            lifecycleReceiverRegistered = true
        }
    }

    private fun unregisterLifecycleTelemetryReceiver() {
        if (!lifecycleReceiverRegistered) return
        lifecycleReceiverRegistered = false
        runCatching { unregisterReceiver(lifecycleReceiver) }
    }

    internal fun ensureNotificationChannels(
        locCtx: Context = AppLocaleManager.localizedContext(this),
        sdkInt: Int = currentLiveUpdateSdkInt(),
    ) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                locCtx.getString(R.string.cast_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        if (LiveUpdateNotificationCompat.isSupported(sdkInt)) {
            nm.createNotificationChannel(
                LiveUpdateNotificationCompat.createSilentLiveChannel(
                    channelId = LIVE_CHANNEL,
                    name = locCtx.getString(R.string.cast_live_channel_name),
                    description = locCtx.getString(R.string.cast_live_channel_desc),
                ),
            )
        }
        val alertChannel = NotificationChannel(
            ALERT_CHANNEL,
            locCtx.getString(R.string.cast_alert_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = locCtx.getString(R.string.cast_alert_channel_desc)
        }
        nm.createNotificationChannel(alertChannel)
    }

    private fun postDisconnectAlertNotification(copy: CastNotificationFormatter.DisconnectAlertCopy) {
        val locCtx = runCatching { AppLocaleManager.localizedContext(this) }.getOrDefault(this)
        ensureNotificationChannels(locCtx)
        val openQuickPanel = PendingIntent.getActivity(
            this,
            10,
            QuickCastPanelActivity.createLaunchIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = Notification.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_miplay)
            .setContentTitle(copy.title)
            .setContentText(copy.body)
            .setStyle(Notification.BigTextStyle().bigText(copy.body))
            .setContentIntent(openQuickPanel)
            .setAutoCancel(true)
            .setOngoing(false)
            .setCategory(Notification.CATEGORY_ERROR)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(ALERT_NOTIF_ID, notif)
        }
    }

    private fun startForegroundCompat() {
        val locCtx = com.cozyting.app.ui.AppLocaleManager.localizedContext(this)
        val sdkInt = currentLiveUpdateSdkInt()
        val nm = getSystemService(NotificationManager::class.java)
        ensureNotificationChannels(locCtx, sdkInt)
        runCatching { nm.cancel(ALERT_NOTIF_ID) }
        val type = if (projectionType) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        }
        val copy = formatNotificationCopy()
        val liveUpdatesActive = LiveUpdateNotificationCompat.shouldUseLiveUpdates(
            userEnabled = isLiveUpdateCapsuleEnabled(),
            sdkInt = sdkInt,
        )
        val hasMediaControls = hasControllableMediaSession()
        val mediaPlaying = if (hasMediaControls) isNotificationMediaPlaying() else false
        val muted = isNotificationEffectivelyMuted()
        val shortCriticalText = if (liveUpdatesActive) formatCapsuleShortText(locCtx, muted) else null
        lastNotificationSignature = computeNotificationSignature(
            copy = copy,
            liveUpdatesActive = liveUpdatesActive,
            shortCriticalText = shortCriticalText,
            hasControllableMedia = hasMediaControls,
            mediaPlaying = mediaPlaying,
            muted = muted,
        )
        startForeground(NOTIF_ID, buildNotification(copy), type)
        requestTileRefresh()
    }
}
