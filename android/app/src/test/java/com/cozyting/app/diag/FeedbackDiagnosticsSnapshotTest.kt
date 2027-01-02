package com.cozyting.app.diag

import android.Manifest
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import com.cozyting.app.CastService
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.FavoriteAudioSource
import com.cozyting.app.capture.PrefsTargetAppStore
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.capture.SilenceRecoveryAction
import com.cozyting.app.capture.SilenceRecoverySnapshot
import com.cozyting.app.capture.TargetAppSelection
import com.cozyting.app.capture.shell.PairingNotificationGuide
import com.cozyting.app.compat.NotificationPermissionCompat
import com.cozyting.app.ui.AppLanguage
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.FeedbackDialogController
import com.cozyting.app.ui.PostDisconnectPlaybackAction
import com.cozyting.app.ui.PrefsCastSettingsStore
import com.cozyting.app.ui.ThemeMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FeedbackDiagnosticsSnapshotTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        resetCastServiceStatics()
        PairingNotificationGuide.keyStore(app).clearPairing()
        PrefsTargetAppStore(app).clearSelection()
    }

    @After
    fun tearDown() {
        resetCastServiceStatics()
        PairingNotificationGuide.keyStore(app).clearPairing()
        PrefsTargetAppStore(app).clearSelection()
    }

    private fun resetCastServiceStatics() {
        CastService.running.set(false)
        CastService.paused = false
        CastService.source = "silent"
        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = ""
        CastService.targetLabel = ""
        CastService.lastStats = ""
        CastService.lastFailMessage = ""
        CastService.silenceRecoveryState = SilenceRecoverySnapshot()
        CastService.clearActiveReceiverIps()
    }

    private fun sampleEnv(): DeviceEnvInfo = DeviceEnvInfo(
        brand = "ExampleBrand",
        manufacturer = "ExampleMfg",
        modelCode = "EX-100",
        marketName = "Example Phone",
        displayDeviceName = "Example Phone",
        androidRelease = "14",
        androidSdk = 34,
        oemRomLabel = "ExampleOS 1.0",
        buildDisplay = "EX.2026.01",
        appVersion = "0.9.15",
        appVersionCode = 41,
    )

    @Test
    fun captureAndFormat_includesAllSettingsPermissionsAndLiveCastState() {
        val settings = PrefsCastSettingsStore(app)
        settings.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settings.shellAuthMethod = ShellAuthMethod.SHIZUKU
        settings.captureScopeMode = CaptureScopeMode.SINGLE_APP
        settings.sourceMode = "app"
        settings.delayMs = 450
        settings.keepLocalOutput = false
        settings.volumeGuardEnabled = true
        settings.volumeGuardSafeLimit = 70
        settings.showAllDiscovered = true
        settings.themeMode = ThemeMode.DARK
        settings.autoDetectAudioSource = false
        settings.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.RESUME_LOCAL
        settings.abnormalDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
        settings.autoSwitchOnBluetoothHeadphones = true
        settings.liveUpdateCapsuleEnabled = false
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.EN)

        PrefsTargetAppStore(app).saveSelection(
            TargetAppSelection(
                packageName = "com.example.music",
                label = "Example Music",
                signingCertSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            ),
        )
        PairingNotificationGuide.keyStore(app).apply {
            getOrCreateIdentity()
            markPaired()
        }

        // Permissions & battery exemption
        shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            NotificationPermissionCompat.POST_NOTIFICATIONS,
        )
        val pm = app.getSystemService(PowerManager::class.java)
        shadowOf(pm).setIgnoringBatteryOptimizations(app.packageName, true)

        // Network: Wi-Fi + VPN active
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val activeNetwork = cm.activeNetwork
        assertNotNull(activeNetwork)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(cm).setNetworkCapabilities(activeNetwork, caps)

        // Active cast state
        CastService.running.set(true)
        CastService.paused = false
        CastService.activeEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.music"
        CastService.setActiveReceiverIps(listOf("192.0.2.10", "192.0.2.11"))
        CastService.lastFailMessage = "transient timeout at 192.0.2.10"
        CastService.silenceRecoveryState = SilenceRecoverySnapshot(
            active = true,
            phase = "mid_stream_drop",
            engineMode = CaptureEngineMode.STANDARD,
            action = SilenceRecoveryAction.AUTO_REBUILDING,
            autoRebuildAttempts = 1,
            maxAutoRebuildAttempts = 2,
            rebuildInProgress = true,
            localMuteEnabled = true,
        )

        val header = FeedbackDialogController.buildDiagHeader(app, sampleEnv())

        assertTrue(header.contains("=== CozyTing Feedback Attachment ==="))
        assertTrue(header.contains("=== App Settings & Runtime Snapshot ==="))
        assertTrue(header.contains("capture_engine: seamless"))
        assertTrue(header.contains("seamless_auth_method: shizuku"))
        assertTrue(header.contains("shizuku_installed: false"))
        assertTrue(header.contains("shizuku_binder_alive: false"))
        assertTrue(header.contains("wireless_adb_paired_cached: true"))
        assertTrue(header.contains("playback_delay_ms: 450"))
        assertTrue(header.contains("local_mute_mode: isolated_single_app"))
        assertTrue(header.contains("volume_guard_enabled: true"))
        assertTrue(header.contains("volume_guard_safe_limit: 70"))
        assertTrue(header.contains("source_mode: single_app"))
        assertTrue(header.contains("selected_target_package: com.example.music"))
        assertTrue(header.contains("auto_detect_audio_source: false"))
        assertTrue(header.contains("manual_disconnect_playback_action: resume_local"))
        assertTrue(header.contains("abnormal_disconnect_playback_action: pause_playback"))
        assertTrue(header.contains("auto_switch_on_bluetooth_headphones: true"))
        assertTrue(header.contains("live_update_capsule_enabled: false"))
        assertTrue(header.contains("show_all_discovered: true"))
        assertTrue(header.contains("app_language: en"))
        assertTrue(header.contains("theme_mode: dark"))
        assertTrue(header.contains("perm_record_audio: true"))
        assertTrue(header.contains("perm_post_notifications: true"))
        assertTrue(header.contains("battery_optimization_exempt: true"))
        assertTrue(header.contains("network_wifi_connected: true"))
        assertTrue(header.contains("vpn_active: true"))
        assertTrue(header.contains("cast_running: true"))
        assertTrue(header.contains("active_speaker_count: 2"))
        assertTrue(header.contains("cast_paused: false"))
        assertTrue(header.contains("active_cast_engine: seamless"))
        assertTrue(header.contains("active_cast_scope: single_app"))
        assertTrue(header.contains("last_fail_present: true"))
        assertTrue(header.contains("silence_recovery_active: true"))
        assertTrue(header.contains("silence_recovery_action: auto_rebuilding"))
        assertTrue(header.contains("silence_recovery_phase: mid_stream_drop"))
        assertTrue(header.contains("silence_recovery_attempts: 1/2"))
    }

    @Test
    fun privacyInvariant_neverLeaksIpsMacSsidSigningCertsKeysOrFavoriteAppList() {
        val settings = PrefsCastSettingsStore(app)
        settings.captureEngineMode = CaptureEngineMode.STANDARD
        settings.shellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG
        settings.captureScopeMode = CaptureScopeMode.SINGLE_APP
        settings.delayMs = 0
        settings.keepLocalOutput = true

        val targetStore = PrefsTargetAppStore(app)
        val secretCert = "deadbeefcafebabe0123456789abcdef0123456789abcdef0123456789abcdef"
        targetStore.saveSelection(
            TargetAppSelection(
                packageName = "com.example.selected",
                label = "SecretUserLabel 192.0.2.55",
                signingCertSha256 = secretCert,
            ),
        )
        targetStore.saveFavoriteSources(
            listOf(
                FavoriteAudioSource("com.example.hidden_app_one", true),
                FavoriteAudioSource("com.example.hidden_app_two", false),
            ),
        )
        PairingNotificationGuide.keyStore(app).apply {
            getOrCreateIdentity()
            markPaired()
        }

        CastService.running.set(true)
        CastService.setActiveReceiverIps(listOf("192.0.2.42", "198.51.100.7"))
        CastService.lastFailMessage = "socket error 203.0.113.99 aa:bb:cc:dd:ee:ff MyHomeWifi"

        val formatted = FeedbackDiagnosticsSnapshot.buildFeedbackHeader(
            sampleEnv(),
            FeedbackDiagnosticsSnapshot.capture(app, sdkInt = 34),
        )

        // Check expected safe representations
        assertTrue(formatted.contains("capture_engine: compatibility"))
        assertTrue(formatted.contains("seamless_auth_method: wireless_adb"))
        assertTrue(formatted.contains("playback_delay_ms: 0 (auto)"))
        assertTrue(formatted.contains("local_mute_mode: keep_local"))
        assertTrue(formatted.contains("active_speaker_count: 2"))
        assertTrue(formatted.contains("last_fail_present: true"))

        // Strict privacy assertions: zero IPs, MACs, SSIDs, signing certs, raw fail text, or favorite app list
        val ipv4Regex = Regex("""\b\d{1,3}(\.\d{1,3}){3}\b""")
        val macRegex = Regex("""\b([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}\b""")
        assertFalse("Must never contain IPv4 addresses: $formatted", ipv4Regex.containsMatchIn(formatted))
        assertFalse("Must never contain MAC/BSSID addresses: $formatted", macRegex.containsMatchIn(formatted))
        assertFalse("Must never leak signing cert SHA-256", formatted.contains(secretCert))
        assertFalse("Must never leak raw fail message", formatted.contains("MyHomeWifi"))
        assertFalse("Must never leak custom app label", formatted.contains("SecretUserLabel"))
        assertFalse("Must never dump favorite/installed app list", formatted.contains("com.example.hidden_app_one"))
        assertFalse("Must never dump favorite/installed app list", formatted.contains("com.example.hidden_app_two"))
        assertFalse("Must never mention SSID/BSSID fields", formatted.lowercase().contains("ssid"))
        assertFalse("Must never leak private keys", formatted.contains("PRIVATE KEY"))
    }

    @Test
    fun globalMediaMode_omitsSelectedPackageAndSanitizerRejectsMalformedPackages() {
        val settings = PrefsCastSettingsStore(app)
        settings.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settings.captureScopeMode = CaptureScopeMode.GLOBAL_MEDIA
        settings.sourceMode = "app"
        PrefsTargetAppStore(app).saveSelection(
            TargetAppSelection("com.example.music", "Music", ""),
        )

        val section = FeedbackDiagnosticsSnapshot.capture(app, sdkInt = 34).formatSnapshotSection()
        assertTrue(section.contains("source_mode: global_media"))
        assertFalse("Global media mode should not emit selected_target_package", section.contains("selected_target_package:"))

        // Sanitizer validation
        assertEquals("com.example.music", FeedbackDiagnosticsSnapshot.sanitizeTargetPackage("com.example.music"))
        assertEquals("none", FeedbackDiagnosticsSnapshot.sanitizeTargetPackage(""))
        assertEquals("none", FeedbackDiagnosticsSnapshot.sanitizeTargetPackage("192.0.2.1"))
        assertEquals("none", FeedbackDiagnosticsSnapshot.sanitizeTargetPackage("com.a, com.b"))
        assertEquals("none", FeedbackDiagnosticsSnapshot.sanitizeTargetPackage("com.example.app\ninjected: true"))
    }

    @Test
    fun lifecycleTelemetry_rateLimitsSpikesAndLifecycleEventsWithZeroSteadySpam() {
        val telemetry = CastLifecycleTelemetry(
            rateLimitMs = 5_000L,
            frameGapThresholdMs = 60L,
            encodeStallThresholdMs = 60L,
        )

        // Steady playback (~21ms frame interval, 4ms encode) -> zero logs
        var now = 10_000L
        assertTrue(telemetry.recordCaptureTiming(now, encodeElapsedMs = 4L, engine = "wireless_debug").isEmpty())
        repeat(199) {
            now += 21L
            val emitted = telemetry.recordCaptureTiming(
                frameArrivalMs = now,
                encodeElapsedMs = 4L,
                engine = "wireless_debug",
            )
            assertTrue("Steady playback must not emit stall logs", emitted.isEmpty())
        }

        // First frame gap spike (> 60ms) emits immediately
        now += 120L
        val firstGap = telemetry.recordCaptureTiming(now, encodeElapsedMs = 5L, engine = "wireless_debug")
        assertEquals(1, firstGap.size)
        assertTrue(firstGap[0].contains("CAPTURE_STALL kind=frame_gap"))
        assertTrue(firstGap[0].contains("gapMs=120"))
        assertTrue(firstGap[0].contains("maxGapMs=120"))
        assertTrue(firstGap[0].contains("suppressed=0"))

        // Repeated spikes inside 5s window are suppressed (while tracking worst spike = 210ms)
        now += 95L
        assertTrue(telemetry.recordCaptureTiming(now, encodeElapsedMs = 5L, engine = "wireless_debug").isEmpty())
        now += 210L
        assertTrue(telemetry.recordCaptureTiming(now, encodeElapsedMs = 5L, engine = "wireless_debug").isEmpty())

        // Encode stall uses an independent bucket so it still fires immediately
        now += 21L
        val encodeSpike = telemetry.recordCaptureTiming(now, encodeElapsedMs = 88L, engine = "wireless_debug")
        assertEquals(1, encodeSpike.size)
        assertTrue(encodeSpike[0].contains("CAPTURE_STALL kind=encode_block"))
        assertTrue(encodeSpike[0].contains("elapsedMs=88"))
        assertTrue(encodeSpike[0].contains("suppressed=0"))

        // After 5s window elapses, next frame gap reports suppressed count and max gap observed during window
        now += 5_100L
        // First re-anchor a normal frame or trigger directly: gap is 5100ms, let's reset timing + 21ms + 85ms
        telemetry.resetCaptureTiming()
        assertTrue(telemetry.recordCaptureTiming(now, encodeElapsedMs = 3L, engine = "wireless_debug").isEmpty())
        now += 85L
        val afterCooldown = telemetry.recordCaptureTiming(now, encodeElapsedMs = 3L, engine = "wireless_debug")
        assertEquals(1, afterCooldown.size)
        assertTrue(afterCooldown[0].contains("gapMs=85"))
        assertTrue(afterCooldown[0].contains("maxGapMs=210"))
        assertTrue(afterCooldown[0].contains("suppressed=2"))

        // Pause/resume gap after resetCaptureTiming must NOT fire a false stall
        telemetry.resetCaptureTiming()
        now += 30_000L
        assertTrue(telemetry.recordCaptureTiming(now, encodeElapsedMs = 5L, engine = "wireless_debug").isEmpty())

        // Screen off / screen on / power save / audio mode rate limiting
        val screenOff1 = telemetry.recordScreenEvent(
            screenOn = false,
            interactive = false,
            powerSave = false,
            engine = "standard",
            paused = false,
            nowMs = 100_000L,
        )
        assertNotNull(screenOff1)
        assertTrue(screenOff1!!.contains("CAST_LIFECYCLE event=screen_off"))
        // Duplicate screen_off within 5s is suppressed
        assertNull(
            telemetry.recordScreenEvent(
                screenOn = false,
                interactive = false,
                powerSave = false,
                engine = "standard",
                paused = false,
                nowMs = 101_000L,
            ),
        )
        // screen_on uses its own bucket and emits immediately
        val screenOn1 = telemetry.recordScreenEvent(
            screenOn = true,
            interactive = true,
            powerSave = false,
            engine = "standard",
            paused = false,
            nowMs = 101_500L,
        )
        assertNotNull(screenOn1)
        assertTrue(screenOn1!!.contains("CAST_LIFECYCLE event=screen_on"))

        // Audio mode: first sample sets baseline without logging; change emits; rapid flip within 5s is rate-limited
        assertNull(telemetry.recordAudioModeIfChanged(0, "standard", nowMs = 200_000L))
        val modeChanged = telemetry.recordAudioModeIfChanged(3, "standard", nowMs = 201_000L)
        assertNotNull(modeChanged)
        assertTrue(modeChanged!!.contains("event=audio_mode_changed from=0 to=3"))
        assertNull(telemetry.recordAudioModeIfChanged(0, "standard", nowMs = 202_000L))
        val modeChangedAfterWindow = telemetry.recordAudioModeIfChanged(2, "standard", nowMs = 206_500L)
        assertNotNull(modeChangedAfterWindow)
        assertTrue(modeChangedAfterWindow!!.contains("suppressed=1"))
    }
}
