package com.cozyting.app

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Looper
import android.service.quicksettings.Tile
import android.view.KeyEvent
import com.cozyting.app.capture.AudioCaptureBackend
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.SilenceRecoverySnapshot
import com.cozyting.app.cast.AutoConnectSessionGuard
import com.cozyting.app.cast.CastNotificationFormatter
import com.cozyting.app.cast.CastReceiverAggregate
import com.cozyting.app.cast.MediaControlDispatchPolicy
import com.cozyting.app.cast.NowPlayingTracker
import com.cozyting.app.compat.BluetoothAudioDeviceCompat
import com.cozyting.app.ui.AppLanguage
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.PostDisconnectPlaybackAction
import com.cozyting.app.ui.PrefsCastSettingsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CastDisconnectPolicyAndTileTest {

    private class CountingCaptureBackend : AudioCaptureBackend {
        val stopCount = AtomicInteger(0)

        override fun start(
            request: AudioCaptureBackend.CaptureRequest,
            onPcmFrame: (pcm: ByteArray, length: Int) -> Unit,
            onFatalError: (reasonZh: String) -> Unit,
        ): AudioCaptureBackend.StartResult = AudioCaptureBackend.StartResult.Started(
            AudioCaptureBackend.LocalMuteHandling.ISOLATED_APP_LOOPBACK,
            "started",
        )

        override fun hotSwitchUid(newUid: Int, keepLocalOutput: Boolean): AudioCaptureBackend.StartResult =
            AudioCaptureBackend.StartResult.Failed("unused")

        override fun rebuildCapture(uid: Int, keepLocalOutput: Boolean): AudioCaptureBackend.StartResult =
            AudioCaptureBackend.StartResult.Failed("unused")

        override fun stop() {
            stopCount.incrementAndGet()
        }
    }

    @Before
    fun setUp() {
        resetState()
        clearSettingsPrefs()
    }

    @After
    fun tearDown() {
        resetState()
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
        clearSettingsPrefs()
    }

    private fun clearSettingsPrefs() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(PrefsCastSettingsStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        AutoConnectSessionGuard.resetForTest()
    }

    private fun resetState() {
        CastService.resetLocalContinuityGuardForTest()
        CastService.running.set(false)
        CastService.handle = 0L
        CastService.paused = false
        CastService.source = "silent"
        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = ""
        CastService.targetLabel = ""
        CastService.lastStats = ""
        CastService.lastEvent = "空闲"
        CastService.lastFailMessage = ""
        CastService.silenceHintMessage = ""
        CastService.silenceRecoveryState = SilenceRecoverySnapshot()
        CastService.targetChangeListener = null
        CastService.clearActiveReceiverIps()
        CastService.clearRecentEventsForTest()
    }

    private fun allErrorStatsJson(vararg ips: String): String {
        val receivers = ips.joinToString(",") { ip ->
            """{"ip":"$ip","phase":"failed","ui_state":"error","external_takeover":false,"error":"ConnectionAborted"}"""
        }
        return """{"paused":false,"pause_reason":null,"external_takeover_paused":false,"receivers":[$receivers]}"""
    }

    private fun externalTakeoverStatsJson(): String =
        """
        {
          "paused": true,
          "pause_reason": "external_takeover",
          "external_takeover_paused": true,
          "external_takeover_epoch": 1,
          "receivers": [
            {"ip":"192.0.2.10","phase":"taken_over","ui_state":"error","external_takeover":true,"error":null}
          ]
        }
        """.trimIndent()

    @Test
    fun splitDisconnectPolicies_freshDefaultsLegacyFallbackAndBluetoothAutoSwitchDefaultOff() {
        val app = RuntimeEnvironment.getApplication()
        val rawPrefs = app.getSharedPreferences(PrefsCastSettingsStore.PREFS, Context.MODE_PRIVATE)
        val store = PrefsCastSettingsStore(app)

        // 1) Fresh install defaults: manual = RESUME_LOCAL, abnormal = PAUSE_PLAYBACK, BT auto-switch = false
        assertEquals(PostDisconnectPlaybackAction.RESUME_LOCAL, store.manualDisconnectPlaybackAction)
        assertEquals(PostDisconnectPlaybackAction.PAUSE_PLAYBACK, store.abnormalDisconnectPlaybackAction)
        assertFalse(store.autoSwitchOnBluetoothHeadphones)
        assertEquals(PostDisconnectPlaybackAction.PAUSE_PLAYBACK, PostDisconnectPlaybackAction.fromId(null))
        assertEquals(
            PostDisconnectPlaybackAction.RESUME_LOCAL,
            PostDisconnectPlaybackAction.fromId("unknown", default = PostDisconnectPlaybackAction.RESUME_LOCAL),
        )

        // 2) Legacy single key ("resume_local") fallback when new split keys are absent
        rawPrefs.edit()
            .putString(PrefsCastSettingsStore.KEY_POST_DISCONNECT_PLAYBACK_ACTION, "resume_local")
            .commit()
        assertEquals(PostDisconnectPlaybackAction.RESUME_LOCAL, store.manualDisconnectPlaybackAction)
        assertEquals(PostDisconnectPlaybackAction.RESUME_LOCAL, store.abnormalDisconnectPlaybackAction)

        // Overriding only manual preserves legacy fallback for abnormal
        store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
        assertEquals(PostDisconnectPlaybackAction.PAUSE_PLAYBACK, PrefsCastSettingsStore(app).manualDisconnectPlaybackAction)
        assertEquals(PostDisconnectPlaybackAction.RESUME_LOCAL, PrefsCastSettingsStore(app).abnormalDisconnectPlaybackAction)

        // Overriding abnormal persists independently
        store.abnormalDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
        assertEquals(PostDisconnectPlaybackAction.PAUSE_PLAYBACK, PrefsCastSettingsStore(app).abnormalDisconnectPlaybackAction)

        // 3) Legacy single key ("pause_playback") fallback on clean prefs
        rawPrefs.edit().clear().commit()
        rawPrefs.edit()
            .putString(PrefsCastSettingsStore.KEY_POST_DISCONNECT_PLAYBACK_ACTION, "pause_playback")
            .commit()
        assertEquals(PostDisconnectPlaybackAction.PAUSE_PLAYBACK, store.manualDisconnectPlaybackAction)
        assertEquals(PostDisconnectPlaybackAction.PAUSE_PLAYBACK, store.abnormalDisconnectPlaybackAction)

        // 4) Corrupted legacy key falls back safely to new split defaults
        rawPrefs.edit().clear().commit()
        rawPrefs.edit()
            .putString(PrefsCastSettingsStore.KEY_POST_DISCONNECT_PLAYBACK_ACTION, "corrupted_value")
            .commit()
        assertEquals(PostDisconnectPlaybackAction.RESUME_LOCAL, store.manualDisconnectPlaybackAction)
        assertEquals(PostDisconnectPlaybackAction.PAUSE_PLAYBACK, store.abnormalDisconnectPlaybackAction)

        // 5) Bluetooth headphone auto-switch persists round-trip
        store.autoSwitchOnBluetoothHeadphones = true
        assertTrue(PrefsCastSettingsStore(app).autoSwitchOnBluetoothHeadphones)
        store.autoSwitchOnBluetoothHeadphones = false
        assertFalse(PrefsCastSettingsStore(app).autoSwitchOnBluetoothHeadphones)
    }

    @Test
    fun aggregateEvaluation_excludesExternalTakeoverAndPartialError_triggersOnlyOnAllCircuitBrokenError() {
        // 1) Pure external takeover -> NOT all-error auto-stop
        val takeover = CastReceiverAggregate.evaluate(
            running = true,
            paused = true,
            statsJson = externalTakeoverStatsJson(),
        )
        assertFalse(takeover.shouldAutoStopOnAllError)
        assertEquals(CastReceiverAggregate.Status.PAUSED, takeover.status)

        // Even if top-level paused flag wasn't flipped yet, single taken_over receiver must NOT trigger error auto-stop
        val takeoverUnpaused = CastReceiverAggregate.evaluate(
            running = true,
            paused = false,
            statsJson = """{"paused":false,"receivers":[{"ip":"192.0.2.10","phase":"taken_over","ui_state":"error","external_takeover":true}]}""",
        )
        assertFalse(takeoverUnpaused.shouldAutoStopOnAllError)

        // 2) Partial error: 1 error + 1 streaming -> PARTIAL_ERROR, must NOT auto-stop
        val partialStreaming = CastReceiverAggregate.evaluate(
            running = true,
            paused = false,
            statsJson = """
                {"paused":false,"receivers":[
                    {"ip":"192.0.2.10","phase":"failed","ui_state":"error","external_takeover":false,"error":"timeout"},
                    {"ip":"192.0.2.11","phase":"streaming","ui_state":"streaming","state":2,"external_takeover":false}
                ]}
            """.trimIndent(),
        )
        assertFalse(partialStreaming.shouldAutoStopOnAllError)
        assertEquals(CastReceiverAggregate.Status.PARTIAL_ERROR, partialStreaming.status)
        assertEquals(1, partialStreaming.errorCount)
        assertEquals(2, partialStreaming.totalCount)

        // 3) Partial error: 1 error + 1 reconnecting -> PARTIAL_ERROR, must NOT auto-stop
        val partialReconnecting = CastReceiverAggregate.evaluate(
            running = true,
            paused = false,
            statsJson = """
                {"paused":false,"receivers":[
                    {"ip":"192.0.2.10","phase":"failed","ui_state":"error","external_takeover":false},
                    {"ip":"192.0.2.11","phase":"reconnecting","ui_state":"reconnecting","external_takeover":false}
                ]}
            """.trimIndent(),
        )
        assertFalse(partialReconnecting.shouldAutoStopOnAllError)
        assertEquals(CastReceiverAggregate.Status.PARTIAL_ERROR, partialReconnecting.status)

        // 4) All active receivers in circuit-breaker error -> ALL_ERROR & shouldAutoStopOnAllError == true
        val allErr = CastReceiverAggregate.evaluate(
            running = true,
            paused = false,
            statsJson = allErrorStatsJson("192.0.2.10", "192.0.2.11"),
        )
        assertTrue(allErr.shouldAutoStopOnAllError)
        assertEquals(CastReceiverAggregate.Status.ALL_ERROR, allErr.status)
        assertEquals(2, allErr.errorCount)
    }

    @Test
    fun allReceiversErrorAutoStop_pausePolicy_stopsCaptureReleasesMutePausesOnceSuppressesSilenceAndFiresHighImportanceAlert() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        // Fresh default for abnormal is PAUSE_PLAYBACK even when manual is RESUME_LOCAL
        assertEquals(PostDisconnectPlaybackAction.RESUME_LOCAL, store.manualDisconnectPlaybackAction)
        assertEquals(PostDisconnectPlaybackAction.PAUSE_PLAYBACK, store.abnormalDisconnectPlaybackAction)
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val fakeBackend = CountingCaptureBackend()

        CastService.running.set(true)
        CastService.source = "app"
        CastService.paused = false
        CastService.activeEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.radio"
        CastService.targetLabel = "ExampleRadio"
        CastService.setActiveReceiverIps(listOf("192.0.2.10", "192.0.2.11"))
        service.resetSessionCounters()
        service.setCaptureBackendForTest(fakeBackend, uid = 10042, keepLocalOutput = false)

        val pausedPackages = mutableListOf<String>()
        var tileRefreshes = 0
        service.pauseActiveAudioSourceOverrideForTest = { pkg ->
            pausedPackages += pkg
            true
        }
        service.requestTileRefreshOverrideForTest = { tileRefreshes++ }

        val errStats = allErrorStatsJson("192.0.2.10", "192.0.2.11")
        CastService.lastStats = errStats

        // Silence recovery tick during all-error state must be suppressed (never show false SILENCE_RECOVERY)
        repeat(CastService.SILENCE_THRESHOLD_TICKS + 2) {
            val tickRes = service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)
            assertNull(tickRes.showHint)
            assertNull(tickRes.sustainedSilencePhase)
        }
        assertFalse(CastService.silenceRecoveryState.active)
        assertEquals("", CastService.silenceHintMessage)

        // First poll observing all receivers in error -> triggers one-shot auto-stop
        assertTrue(service.evaluateAllReceiversErrorFromStats(errStats))
        // Repeated poll before main handler runs -> blocked by one-shot latch
        assertFalse(service.evaluateAllReceiversErrorFromStats(errStats))

        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("CastService must stop automatically on all-receivers error", CastService.running.get())
        assertEquals("Loopback capture backend must be stopped immediately to release mute", 1, fakeBackend.stopCount.get())
        assertEquals("Active playback must be paused once under default PAUSE_PLAYBACK policy", listOf("com.example.radio"), pausedPackages)
        assertFalse("SILENCE_RECOVERY must remain suppressed after error auto-stop", CastService.silenceRecoveryState.active)
        assertTrue("Tile refresh must be triggered on auto-stop", tileRefreshes >= 1)

        val nm = service.getSystemService(NotificationManager::class.java)
        val statusChannel = nm.getNotificationChannel(CastService.CHANNEL)
        val alertChannel = nm.getNotificationChannel(CastService.ALERT_CHANNEL)
        assertNotNull(statusChannel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, statusChannel.importance)
        assertNotNull(alertChannel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, alertChannel.importance)
        assertTrue(alertChannel.description.orEmpty().isNotBlank())

        val shadowNm = shadowOf(nm)
        val alertNotif = shadowNm.getNotification(CastService.ALERT_NOTIF_ID)
        assertNotNull("Expected one-shot high-priority disconnect alert notification", alertNotif)
        assertEquals(CastService.ALERT_CHANNEL, alertNotif.channelId)
        assertTrue((alertNotif.flags and Notification.FLAG_AUTO_CANCEL) != 0)
        assertEquals(0, alertNotif.flags and Notification.FLAG_ONGOING_EVENT)
        assertNotNull("Tapping alert notification must open QuickCastPanelActivity", alertNotif.contentIntent)
        val alertBody = alertNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue("Alert body should mention paused action, got: $alertBody", alertBody.contains("暂停播放"))

        controller.destroy()
    }

    @Test
    fun allReceiversErrorAutoStop_resumeLocalPolicy_doesNotPauseMediaAndReportsLocalResume() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        // Set manual=PAUSE_PLAYBACK and abnormal=RESUME_LOCAL to prove abnormal route ignores manual setting
        store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
        store.abnormalDisconnectPlaybackAction = PostDisconnectPlaybackAction.RESUME_LOCAL
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val fakeBackend = CountingCaptureBackend()

        CastService.running.set(true)
        CastService.source = "app"
        CastService.paused = false
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.radio"
        service.resetSessionCounters()
        service.setCaptureBackendForTest(fakeBackend, uid = 10042, keepLocalOutput = false)

        var pauseCalls = 0
        service.pauseActiveAudioSourceOverrideForTest = {
            pauseCalls++
            true
        }

        val errStats = allErrorStatsJson("192.0.2.10")
        CastService.lastStats = errStats
        assertTrue(service.evaluateAllReceiversErrorFromStats(errStats))
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(CastService.running.get())
        assertEquals(1, fakeBackend.stopCount.get())
        assertEquals("RESUME_LOCAL must NOT pause active playback", 0, pauseCalls)

        val alertNotif = shadowOf(service.getSystemService(NotificationManager::class.java))
            .getNotification(CastService.ALERT_NOTIF_ID)
        assertNotNull(alertNotif)
        val alertBody = alertNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertTrue("Alert body should mention switched back to local playback, got: $alertBody", alertBody.contains("切回本机播放"))

        controller.destroy()
    }

    @Test
    fun manualStop_honorsPostDisconnectPolicy_neverFiresDisconnectAlert_andNeverTogglesPausedMedia() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        val mediaSession = MediaSession(service, "test-post-disconnect")
        try {
            val playingState = PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, 5000L, 1.0f)
                .setActions(PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY)
                .build()
            mediaSession.setPlaybackState(playingState)
            val mediaController = MediaController(service, mediaSession.sessionToken)

            var simulatedState: Int? = PlaybackState.STATE_PLAYING
            val sentButtons = mutableListOf<Int>()
            val sentTransport = mutableListOf<MediaControlDispatchPolicy.ControlAction>()
            val tracker = NowPlayingTracker(context = service, onUpdate = {}, publishMetadata = false).apply {
                packageNameOverrideForTest = { "com.example.music" }
                playbackStateOverrideForTest = { simulatedState }
                isMedia3ServicePackageOverrideForTest = { true }
                dispatchMediaButtonOverrideForTest = { _, keyCode ->
                    sentButtons += keyCode
                    true
                }
                sendTransportOverrideForTest = { _, action ->
                    sentTransport += action
                }
                refreshControllersForTest(listOf(mediaController))
            }

            // 0) Fresh defaults: manual stop defaults to RESUME_LOCAL (even while abnormal is PAUSE_PLAYBACK) -> does NOT pause media
            assertEquals(PostDisconnectPlaybackAction.RESUME_LOCAL, store.manualDisconnectPlaybackAction)
            assertEquals(PostDisconnectPlaybackAction.PAUSE_PLAYBACK, store.abnormalDisconnectPlaybackAction)
            CastService.running.set(true)
            CastService.source = "app"
            CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
            CastService.targetPackage = "com.example.music"
            service.resetSessionCounters()
            service.setSessionTrackerForTest(tracker)

            service.onStartCommand(
                Intent(service, CastService::class.java)
                    .setAction(CastService.ACTION_STOP)
                    .putExtra(CastService.EXTRA_STOP_SOURCE, CastService.STOP_SOURCE_MAIN_UI),
                0,
                0,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(CastService.running.get())
            assertTrue("Fresh default manual stop (RESUME_LOCAL) must not pause media", sentButtons.isEmpty())
            assertTrue(sentTransport.isEmpty())

            // 1) Manual stop with PAUSE_PLAYBACK (while abnormal is RESUME_LOCAL) while playing -> dispatches explicit PAUSE once, NO disconnect alert
            tracker.refreshControllersForTest(listOf(mediaController))
            store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
            store.abnormalDisconnectPlaybackAction = PostDisconnectPlaybackAction.RESUME_LOCAL
            CastService.running.set(true)
            CastService.source = "app"
            CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
            CastService.targetPackage = "com.example.music"
            service.resetSessionCounters()
            service.setSessionTrackerForTest(tracker)

            service.onStartCommand(
                Intent(service, CastService::class.java)
                    .setAction(CastService.ACTION_STOP)
                    .putExtra(CastService.EXTRA_STOP_SOURCE, CastService.STOP_SOURCE_MAIN_UI),
                0,
                1,
            )
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(CastService.running.get())
            assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), sentButtons)
            assertTrue(sentTransport.isEmpty())
            val nm = shadowOf(service.getSystemService(NotificationManager::class.java))
            assertNull("Manual stop must NEVER fire disconnect alert notification", nm.getNotification(CastService.ALERT_NOTIF_ID))

            // 2) Manual stop with PAUSE_PLAYBACK while already PAUSED -> NEVER sends PLAY or toggle
            sentButtons.clear()
            sentTransport.clear()
            simulatedState = PlaybackState.STATE_PAUSED
            tracker.refreshControllersForTest(listOf(mediaController))
            CastService.running.set(true)
            CastService.source = "app"
            CastService.targetPackage = "com.example.music"
            service.resetSessionCounters()
            service.setSessionTrackerForTest(tracker)

            service.onStartCommand(
                Intent(service, CastService::class.java)
                    .setAction(CastService.ACTION_STOP)
                    .putExtra(CastService.EXTRA_STOP_SOURCE, CastService.STOP_SOURCE_QUICK_PANEL),
                0,
                2,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Already-paused session must never receive PLAY/toggle", sentButtons.isEmpty())
            assertTrue(sentTransport.isEmpty())
            assertNull(nm.getNotification(CastService.ALERT_NOTIF_ID))

            // 3) Manual stop with RESUME_LOCAL (while abnormal is PAUSE_PLAYBACK) while playing -> does NOT pause playback, NO alert
            sentButtons.clear()
            sentTransport.clear()
            simulatedState = PlaybackState.STATE_PLAYING
            tracker.refreshControllersForTest(listOf(mediaController))
            store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.RESUME_LOCAL
            store.abnormalDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
            CastService.running.set(true)
            CastService.source = "app"
            CastService.targetPackage = "com.example.music"
            service.resetSessionCounters()
            service.setSessionTrackerForTest(tracker)

            service.onStartCommand(
                Intent(service, CastService::class.java)
                    .setAction(CastService.ACTION_STOP)
                    .putExtra(CastService.EXTRA_STOP_SOURCE, CastService.STOP_SOURCE_NOTIFICATION),
                0,
                3,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("RESUME_LOCAL must not pause media on manual stop", sentButtons.isEmpty())
            assertTrue(sentTransport.isEmpty())
            assertNull(nm.getNotification(CastService.ALERT_NOTIF_ID))

            // 4) Internal silence-recovery reconnect (EXTRA_SKIP_POST_DISCONNECT_PAUSE=true) -> skips pause even under PAUSE_PLAYBACK
            store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
            CastService.running.set(true)
            CastService.source = "app"
            CastService.targetPackage = "com.example.music"
            service.resetSessionCounters()
            service.setSessionTrackerForTest(tracker)

            service.onStartCommand(
                Intent(service, CastService::class.java)
                    .setAction(CastService.ACTION_STOP)
                    .putExtra(CastService.EXTRA_STOP_SOURCE, CastService.STOP_SOURCE_MAIN_UI)
                    .putExtra(CastService.EXTRA_SKIP_POST_DISCONNECT_PAUSE, true),
                0,
                4,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sentButtons.isEmpty())

            tracker.stop()
        } finally {
            mediaSession.release()
            controller.destroy()
        }
    }

    @Test
    fun castTileService_distinguishesNormalPausedReconnectingPartialErrorAllErrorAndIdle_andLocalizesZhEnJa() {
        val app = RuntimeEnvironment.getApplication()

        // Verify all 6 states in zh-CN
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        val zhStrings = CastTileService.TileStrings.fromContext(AppLocaleManager.localizedContext(app))

        val idle = CastTileService.resolveTilePresentation(
            running = false,
            paused = false,
            statsJson = "",
            activeReceiverCount = 0,
            masterVolume = 40,
            strings = zhStrings,
        )
        assertEquals(Tile.STATE_INACTIVE, idle.state)
        assertEquals("点击选择音箱", idle.subtitle)

        val casting = CastTileService.resolveTilePresentation(
            running = true,
            paused = false,
            statsJson = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2},{"ip":"192.0.2.11","ui_state":"streaming","state":2}]}""",
            activeReceiverCount = 2,
            masterVolume = 45,
            strings = zhStrings,
        )
        assertEquals(Tile.STATE_ACTIVE, casting.state)
        assertEquals("2 台 · 45%", casting.subtitle)

        val paused = CastTileService.resolveTilePresentation(
            running = true,
            paused = true,
            statsJson = """{"paused":true,"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":3},{"ip":"192.0.2.11","ui_state":"streaming","state":3}]}""",
            activeReceiverCount = 2,
            masterVolume = 45,
            strings = zhStrings,
        )
        assertEquals(Tile.STATE_ACTIVE, paused.state)
        assertEquals("2 台 · 已暂停", paused.subtitle)

        val reconnecting = CastTileService.resolveTilePresentation(
            running = true,
            paused = false,
            statsJson = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2},{"ip":"192.0.2.11","ui_state":"reconnecting"}]}""",
            activeReceiverCount = 2,
            masterVolume = 45,
            strings = zhStrings,
        )
        assertEquals(Tile.STATE_ACTIVE, reconnecting.state)
        assertEquals("2 台 · 重连中", reconnecting.subtitle)
        assertNotEquals(casting.subtitle, reconnecting.subtitle)

        val partialError = CastTileService.resolveTilePresentation(
            running = true,
            paused = false,
            statsJson = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2},{"ip":"192.0.2.11","ui_state":"error"}]}""",
            activeReceiverCount = 2,
            masterVolume = 45,
            strings = zhStrings,
        )
        assertEquals(Tile.STATE_ACTIVE, partialError.state)
        assertEquals("2 台 · 1 台异常", partialError.subtitle)
        assertNotEquals(casting.subtitle, partialError.subtitle)

        val allError = CastTileService.resolveTilePresentation(
            running = true,
            paused = false,
            statsJson = allErrorStatsJson("192.0.2.10", "192.0.2.11"),
            activeReceiverCount = 2,
            masterVolume = 45,
            strings = zhStrings,
        )
        assertEquals(
            "All-error state must be STATE_INACTIVE and never visually identical to normal casting",
            Tile.STATE_INACTIVE,
            allError.state,
        )
        assertEquals("连接异常", allError.subtitle)

        // Verify distinct zh-CN / en / ja localizations for new tile & disconnect alert strings
        val allErrSubs = mutableSetOf<String>()
        val alertTitles = mutableSetOf<String>()
        val alertBodiesPaused = mutableSetOf<String>()
        val alertBodiesLocal = mutableSetOf<String>()
        for (lang in listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)) {
            AppLocaleManager.saveSelectedLanguage(app, lang)
            val ctx = AppLocaleManager.localizedContext(app)
            val strings = CastTileService.TileStrings.fromContext(ctx)
            allErrSubs += strings.allError
            assertTrue(strings.reconnectingFmt(2).contains("2"))
            assertTrue(strings.partialErrorFmt(2, 1).contains("1"))

            val alertStrings = CastNotificationFormatter.DisconnectAlertStrings.fromContext(ctx)
            val pausedCopy = CastNotificationFormatter.formatDisconnectAlert(
                statsJson = allErrorStatsJson("192.0.2.10"),
                deviceNamesByIp = mapOf("192.0.2.10" to "小爱音箱-0001"),
                playbackPaused = true,
                strings = alertStrings,
            )
            val localCopy = CastNotificationFormatter.formatDisconnectAlert(
                statsJson = allErrorStatsJson("192.0.2.10", "192.0.2.11"),
                playbackPaused = false,
                strings = alertStrings,
            )
            assertTrue(pausedCopy.body.contains("小爱音箱-0001"))
            assertTrue(localCopy.body.contains("2"))
            alertTitles += pausedCopy.title
            alertBodiesPaused += pausedCopy.body
            alertBodiesLocal += localCopy.body
        }
        assertEquals(3, allErrSubs.size)
        assertEquals(3, alertTitles.size)
        assertEquals(3, alertBodiesPaused.size)
        assertEquals(3, alertBodiesLocal.size)
    }

    @Test
    fun castService_syncTileStateFromStats_refreshesTileOnlyOnAggregateTransitions() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        CastService.running.set(true)
        CastService.paused = false
        service.resetSessionCounters()

        var refreshCount = 0
        service.requestTileRefreshOverrideForTest = { refreshCount++ }

        val normalStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2},{"ip":"192.0.2.11","ui_state":"streaming","state":2}]}"""
        val reconnectingStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2},{"ip":"192.0.2.11","ui_state":"reconnecting"}]}"""
        val partialErrStats = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming","state":2},{"ip":"192.0.2.11","ui_state":"error"}]}"""
        val allErrStats = allErrorStatsJson("192.0.2.10", "192.0.2.11")

        // Steady normal -> triggers once, repeat poll does not spam
        assertTrue(service.syncTileStateFromStats(normalStats))
        assertFalse(service.syncTileStateFromStats(normalStats))
        assertEquals(1, refreshCount)

        // Transition normal -> reconnecting
        assertTrue(service.syncTileStateFromStats(reconnectingStats))
        assertFalse(service.syncTileStateFromStats(reconnectingStats))
        assertEquals(2, refreshCount)

        // Transition reconnecting -> partial error
        assertTrue(service.syncTileStateFromStats(partialErrStats))
        assertFalse(service.syncTileStateFromStats(partialErrStats))
        assertEquals(3, refreshCount)

        // Transition partial error -> all error
        assertTrue(service.syncTileStateFromStats(allErrStats))
        assertEquals(4, refreshCount)

        controller.destroy()
    }

    @Test
    fun bluetoothAutoSwitchTracker_filtersDeviceTypesIgnoresPreExistingAndAllowsReconnect() {
        val api34Tracker = BluetoothAudioDeviceCompat.AutoSwitchTracker(sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        // Accepted sink types on API 34
        assertTrue(BluetoothAudioDeviceCompat.isBluetoothMediaOutputType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 34))
        assertTrue(BluetoothAudioDeviceCompat.isBluetoothMediaOutputType(AudioDeviceInfo.TYPE_HEARING_AID, 34))
        assertTrue(BluetoothAudioDeviceCompat.isBluetoothMediaOutputType(AudioDeviceInfo.TYPE_BLE_HEADSET, 34))
        assertTrue(BluetoothAudioDeviceCompat.isBluetoothMediaOutputType(AudioDeviceInfo.TYPE_BLE_SPEAKER, 34))

        // API 29 guard: A2DP & HEARING_AID accepted, API 31 BLE types not matched
        assertTrue(BluetoothAudioDeviceCompat.isBluetoothMediaOutputType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 29))
        assertTrue(BluetoothAudioDeviceCompat.isBluetoothMediaOutputType(AudioDeviceInfo.TYPE_HEARING_AID, 29))
        assertFalse(BluetoothAudioDeviceCompat.isBluetoothMediaOutputType(AudioDeviceInfo.TYPE_BLE_HEADSET, 29))
        assertFalse(BluetoothAudioDeviceCompat.isBluetoothMediaOutputType(AudioDeviceInfo.TYPE_BLE_SPEAKER, 29))

        // Excluded types: SCO (call-only / smartwatch), wired, USB, built-in
        val excludedTypes = listOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        )
        for (type in excludedTypes) {
            assertFalse("Type $type must be excluded", BluetoothAudioDeviceCompat.isBluetoothMediaOutputType(type, 34))
        }

        // Non-sink (microphone/source) Bluetooth device must be rejected
        assertFalse(
            api34Tracker.isEligibleBluetoothMediaOutput(
                BluetoothAudioDeviceCompat.AudioDeviceSnapshot(
                    id = 99,
                    type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    isSink = false,
                ),
            ),
        )

        // Pre-existing BT headphone present at seed time -> initial callback must NOT trigger
        val preExisting = BluetoothAudioDeviceCompat.AudioDeviceSnapshot(
            id = 10,
            type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            isSink = true,
        )
        api34Tracker.seedInitialDevices(listOf(preExisting))
        assertNull(
            "Initial callback echoing pre-existing headphones must be ignored",
            api34Tracker.onDevicesAdded(listOf(preExisting), isCasting = true, toggleEnabled = true),
        )

        // Without explicit seed, first onDevicesAdded callback acts as initial baseline and is ignored
        val unseededTracker = BluetoothAudioDeviceCompat.AutoSwitchTracker(sdkInt = 34)
        assertNull(
            "Unseeded initial registration snapshot must be ignored",
            unseededTracker.onDevicesAdded(listOf(preExisting), isCasting = true, toggleEnabled = true),
        )

        // Toggle OFF or not casting must ignore newly added devices (while still recording them as known)
        val newBle = BluetoothAudioDeviceCompat.AudioDeviceSnapshot(
            id = 20,
            type = AudioDeviceInfo.TYPE_BLE_HEADSET,
            isSink = true,
        )
        assertNull(api34Tracker.onDevicesAdded(listOf(newBle), isCasting = false, toggleEnabled = true))
        assertNull(api34Tracker.onDevicesAdded(listOf(newBle), isCasting = true, toggleEnabled = false))

        // After disconnect (onDevicesRemoved) and reconnect while casting + toggle ON -> triggers!
        api34Tracker.onDevicesRemoved(listOf(preExisting))
        val triggered = api34Tracker.onDevicesAdded(listOf(preExisting), isCasting = true, toggleEnabled = true)
        assertEquals(preExisting, triggered)
    }

    @Test
    fun castService_bluetoothAutoSwitch_forcesResumeOverridesPausePoliciesAndSuppressesAlerts() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        // Set BOTH disconnect policies to PAUSE_PLAYBACK to prove BT auto-switch overrides them and NEVER pauses
        store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
        store.abnormalDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
        store.autoSwitchOnBluetoothHeadphones = true

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val fakeBackend = CountingCaptureBackend()

        CastService.running.set(true)
        CastService.source = "app"
        CastService.paused = false
        CastService.activeEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.radio"
        CastService.targetLabel = "ExampleRadio"
        CastService.setActiveReceiverIps(listOf("192.0.2.10"))
        service.resetSessionCounters()
        service.setCaptureBackendForTest(fakeBackend, uid = 10042, keepLocalOutput = false)

        var pauseCalls = 0
        var tileRefreshes = 0
        service.pauseActiveAudioSourceOverrideForTest = {
            pauseCalls++
            true
        }
        service.requestTileRefreshOverrideForTest = { tileRefreshes++ }

        val preExistingHeadphones = BluetoothAudioDeviceCompat.AudioDeviceSnapshot(
            id = 101,
            type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            isSink = true,
        )
        service.seedBluetoothAutoSwitchDevices(listOf(preExistingHeadphones))

        // 1) Initial callback echoing pre-existing BT headphones -> ignored, cast keeps running
        assertFalse(service.handleAudioDevicesAddedForBluetoothAutoSwitch(listOf(preExistingHeadphones)))
        assertTrue(CastService.running.get())

        // 2) Newly added SCO smartwatch, wired headset, USB headset, and non-sink BT -> ignored
        val ignoredDevices = listOf(
            BluetoothAudioDeviceCompat.AudioDeviceSnapshot(102, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, isSink = true),
            BluetoothAudioDeviceCompat.AudioDeviceSnapshot(103, AudioDeviceInfo.TYPE_WIRED_HEADSET, isSink = true),
            BluetoothAudioDeviceCompat.AudioDeviceSnapshot(104, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, isSink = true),
            BluetoothAudioDeviceCompat.AudioDeviceSnapshot(105, AudioDeviceInfo.TYPE_USB_HEADSET, isSink = true),
            BluetoothAudioDeviceCompat.AudioDeviceSnapshot(106, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, isSink = false),
        )
        assertFalse(service.handleAudioDevicesAddedForBluetoothAutoSwitch(ignoredDevices))
        assertTrue(CastService.running.get())

        // 3) Newly connected Bluetooth A2DP headphones -> debounced (~350ms), then stops cast, releases mute, NEVER pauses, NO disconnect alert
        val newlyConnectedA2dp = BluetoothAudioDeviceCompat.AudioDeviceSnapshot(
            id = 201,
            type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            isSink = true,
        )
        assertTrue(service.handleAudioDevicesAddedForBluetoothAutoSwitch(listOf(newlyConnectedA2dp)))
        shadowOf(Looper.getMainLooper()).idle()

        // Within debounce window (< 350ms), cast must NOT tear down immediately (avoids A2DP/AVRCP collision)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertTrue("CastService must stay running during BT route-stabilization debounce", CastService.running.get())
        assertEquals(0, fakeBackend.stopCount.get())

        // After debounce window elapses, auto-switch executes cleanly
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(CastService.BLUETOOTH_AUTOSWITCH_DEBOUNCE_MS),
        )

        assertFalse("CastService must stop after BT stabilization debounce", CastService.running.get())
        assertEquals("Capture backend must stop immediately to release loopback/local mute", 1, fakeBackend.stopCount.get())
        assertEquals("BT auto-switch MUST override PAUSE_PLAYBACK and NEVER pause playback", 0, pauseCalls)
        assertTrue("QS tile refresh must be requested on BT auto-switch stop", tileRefreshes >= 1)
        assertEquals("BT auto-switch must not set failure message", "", CastService.lastFailMessage)
        assertFalse("Silence recovery must remain inactive", CastService.silenceRecoveryState.active)

        val nm = shadowOf(service.getSystemService(NotificationManager::class.java))
        assertNull("BT auto-switch must NEVER post abnormal disconnect alert", nm.getNotification(CastService.ALERT_NOTIF_ID))

        val opsText = File(service.applicationContext.filesDir, "cast_ops.log").readText()
        assertTrue(
            "stopCast disconnect policy decision summary must be written to cast_ops.log",
            opsText.contains("POST_DISCONNECT_POLICY") && opsText.contains("mode=bluetooth_autoswitch"),
        )

        controller.destroy()
    }

    @Test
    fun castService_bluetoothAutoSwitch_cancelsDebounceOnDisconnectOrManualStopAndAllowsReconnect() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        store.autoSwitchOnBluetoothHeadphones = true

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val fakeBackend = CountingCaptureBackend()

        CastService.running.set(true)
        CastService.source = "app"
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.radio"
        service.resetSessionCounters()
        service.setCaptureBackendForTest(fakeBackend, uid = 10042, keepLocalOutput = false)
        service.seedBluetoothAutoSwitchDevices(emptyList())

        val btHeadphones = BluetoothAudioDeviceCompat.AudioDeviceSnapshot(
            id = 401,
            type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            isSink = true,
        )

        // 1) Connect then disconnect within debounce window -> cancelled, cast keeps running
        assertTrue(service.handleAudioDevicesAddedForBluetoothAutoSwitch(listOf(btHeadphones)))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
        service.handleAudioDevicesRemovedForBluetoothAutoSwitch(listOf(btHeadphones))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CastService.BLUETOOTH_AUTOSWITCH_DEBOUNCE_MS + 100L))
        assertTrue("Cast must remain running when BT disconnects within debounce window", CastService.running.get())
        assertEquals(0, fakeBackend.stopCount.get())

        // 2) Reconnect later in the same session -> debounce completes and stops cast cleanly
        assertTrue(service.handleAudioDevicesAddedForBluetoothAutoSwitch(listOf(btHeadphones)))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CastService.BLUETOOTH_AUTOSWITCH_DEBOUNCE_MS))
        assertFalse("Reconnect after cancelled debounce must trigger auto-switch", CastService.running.get())
        assertEquals(1, fakeBackend.stopCount.get())

        // 3) Manual stop within debounce window -> pending BT runnable is cancelled cleanly (no extra stop)
        CastService.running.set(true)
        service.resetSessionCounters()
        service.setCaptureBackendForTest(fakeBackend, uid = 10042, keepLocalOutput = false)
        service.seedBluetoothAutoSwitchDevices(emptyList())
        assertTrue(service.handleAudioDevicesAddedForBluetoothAutoSwitch(listOf(btHeadphones)))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        service.stopCast(
            trigger = "action_stop:main_ui",
            policyMode = CastService.DisconnectPolicyMode.MANUAL,
        )
        assertFalse(CastService.running.get())
        assertEquals(2, fakeBackend.stopCount.get())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CastService.BLUETOOTH_AUTOSWITCH_DEBOUNCE_MS + 100L))
        assertEquals("Cancelled BT debounce must not re-stop after manual stop", 2, fakeBackend.stopCount.get())

        val opsText = File(service.applicationContext.filesDir, "cast_ops.log").readText()
        assertTrue(
            "Manual stopCast policy summary must be recorded in cast_ops.log",
            opsText.contains("POST_DISCONNECT_POLICY trigger=action_stop:main_ui mode=manual"),
        )

        controller.destroy()
    }

    @Test
    fun castService_bluetoothAutoSwitch_toggleOffIgnoresNewlyConnectedBluetoothHeadphones() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        assertFalse("BT auto-switch must default to OFF", store.autoSwitchOnBluetoothHeadphones)

        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val fakeBackend = CountingCaptureBackend()

        CastService.running.set(true)
        CastService.source = "app"
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.radio"
        service.resetSessionCounters()
        service.setCaptureBackendForTest(fakeBackend, uid = 10042, keepLocalOutput = false)
        service.seedBluetoothAutoSwitchDevices(emptyList())

        val newA2dp = BluetoothAudioDeviceCompat.AudioDeviceSnapshot(
            id = 301,
            type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            isSink = true,
        )
        assertFalse(service.handleAudioDevicesAddedForBluetoothAutoSwitch(listOf(newA2dp)))
        assertTrue("Cast must remain running when BT auto-switch toggle is OFF", CastService.running.get())
        assertEquals(0, fakeBackend.stopCount.get())

        controller.destroy()
    }

    @Test
    fun issue178_trilingualSettingsStringsAreDistinctAcrossZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val keys = listOf(
            R.string.settings_manual_disconnect_title,
            R.string.settings_manual_disconnect_sub,
            R.string.settings_abnormal_disconnect_title,
            R.string.settings_abnormal_disconnect_sub,
            R.string.settings_bt_headphones_autoswitch_title,
            R.string.settings_bt_headphones_autoswitch_sub,
        )
        for (resId in keys) {
            val values = mutableSetOf<String>()
            for (lang in listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)) {
                AppLocaleManager.saveSelectedLanguage(app, lang)
                val text = AppLocaleManager.localizedContext(app).getString(resId)
                assertTrue("String resource $resId must not be blank in $lang", text.isNotBlank())
                values += text
            }
            assertEquals("Expected 3 distinct trilingual strings for resId=$resId", 3, values.size)
        }
    }
}
