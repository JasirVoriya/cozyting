package com.cozyting.app

import android.app.NotificationManager
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Looper
import android.view.KeyEvent
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.cast.ActiveMediaSessionSelector
import com.cozyting.app.cast.CastNotificationFormatter
import com.cozyting.app.cast.MediaControlDispatchPolicy
import com.cozyting.app.cast.NowPlayingTracker
import com.cozyting.app.compat.OemKeepAliveHelper
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CastServiceStateTest {

    @Before
    fun setUp() {
        resetCastServiceStatics()
    }

    @After
    fun tearDown() {
        resetCastServiceStatics()
    }

    private fun resetCastServiceStatics() {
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
        CastService.targetChangeListener = null
        CastService.clearActiveReceiverIps()
        CastService.clearRecentEventsForTest()
    }

    private fun externalTakeoverStatsJson(epoch: Long = 1L, paused: Boolean = true): String =
        """
        {
          "uptime_ms": 12000,
          "aus_sent": 500,
          "timeline_corrections": 0,
          "time_offset_us": 1700000000,
          "playback_delay_us": 400000,
          "paused": $paused,
          "pause_reason": ${if (paused) "\"external_takeover\"" else "null"},
          "external_takeover_paused": $paused,
          "external_takeover_epoch": $epoch,
          "receivers": [
            {
              "ip": "192.0.2.10",
              "phase": "taken_over",
              "ui_state": "error",
              "display_latency_ms": null,
              "external_takeover": true,
              "takeover_reason": "notify:seize=2",
              "error": null
            }
          ]
        }
        """.trimIndent()

    @Test
    fun externalTakeoverPaused_syncsCastPausedAndDispatchesPauseOnce_withReentrancyGuardAndResumeReset() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        CastService.running.set(true)
        CastService.source = "app"
        CastService.paused = false
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.music"
        CastService.targetLabel = "ExampleMusic"
        service.resetSessionCounters()

        val pausedPackages = mutableListOf<String>()
        var listenerNotifications = 0
        service.pauseActiveAudioSourceOverrideForTest = { pkg ->
            pausedPackages += pkg
            true
        }
        CastService.targetChangeListener = { listenerNotifications++ }

        val takeoverEpoch1 = externalTakeoverStatsJson(epoch = 1L, paused = true)
        CastService.lastStats = takeoverEpoch1

        // 1) First poll observing external takeover -> pauses cast and sends ONE pause to active source
        assertTrue(service.syncExternalTakeoverPauseFromStats(takeoverEpoch1))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(CastService.paused)
        assertEquals(listOf("com.example.music"), pausedPackages)
        assertEquals(1, listenerNotifications)

        val nm = shadowOf(service.getSystemService(NotificationManager::class.java))
        assertNotNull("Expected notification updated to paused state", nm.allNotifications.lastOrNull())

        // 2) Repeated 1Hz polls for same takeover episode must be strictly blocked (no re-entrancy / toggle)
        assertFalse(service.syncExternalTakeoverPauseFromStats(takeoverEpoch1))
        assertFalse(service.syncExternalTakeoverPauseFromStats(takeoverEpoch1))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, pausedPackages.size)

        // 3) User resumes manually; stale in-flight stats from epoch 1 must NOT re-pause
        service.externalTakeoverPauseGuard.onManualResumeOrReconnect()
        CastService.paused = false
        assertFalse(service.syncExternalTakeoverPauseFromStats(takeoverEpoch1))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(CastService.paused)
        assertEquals(1, pausedPackages.size)

        // Core reports normal streaming again (paused=false, external_takeover_paused=false)
        val resumedJson = """{"paused":false,"pause_reason":null,"external_takeover_paused":false,"external_takeover_epoch":1,"receivers":[{"ip":"192.0.2.10","phase":"streaming","ui_state":"streaming","external_takeover":false}]}"""
        assertFalse(service.syncExternalTakeoverPauseFromStats(resumedJson))

        // 4) A brand-new takeover episode (epoch 2) triggers pause sync again cleanly (once)
        val takeoverEpoch2 = externalTakeoverStatsJson(epoch = 2L, paused = true)
        assertTrue(service.syncExternalTakeoverPauseFromStats(takeoverEpoch2))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(CastService.paused)
        assertEquals(listOf("com.example.music", "com.example.music"), pausedPackages)

        // Repeated poll of epoch 2 stays latched
        assertFalse(service.syncExternalTakeoverPauseFromStats(takeoverEpoch2))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, pausedPackages.size)

        controller.destroy()
    }

    @Test
    fun userPauseAndNoMediaSession_doNotTriggerTakeoverOrCrash() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        CastService.running.set(true)
        CastService.source = "app"
        CastService.paused = false
        CastService.targetPackage = "com.example.music"
        service.resetSessionCounters()

        // 1) User-initiated pause must NOT trigger external-takeover pause sync
        val userPausedJson = """{"paused":true,"pause_reason":"user","external_takeover_paused":false,"external_takeover_epoch":0,"receivers":[]}"""
        var pauseCalls = 0
        service.pauseActiveAudioSourceOverrideForTest = {
            pauseCalls++
            true
        }
        assertFalse(service.syncExternalTakeoverPauseFromStats(userPausedJson))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(CastService.paused)
        assertEquals(0, pauseCalls)

        // 2) Real external takeover with NO active MediaSession / no tracker -> safely pauses cast and no-ops media control
        service.pauseActiveAudioSourceOverrideForTest = null
        service.setSessionTrackerForTest(null)
        assertTrue(service.syncExternalTakeoverPauseFromStats(externalTakeoverStatsJson(epoch = 1L, paused = true)))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(CastService.paused)

        controller.destroy()
    }

    @Test
    fun nowPlayingTrackerPauseActiveSession_supportsMedia3AndRegularPlayersAndNeverDispatchesPlay() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        val mediaSession = MediaSession(service, "test-media3")
        try {
            val playingState = PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, 12000L, 1.0f)
                .setActions(PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY)
                .build()
            mediaSession.setPlaybackState(playingState)
            val mediaController = MediaController(service, mediaSession.sessionToken)

            // 1) Media3 MediaSessionService path -> dispatches explicit KEYCODE_MEDIA_PAUSE via media button
            var simulatedPkg = service.packageName
            var simulatedState: Int? = PlaybackState.STATE_PLAYING
            val trackerMedia3 = NowPlayingTracker(
                context = service,
                onUpdate = {},
                publishMetadata = false,
            )
            val sentButtons = mutableListOf<Int>()
            val sentTransport = mutableListOf<MediaControlDispatchPolicy.ControlAction>()
            trackerMedia3.packageNameOverrideForTest = { simulatedPkg }
            trackerMedia3.playbackStateOverrideForTest = { simulatedState }
            trackerMedia3.isMedia3ServicePackageOverrideForTest = { true }
            trackerMedia3.dispatchMediaButtonOverrideForTest = { _, keyCode ->
                sentButtons += keyCode
                true
            }
            trackerMedia3.sendTransportOverrideForTest = { _, action ->
                sentTransport += action
            }
            trackerMedia3.refreshControllersForTest(listOf(mediaController))

            // Verify selector rules directly
            val playingSnap = ActiveMediaSessionSelector.SessionSnapshot(
                tokenKey = "com.example.media3@1",
                packageName = "com.example.media3",
                isPlaying = true,
                lastBecamePlayingSeq = 5L,
                listOrderIndex = 0,
            )
            val pausedSnap = ActiveMediaSessionSelector.SessionSnapshot(
                tokenKey = "com.example.paused@2",
                packageName = "com.example.paused",
                isPlaying = false,
                lastBecamePlayingSeq = 10L,
                listOrderIndex = 0,
            )
            assertEquals(
                playingSnap,
                ActiveMediaSessionSelector.selectPlayingSessionToPause(
                    sessions = listOf(pausedSnap, playingSnap),
                    preferredPackage = "com.example.paused",
                    selfPackage = service.packageName,
                ),
            )
            assertNull(
                "Must return null when only paused sessions exist (never trigger play/resume)",
                ActiveMediaSessionSelector.selectPlayingSessionToPause(
                    sessions = listOf(pausedSnap),
                    preferredPackage = "com.example.paused",
                    selfPackage = service.packageName,
                ),
            )
            assertNull(
                "Must return null when no sessions exist",
                ActiveMediaSessionSelector.selectPlayingSessionToPause(
                    sessions = emptyList(),
                    preferredPackage = "com.example.music",
                    selfPackage = service.packageName,
                ),
            )

            // Verify NowPlayingTracker skips self-package sessions safely without sending PLAY
            assertFalse(trackerMedia3.pauseActiveSession("com.example.music"))
            assertTrue(sentButtons.isEmpty())
            assertTrue(sentTransport.isEmpty())

            // End-to-end CastService -> NowPlayingTracker.pauseActiveSession on Media3 session:
            // dispatches KEYCODE_MEDIA_PAUSE once and never PLAY/toggle
            simulatedPkg = "com.example.media3player"
            simulatedState = PlaybackState.STATE_PLAYING
            trackerMedia3.refreshControllersForTest(listOf(mediaController))
            CastService.running.set(true)
            CastService.source = "app"
            CastService.paused = false
            CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
            CastService.targetPackage = "com.example.media3player"
            service.resetSessionCounters()
            service.setSessionTrackerForTest(trackerMedia3)

            assertTrue(service.syncExternalTakeoverPauseFromStats(externalTakeoverStatsJson(epoch = 1L, paused = true)))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(CastService.paused)
            assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), sentButtons)
            assertTrue(sentTransport.isEmpty())

            // Re-poll same epoch -> strictly no duplicate dispatch
            assertFalse(service.syncExternalTakeoverPauseFromStats(externalTakeoverStatsJson(epoch = 1L, paused = true)))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, sentButtons.size)

            // Regular (non-Media3) session path -> dispatches transportControls.pause()
            sentButtons.clear()
            sentTransport.clear()
            trackerMedia3.isMedia3ServicePackageOverrideForTest = { false }
            assertTrue(trackerMedia3.pauseActiveSession("com.example.media3player"))
            assertEquals(listOf(MediaControlDispatchPolicy.ControlAction.PAUSE), sentTransport)
            assertTrue(sentButtons.isEmpty())

            // Already-paused MediaSession -> pauseActiveSession returns false and NEVER sends PLAY
            sentButtons.clear()
            sentTransport.clear()
            simulatedState = PlaybackState.STATE_PAUSED
            trackerMedia3.refreshControllersForTest(listOf(mediaController))
            assertFalse(trackerMedia3.pauseActiveSession("com.example.media3player"))
            assertTrue("Paused session must never receive PLAY/media button", sentButtons.isEmpty())
            assertTrue("Paused session must never receive PLAY transport", sentTransport.isEmpty())

            service.setSessionTrackerForTest(null)
            trackerMedia3.stop()
        } finally {
            mediaSession.release()
            controller.destroy()
        }
    }

    @Test
    fun externalTakeover_doesNotTriggerOemKeepAliveDisconnectHint_andFormatsPausedNotification() {
        val takeoverJson = externalTakeoverStatsJson(epoch = 1L, paused = true)
        assertNull(
            "External takeover pause must not trigger OEM background-kill keepalive hint",
            OemKeepAliveHelper.detectBackgroundDisconnectInStats(JSONObject(takeoverJson)),
        )

        val copy = CastNotificationFormatter.format(
            source = "app",
            scopeMode = CaptureScopeMode.SINGLE_APP,
            targetLabel = "ExampleMusic",
            targetPackage = "com.example.music",
            paused = true,
            statsJson = takeoverJson,
            deviceNamesByIp = mapOf("192.0.2.10" to "小爱音箱-0001"),
        )
        assertEquals("已暂停投送 · ExampleMusic", copy.title)
        assertTrue(
            "Single taken-over receiver when paused should show speaker name cleanly, got ${copy.collapsedText}",
            copy.collapsedText.contains("小爱音箱-0001") && !copy.collapsedText.contains("已断开"),
        )
    }
}
