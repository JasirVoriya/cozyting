package com.cozyting.app.cast

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Looper
import android.view.KeyEvent
import com.cozyting.app.CastService
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.SilenceRecoverySnapshot
import com.cozyting.app.compat.BluetoothAudioDeviceCompat
import com.cozyting.app.ui.PostDisconnectPlaybackAction
import com.cozyting.app.ui.PrefsCastSettingsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalPlaybackContinuityGuardTest {

    @Before
    fun setUp() {
        resetState()
    }

    @After
    fun tearDown() {
        resetState()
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
        CastService.clearActiveReceiverIps()
        CastService.clearRecentEventsForTest()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(PrefsCastSettingsStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun buildPlaybackState(state: Int): PlaybackState =
        PlaybackState.Builder()
            .setState(state, 5000L, if (state == PlaybackState.STATE_PLAYING) 1.0f else 0.0f)
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
            .build()

    @Test
    fun manualResumeLocal_survivesServiceDestroy_dispatchesExplicitPlayAtMostOnceAndCleansUp() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.RESUME_LOCAL

        val mediaSession = MediaSession(app, "continuity-manual")
        val serviceController = Robolectric.buildService(CastService::class.java).create()
        val service = serviceController.get()
        try {
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PLAYING))
            val mc = MediaController(app, mediaSession.sessionToken)

            var currentState: Int? = PlaybackState.STATE_PLAYING
            val sentTransport = mutableListOf<MediaControlDispatchPolicy.ControlAction>()
            val sentButtons = mutableListOf<Int>()
            val guardTrackers = mutableListOf<NowPlayingTracker>()

            CastService.localContinuityGuard = LocalPlaybackContinuityGuard(
                isCastRunning = { CastService.running.get() },
                trackerFactory = { appCtx, onSessionsChanged ->
                    NowPlayingTracker(
                        context = appCtx,
                        onUpdate = {},
                        onSessionsChanged = onSessionsChanged,
                        publishMetadata = false,
                        ignoreSameStateProgressUpdates = true,
                    ).apply {
                        activeSessionsProviderForTest = { listOf(mc) }
                        packageNameOverrideForTest = { "com.example.music" }
                        playbackStateOverrideForTest = { currentState }
                        isMedia3ServicePackageOverrideForTest = { false }
                        sendTransportOverrideForTest = { _, action -> sentTransport += action }
                        dispatchMediaButtonOverrideForTest = { _, keyCode ->
                            sentButtons += keyCode
                            true
                        }
                        guardTrackers += this
                    }
                },
            )

            val serviceTracker = NowPlayingTracker(context = service, onUpdate = {}, publishMetadata = false).apply {
                packageNameOverrideForTest = { "com.example.music" }
                playbackStateOverrideForTest = { currentState }
                refreshControllersForTest(listOf(mc))
            }

            CastService.running.set(true)
            CastService.source = "app"
            CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
            CastService.targetPackage = "com.example.music"
            service.resetSessionCounters()
            service.setSessionTrackerForTest(serviceTracker)
            service.notificationListenerEnabledOverrideForTest = { true }

            // Trigger MANUAL stop -> stopCast + stopSelf
            service.onStartCommand(
                Intent(service, CastService::class.java)
                    .setAction(CastService.ACTION_STOP)
                    .putExtra(CastService.EXTRA_STOP_SOURCE, CastService.STOP_SOURCE_MAIN_UI),
                0,
                1,
            )
            // Simulate Android immediately destroying CastService right after stopSelf()
            serviceController.destroy()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(CastService.running.get())
            assertTrue("Continuity guard must survive CastService.onDestroy()", CastService.localContinuityGuard.isMonitoringForTest())
            assertTrue("No PLAY while target is still PLAYING", sentTransport.isEmpty())
            assertTrue(sentButtons.isEmpty())

            // Advance 300ms (inside 2500ms window and past 120ms settle delay) and simulate unexpected pause
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            currentState = PlaybackState.STATE_PAUSED
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PAUSED))
            guardTrackers.last().refreshControllersForTest(listOf(mc))
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(listOf(MediaControlDispatchPolicy.ControlAction.PLAY), sentTransport)
            assertTrue("Explicit PLAY via transport first, never toggle", sentButtons.isEmpty())

            // Even if target flickers to PLAYING then PAUSED again, NEVER send a second PLAY
            currentState = PlaybackState.STATE_PAUSED
            guardTrackers.last().refreshControllersForTest(listOf(mc))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, sentTransport.size)

            // Target recovers to PLAYING -> guard cleans up immediately and cancels delayed media-button fallback
            currentState = PlaybackState.STATE_PLAYING
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PLAYING))
            guardTrackers.last().refreshControllersForTest(listOf(mc))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000))

            assertFalse("Guard must clean up after playback recovers", CastService.localContinuityGuard.isMonitoringForTest())
            assertEquals(1, sentTransport.size)
            assertTrue("Recovered playback must not trigger delayed media button", sentButtons.isEmpty())
        } finally {
            mediaSession.release()
        }
    }

    @Test
    fun bluetoothAutoSwitch_dispatchesExplicitPlayOnceOnStoppedTransition_andNeverToggleKeyCode() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        store.autoSwitchOnBluetoothHeadphones = true
        store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK

        val mediaSession = MediaSession(app, "continuity-bt")
        val serviceController = Robolectric.buildService(CastService::class.java).create()
        val service = serviceController.get()
        try {
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PLAYING))
            val mc = MediaController(app, mediaSession.sessionToken)

            var currentState: Int? = PlaybackState.STATE_PLAYING
            val sentButtons = mutableListOf<Int>()
            val guardTrackers = mutableListOf<NowPlayingTracker>()

            CastService.localContinuityGuard = LocalPlaybackContinuityGuard(
                isCastRunning = { CastService.running.get() },
                trackerFactory = { appCtx, onSessionsChanged ->
                    NowPlayingTracker(
                        context = appCtx,
                        onUpdate = {},
                        onSessionsChanged = onSessionsChanged,
                        publishMetadata = false,
                        ignoreSameStateProgressUpdates = true,
                    ).apply {
                        activeSessionsProviderForTest = { listOf(mc) }
                        packageNameOverrideForTest = { "com.example.music" }
                        playbackStateOverrideForTest = { currentState }
                        isMedia3ServicePackageOverrideForTest = { true }
                        dispatchMediaButtonOverrideForTest = { _, keyCode ->
                            sentButtons += keyCode
                            true
                        }
                        guardTrackers += this
                    }
                },
            )

            val serviceTracker = NowPlayingTracker(context = service, onUpdate = {}, publishMetadata = false).apply {
                packageNameOverrideForTest = { "com.example.music" }
                playbackStateOverrideForTest = { currentState }
                refreshControllersForTest(listOf(mc))
            }

            CastService.running.set(true)
            CastService.source = "app"
            CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
            CastService.targetPackage = "com.example.music"
            service.resetSessionCounters()
            service.setSessionTrackerForTest(serviceTracker)
            service.notificationListenerEnabledOverrideForTest = { true }
            service.seedBluetoothAutoSwitchDevices(emptyList())

            val btHeadphones = BluetoothAudioDeviceCompat.AudioDeviceSnapshot(
                id = 501,
                type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                isSink = true,
            )
            assertTrue(service.handleAudioDevicesAddedForBluetoothAutoSwitch(listOf(btHeadphones)))

            // Advance past BT stabilization debounce
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CastService.BLUETOOTH_AUTOSWITCH_DEBOUNCE_MS))
            serviceController.destroy()

            assertFalse(CastService.running.get())
            assertTrue(CastService.localContinuityGuard.isMonitoringForTest())

            // Music app unexpectedly transitions to STOPPED after A2DP route switch
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            currentState = PlaybackState.STATE_STOPPED
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_STOPPED))
            guardTrackers.last().refreshControllersForTest(listOf(mc))
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PLAY), sentButtons)

            // Wait for post-play grace cleanup
            shadowOf(Looper.getMainLooper()).idleFor(
                Duration.ofMillis(LocalPlaybackContinuityGuard.DEFAULT_POST_PLAY_GRACE_MS + 50L),
            )
            assertFalse("Guard must clean up after post-play grace window", CastService.localContinuityGuard.isMonitoringForTest())
        } finally {
            mediaSession.release()
        }
    }

    @Test
    fun continuityGuard_strictlyBlockedWhenMissingPermissionOrNotPlayingOrAbnormalOrPausePolicy() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        val mediaSession = MediaSession(app, "continuity-guards")
        val serviceController = Robolectric.buildService(CastService::class.java).create()
        val service = serviceController.get()
        try {
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PLAYING))
            val mc = MediaController(app, mediaSession.sessionToken)
            var currentState: Int? = PlaybackState.STATE_PLAYING
            var pkgName = "com.example.music"
            var playCalls = 0

            CastService.localContinuityGuard = LocalPlaybackContinuityGuard(
                isCastRunning = { CastService.running.get() },
                trackerFactory = { appCtx, onSessionsChanged ->
                    NowPlayingTracker(
                        context = appCtx,
                        onUpdate = {},
                        onSessionsChanged = onSessionsChanged,
                        publishMetadata = false,
                        ignoreSameStateProgressUpdates = true,
                    ).apply {
                        activeSessionsProviderForTest = { listOf(mc) }
                        packageNameOverrideForTest = { pkgName }
                        playbackStateOverrideForTest = { currentState }
                        sendTransportOverrideForTest = { _, action ->
                            if (action == MediaControlDispatchPolicy.ControlAction.PLAY) playCalls++
                        }
                    }
                },
            )

            val serviceTracker = NowPlayingTracker(context = service, onUpdate = {}, publishMetadata = false).apply {
                packageNameOverrideForTest = { pkgName }
                playbackStateOverrideForTest = { currentState }
                refreshControllersForTest(listOf(mc))
            }
            service.setSessionTrackerForTest(serviceTracker)

            // Case 1: Notification listener permission missing -> NEVER armed
            store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.RESUME_LOCAL
            CastService.running.set(true)
            CastService.source = "app"
            CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
            CastService.targetPackage = "com.example.music"
            service.notificationListenerEnabledOverrideForTest = { false }
            service.stopCast(trigger = "action_stop:main_ui", policyMode = CastService.DisconnectPolicyMode.MANUAL)
            assertFalse(CastService.localContinuityGuard.isMonitoringForTest())

            // Case 2: Target was PAUSED before stopCast -> NEVER armed
            currentState = PlaybackState.STATE_PAUSED
            serviceTracker.refreshControllersForTest(listOf(mc))
            CastService.running.set(true)
            service.notificationListenerEnabledOverrideForTest = { true }
            service.stopCast(trigger = "action_stop:main_ui", policyMode = CastService.DisconnectPolicyMode.MANUAL)
            assertFalse(CastService.localContinuityGuard.isMonitoringForTest())

            // Case 3: Different app is PLAYING while targetPackage is NOT -> NEVER armed
            currentState = PlaybackState.STATE_PLAYING
            pkgName = "com.example.other_video"
            serviceTracker.refreshControllersForTest(listOf(mc))
            CastService.running.set(true)
            CastService.targetPackage = "com.example.music"
            service.stopCast(trigger = "action_stop:main_ui", policyMode = CastService.DisconnectPolicyMode.MANUAL)
            assertFalse(CastService.localContinuityGuard.isMonitoringForTest())

            // Case 4: ABNORMAL disconnect (even when abnormal policy is RESUME_LOCAL!) -> NEVER armed
            pkgName = "com.example.music"
            serviceTracker.refreshControllersForTest(listOf(mc))
            store.abnormalDisconnectPlaybackAction = PostDisconnectPlaybackAction.RESUME_LOCAL
            CastService.running.set(true)
            service.stopCast(trigger = "all_receivers_error", policyMode = CastService.DisconnectPolicyMode.ABNORMAL)
            assertFalse(CastService.localContinuityGuard.isMonitoringForTest())

            // Case 5: MANUAL + PAUSE_PLAYBACK -> NEVER armed
            store.manualDisconnectPlaybackAction = PostDisconnectPlaybackAction.PAUSE_PLAYBACK
            CastService.running.set(true)
            service.pauseActiveAudioSourceOverrideForTest = { true }
            service.stopCast(trigger = "action_stop:main_ui", policyMode = CastService.DisconnectPolicyMode.MANUAL)
            assertFalse(CastService.localContinuityGuard.isMonitoringForTest())

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3000))
            assertEquals("Strict guards must never dispatch PLAY", 0, playCalls)
        } finally {
            serviceController.destroy()
            mediaSession.release()
        }
    }

    @Test
    fun continuityGuard_cancelsOnNewCastStart_andExpiresCleanlyWithoutPlayWhenPlaybackContinues() {
        val app = RuntimeEnvironment.getApplication()
        val mediaSession = MediaSession(app, "continuity-cancel-expire")
        try {
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PLAYING))
            val mc = MediaController(app, mediaSession.sessionToken)
            var currentState: Int? = PlaybackState.STATE_PLAYING
            var castRunning = false
            var playCalls = 0
            val guardTrackers = mutableListOf<NowPlayingTracker>()

            val guard = LocalPlaybackContinuityGuard(
                isCastRunning = { castRunning },
                trackerFactory = { appCtx, onSessionsChanged ->
                    NowPlayingTracker(
                        context = appCtx,
                        onUpdate = {},
                        onSessionsChanged = onSessionsChanged,
                        publishMetadata = false,
                        ignoreSameStateProgressUpdates = true,
                    ).apply {
                        activeSessionsProviderForTest = { listOf(mc) }
                        packageNameOverrideForTest = { "com.example.music" }
                        playbackStateOverrideForTest = { currentState }
                        sendTransportOverrideForTest = { _, action ->
                            if (action == MediaControlDispatchPolicy.ControlAction.PLAY) playCalls++
                        }
                        guardTrackers += this
                    }
                },
            )

            // 1) Normal smooth playback throughout entire 2500ms window -> zero PLAY & auto-cleanup
            guard.arm(app, targetPackage = "com.example.music", trigger = "action_stop:main_ui")
            assertTrue(guard.isMonitoringForTest())
            shadowOf(Looper.getMainLooper()).idleFor(
                Duration.ofMillis(LocalPlaybackContinuityGuard.DEFAULT_MONITOR_WINDOW_MS + 100L),
            )
            assertFalse(guard.isMonitoringForTest())
            assertEquals(0, playCalls)

            // 2) Early pause at T=0ms that self-recovers before minDispatchDelayMs -> zero PLAY
            currentState = PlaybackState.STATE_PAUSED
            guard.arm(app, targetPackage = "com.example.music", trigger = "action_stop:main_ui")
            assertEquals("Must wait minDispatchDelayMs before sending PLAY", 0, playCalls)
            currentState = PlaybackState.STATE_PLAYING
            guardTrackers.last().refreshControllersForTest(listOf(mc))
            shadowOf(Looper.getMainLooper()).idleFor(
                Duration.ofMillis(LocalPlaybackContinuityGuard.DEFAULT_MIN_DISPATCH_DELAY_MS + 50L),
            )
            assertEquals("Self-recovered playback before settle delay must not receive PLAY", 0, playCalls)

            // 3) New cast starts during window -> cancels immediately and never sends PLAY on later pause
            castRunning = true
            currentState = PlaybackState.STATE_PAUSED
            guardTrackers.last().refreshControllersForTest(listOf(mc))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            assertFalse(guard.isMonitoringForTest())
            assertEquals(0, playCalls)

            guard.cancel("test_done")
        } finally {
            mediaSession.release()
        }
    }

    @Test
    fun nowPlayingTracker_playPausedSession_onlyPlaysPausedOrStoppedAndUsesExplicitPlayFallback() {
        val app = RuntimeEnvironment.getApplication()
        val mediaSession = MediaSession(app, "explicit-play-tracker")
        try {
            mediaSession.setPlaybackState(buildPlaybackState(PlaybackState.STATE_PLAYING))
            val mc = MediaController(app, mediaSession.sessionToken)
            var currentState: Int? = PlaybackState.STATE_PLAYING
            val sentTransport = mutableListOf<MediaControlDispatchPolicy.ControlAction>()
            val sentButtons = mutableListOf<Int>()

            val tracker = NowPlayingTracker(context = app, onUpdate = {}, publishMetadata = false).apply {
                packageNameOverrideForTest = { "com.example.music" }
                playbackStateOverrideForTest = { currentState }
                isMedia3ServicePackageOverrideForTest = { false }
                sendTransportOverrideForTest = { _, action -> sentTransport += action }
                dispatchMediaButtonOverrideForTest = { _, keyCode ->
                    sentButtons += keyCode
                    true
                }
                refreshControllersForTest(listOf(mc))
            }

            // Already PLAYING -> returns false, dispatches nothing
            assertFalse(tracker.playPausedSession("com.example.music"))
            assertTrue(sentTransport.isEmpty())
            assertTrue(sentButtons.isEmpty())

            // Unknown/NONE state -> returns false, dispatches nothing
            currentState = PlaybackState.STATE_NONE
            assertFalse(tracker.playPausedSession("com.example.music"))
            assertTrue(sentTransport.isEmpty())

            // PAUSED -> sends explicit PLAY via transport, and if still PAUSED after 400ms sends KEYCODE_MEDIA_PLAY (never toggle)
            currentState = PlaybackState.STATE_PAUSED
            assertTrue(tracker.playPausedSession("com.example.music"))
            assertEquals(listOf(MediaControlDispatchPolicy.ControlAction.PLAY), sentTransport)
            assertTrue(sentButtons.isEmpty())

            shadowOf(Looper.getMainLooper()).idleFor(
                Duration.ofMillis(MediaControlDispatchPolicy.PLAY_PAUSE_FALLBACK_DELAY_MS + 50L),
            )
            assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PLAY), sentButtons)

            tracker.stop()
        } finally {
            mediaSession.release()
        }
    }
}
