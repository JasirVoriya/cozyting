package com.cozyting.app

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.cast.CastStopDiagnostics
import com.cozyting.app.ui.AppLocaleManager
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
class CastServiceSilenceAndCounterTest {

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

    @Test
    fun sessionCountersResetOnStopAndOnNewStart() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        CastService.running.set(true)
        CastService.source = "app"
        service.pushed = 512L
        service.dropped = 7L
        service.statsTick = 25
        service.noAudioHintPosted = true
        service.recordCapturedPcmPeak(3000)
        CastService.silenceHintMessage = "stale hint"
        assertTrue(service.silenceTracker.everHadAudiblePcm)

        // Stop must reset all counters and silence state
        service.stopCast(CastStopDiagnostics.actionStopTriggerLabel(CastService.STOP_SOURCE_MAIN_UI))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0L, service.pushed)
        assertEquals(0L, service.dropped)
        assertEquals(0, service.statsTick)
        assertFalse(service.noAudioHintPosted)
        assertFalse(service.silenceTracker.everHadAudiblePcm)
        assertEquals(CastService.SilenceHint.NONE, service.silenceTracker.activeHint)
        assertEquals("", CastService.silenceHintMessage)

        // Dirty counters again before a new start; start path must also reset them
        service.pushed = 99L
        service.dropped = 2L
        service.statsTick = 11
        service.noAudioHintPosted = true
        service.recordCapturedPcmPeak(1200)
        CastService.silenceHintMessage = "leftover"

        val startIntent = Intent(service, CastService::class.java)
            .setAction(CastService.ACTION_START)
            .putExtra(CastService.EXTRA_SOURCE, "app")
            .putExtra(CastService.EXTRA_CAPTURE_ENGINE, CaptureEngineMode.STANDARD.id)
            .putExtra(CastService.EXTRA_IPS, "192.0.2.10")
        // No target package selected -> enters start, resets counters, then aborts cleanly before native JNI
        service.onStartCommand(startIntent, 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0L, service.pushed)
        assertEquals(0L, service.dropped)
        assertEquals(0, service.statsTick)
        assertFalse(service.noAudioHintPosted)
        assertFalse(service.silenceTracker.everHadAudiblePcm)
        assertEquals("", CastService.silenceHintMessage)

        controller.destroy()
    }

    @Test
    fun startupContinuousPeakZero_triggersOneShotDiagAndHintDespiteNonZeroPushed_andAutoClearsOnAudiblePcm() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        CastService.running.set(true)
        CastService.source = "app"
        CastService.paused = false
        CastService.activeEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        CastService.targetPackage = "com.example.music"
        CastService.targetLabel = "ExampleMusic"
        service.resetSessionCounters()
        // Simulate AAC encoding zero PCM frames: pushed > 0 while real PCM peak stays 0
        service.pushed = 480L

        for (i in 1 until CastService.SILENCE_THRESHOLD_TICKS) {
            service.recordCapturedPcmPeak(0)
            val res = service.evaluateSilenceTick(targetSessionPlaying = false, isMusicActiveOverride = false)
            assertNull("Tick $i should not emit snapshot yet", res.snapshotPhase)
            assertNull("Tick $i should not show hint yet", res.showHint)
            assertEquals("", CastService.silenceHintMessage)
            assertFalse(service.noAudioHintPosted)
        }

        // 10th consecutive silent tick -> one-shot startup snapshot + startup passive hint
        service.recordCapturedPcmPeak(0)
        val tick10 = service.evaluateSilenceTick(targetSessionPlaying = false, isMusicActiveOverride = false)
        shadowOf(Looper.getMainLooper()).idle()

        val expectedHint = AppLocaleManager.localizedContext(service)
            .getString(R.string.cast_hint_startup_silent)
        assertEquals("startup_silent", tick10.snapshotPhase)
        assertEquals(CastService.SilenceHint.STARTUP_SILENT, tick10.showHint)
        assertTrue(service.noAudioHintPosted)
        assertEquals(expectedHint, CastService.silenceHintMessage)

        val nm = shadowOf(service.getSystemService(NotificationManager::class.java))
        val notifWithHint = nm.allNotifications.lastOrNull()
        assertNotNull("Expected ongoing notification to be updated with passive silence hint", notifWithHint)
        assertEquals(expectedHint, notifWithHint!!.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())

        // Subsequent silent ticks must NOT spam snapshot or hint
        val tick11 = service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)
        assertNull(tick11.snapshotPhase)
        assertNull(tick11.showHint)

        // Audible PCM resumes -> auto-clear passive hint and restore normal notification text
        service.recordCapturedPcmPeak(2048)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(service.silenceTracker.everHadAudiblePcm)
        assertEquals(CastService.SilenceHint.NONE, service.silenceTracker.activeHint)
        assertEquals("", CastService.silenceHintMessage)

        val notifCleared = nm.allNotifications.lastOrNull()
        assertNotNull(notifCleared)
        val clearedText = notifCleared!!.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        assertFalse("Notification should no longer display silence hint after peak > 0", clearedText.contains(expectedHint))

        controller.destroy()
    }

    @Test
    fun midStreamDropToZero_suppressedWithoutPlaybackEvidence_andTriggeredWhenEvidencePositive() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        CastService.running.set(true)
        CastService.source = "app"
        CastService.paused = false
        CastService.targetPackage = "com.example.music"
        service.resetSessionCounters()

        // Establish audible PCM baseline
        service.recordCapturedPcmPeak(4096)
        val audibleTick = service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)
        assertNull(audibleTick.snapshotPhase)
        assertNull(audibleTick.showHint)
        assertTrue(service.silenceTracker.everHadAudiblePcm)

        // Drop to zero WITHOUT positive playback evidence (e.g. user paused in music app)
        for (i in 1 until CastService.SILENCE_THRESHOLD_TICKS) {
            service.recordCapturedPcmPeak(0)
            val res = service.evaluateSilenceTick(targetSessionPlaying = false, isMusicActiveOverride = false)
            assertNull(res.snapshotPhase)
            assertNull(res.showHint)
        }

        // 10th silent tick without playback evidence -> one-shot diag snapshot fires, but user hint is suppressed
        val tick10 = service.evaluateSilenceTick(targetSessionPlaying = false, isMusicActiveOverride = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("mid_stream_drop", tick10.snapshotPhase)
        assertNull("Mid-stream hint must be suppressed without positive playback evidence", tick10.showHint)
        assertEquals("", CastService.silenceHintMessage)
        assertFalse(service.noAudioHintPosted)

        // Tick 11 still no evidence -> no duplicate snapshot, still suppressed
        val tick11 = service.evaluateSilenceTick(targetSessionPlaying = false, isMusicActiveOverride = false)
        assertNull(tick11.snapshotPhase)
        assertNull(tick11.showHint)
        assertEquals("", CastService.silenceHintMessage)

        // Tick 12: positive playback evidence appears (isMusicActive=true) while still peak=0 -> hint shows!
        val tick12 = service.evaluateSilenceTick(targetSessionPlaying = false, isMusicActiveOverride = true)
        shadowOf(Looper.getMainLooper()).idle()
        val expectedMidHint = AppLocaleManager.localizedContext(service)
            .getString(R.string.cast_hint_midstream_silent)
        assertNull("Diagnostic snapshot must remain one-shot", tick12.snapshotPhase)
        assertEquals(CastService.SilenceHint.MID_STREAM_SILENT, tick12.showHint)
        assertEquals(expectedMidHint, CastService.silenceHintMessage)
        assertTrue(service.noAudioHintPosted)

        // Audible PCM returns -> hint auto-clears
        service.recordCapturedPcmPeak(1024)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("", CastService.silenceHintMessage)
        assertEquals(CastService.SilenceHint.NONE, service.silenceTracker.activeHint)

        controller.destroy()
    }

    @Test
    fun midStreamDropToZero_triggersWithTargetSessionPlayingEvidenceAlone() {
        val tracker = CastService.CaptureSilenceTracker(thresholdTicks = 3)
        tracker.onPcmPeak(500)
        tracker.onStatsTick(isAppSource = true, isPaused = false) {
            CastService.PlaybackEvidence(targetSessionPlaying = true, isMusicActive = false)
        }

        // 3 consecutive silent ticks with targetSessionPlaying=true, isMusicActive=false
        tracker.onStatsTick(isAppSource = true, isPaused = false) {
            CastService.PlaybackEvidence(targetSessionPlaying = true, isMusicActive = false)
        }
        tracker.onStatsTick(isAppSource = true, isPaused = false) {
            CastService.PlaybackEvidence(targetSessionPlaying = true, isMusicActive = false)
        }
        val res = tracker.onStatsTick(isAppSource = true, isPaused = false) {
            CastService.PlaybackEvidence(targetSessionPlaying = true, isMusicActive = false)
        }
        assertEquals("mid_stream_drop", res.snapshotPhase)
        assertEquals(CastService.SilenceHint.MID_STREAM_SILENT, res.showHint)

        assertTrue("peak > 0 should clear active mid-stream hint", tracker.onPcmPeak(1))
        assertEquals(CastService.SilenceHint.NONE, tracker.activeHint)
    }

    @Test
    fun pausedOrSilentSource_doesNotTriggerSilenceSnapshotOrHint() {
        val tracker = CastService.CaptureSilenceTracker(thresholdTicks = 3)
        for (i in 0 until 5) {
            val pausedRes = tracker.onStatsTick(isAppSource = true, isPaused = true) {
                CastService.PlaybackEvidence(targetSessionPlaying = true, isMusicActive = true)
            }
            assertNull(pausedRes.snapshotPhase)
            assertNull(pausedRes.showHint)

            val silentSourceRes = tracker.onStatsTick(isAppSource = false, isPaused = false) {
                CastService.PlaybackEvidence(targetSessionPlaying = true, isMusicActive = true)
            }
            assertNull(silentSourceRes.snapshotPhase)
            assertNull(silentSourceRes.showHint)
        }
    }

    @Test
    fun peakZeroDiagSnapshot_formatsReadOnlyStateSafely() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.player"
        val line = service.buildPeakZeroDiagSnapshot(
            phase = "mid_stream_drop",
            evidence = CastService.PlaybackEvidence(targetSessionPlaying = true, isMusicActive = false),
        )

        assertTrue(line.startsWith("PEAK_ZERO_DIAG "))
        assertTrue(line.contains("phase=mid_stream_drop"))
        assertTrue(line.contains("engine=standard"))
        assertTrue(line.contains("scope=single_app"))
        assertTrue(line.contains("target=com.example.player"))
        assertTrue(line.contains("targetSessionPlaying=true"))
        assertTrue(line.contains("isMusicActive=false"))
        assertTrue(line.contains("audioMode="))
        assertTrue(line.contains("musicVol="))
        assertTrue(line.contains("activePlaybacks="))

        controller.destroy()
    }
}
