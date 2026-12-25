package com.cozyting.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceRecoveryPolicyTest {

    @Test
    fun compatibilityMode_respectsCooldownAndMaxRetryBounds_andNeverLoopsInfinitely() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 2, cooldownMs = 15_000L)

        // 1st sustained silence at t=10_000ms -> triggers rebuild 1/2
        val d1 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 10_000L,
        )
        assertTrue("Expected TriggerAutoRebuild(1), got $d1", d1 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        d1 as SilenceRecoveryPolicy.Decision.TriggerAutoRebuild
        assertEquals(1, d1.attempt)
        assertEquals(2, d1.maxAttempts)
        assertEquals(SilenceRecoveryAction.AUTO_REBUILDING, d1.snapshot.action)
        assertTrue(d1.snapshot.rebuildInProgress)
        assertTrue(d1.snapshot.localMuteEnabled)

        // Concurrent tick while rebuild 1 is still in progress -> NoOp (no re-entry)
        val whileRunning = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 10_500L,
        )
        assertEquals(SilenceRecoveryPolicy.Decision.NoOp, whileRunning)

        // Finish rebuild 1 at t=10_200ms
        val afterFinish1 = policy.onRebuildFinished(succeeded = true, keepLocalOutput = false, nowMs = 10_200L)
        assertFalse(afterFinish1.rebuildInProgress)
        assertEquals(1, policy.attemptsUsed())

        // Still inside 15s cooldown at t=24_999ms -> CooldownActive
        val inCooldown = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 24_999L,
        )
        assertTrue("Expected CooldownActive, got $inCooldown", inCooldown is SilenceRecoveryPolicy.Decision.CooldownActive)
        assertEquals(201L, (inCooldown as SilenceRecoveryPolicy.Decision.CooldownActive).remainingMs)

        // Cooldown elapsed at t=25_200ms -> triggers rebuild 2/2
        val d2 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 25_200L,
        )
        assertTrue("Expected TriggerAutoRebuild(2), got $d2", d2 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        assertEquals(2, (d2 as SilenceRecoveryPolicy.Decision.TriggerAutoRebuild).attempt)
        policy.onRebuildFinished(succeeded = true, keepLocalOutput = false, nowMs = 25_400L)

        // Silence continues past rebuild 2 -> Exhausted, surfaces DISABLE_LOCAL_MUTE
        val dExhausted = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 50_000L,
        )
        assertTrue("Expected Exhausted, got $dExhausted", dExhausted is SilenceRecoveryPolicy.Decision.Exhausted)
        dExhausted as SilenceRecoveryPolicy.Decision.Exhausted
        assertEquals(SilenceRecoveryAction.DISABLE_LOCAL_MUTE, dExhausted.snapshot.action)
        assertEquals(2, dExhausted.snapshot.autoRebuildAttempts)

        // Simulate 10 more minutes of continuous silence -> NEVER triggers another rebuild or duplicate Exhausted
        var extraRebuilds = 0
        for (sec in 51..650) {
            val d = policy.onSustainedSilence(
                engineMode = CaptureEngineMode.STANDARD,
                phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
                hasPositivePlaybackEvidence = true,
                keepLocalOutput = false,
                nowMs = sec * 1_000L,
            )
            if (d is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild) extraRebuilds++
            assertEquals(SilenceRecoveryPolicy.Decision.NoOp, d)
        }
        assertEquals(0, extraRebuilds)
        assertEquals(2, policy.attemptsUsed())
    }

    @Test
    fun compatibilityMode_whenLocalMuteAlreadyOff_exhaustedSuggestsReconnect() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 1, cooldownMs = 15_000L)

        val d1 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = true,
            nowMs = 10_000L,
        )
        assertTrue(d1 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        policy.onRebuildFinished(succeeded = true, keepLocalOutput = true, nowMs = 10_200L)

        val exhausted = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = true,
            nowMs = 30_000L,
        )
        assertTrue(exhausted is SilenceRecoveryPolicy.Decision.Exhausted)
        assertEquals(
            SilenceRecoveryAction.RECONNECT_CAST,
            (exhausted as SilenceRecoveryPolicy.Decision.Exhausted).snapshot.action,
        )
        assertFalse(exhausted.snapshot.localMuteEnabled)
    }

    @Test
    fun compatibilityMode_suppressesRebuildWhenNoPlaybackEvidence() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 2, cooldownMs = 15_000L)

        val startupNoEvidence = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_STARTUP_SILENT,
            hasPositivePlaybackEvidence = false,
            keepLocalOutput = false,
            nowMs = 10_000L,
        )
        assertEquals(SilenceRecoveryPolicy.Decision.NoOp, startupNoEvidence)

        val midNoEvidence = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = false,
            keepLocalOutput = false,
            nowMs = 30_000L,
        )
        assertEquals(SilenceRecoveryPolicy.Decision.NoOp, midNoEvidence)
        assertEquals(0, policy.attemptsUsed())
        assertFalse(policy.snapshot().active)
    }

    @Test
    fun nonZeroPeakRecovery_resetsActiveRecoveryStateAndReportsElapsedTime() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 2, cooldownMs = 15_000L)

        val d1 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 20_000L,
        )
        assertTrue(d1 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        policy.onRebuildFinished(succeeded = true, keepLocalOutput = false, nowMs = 20_300L)
        assertTrue(policy.isAwaitingAudibleVerification())
        assertTrue(policy.snapshot().active)

        // Zero peak does nothing
        assertNull(policy.onAudiblePcm(0, nowMs = 20_800L))
        assertTrue(policy.isAwaitingAudibleVerification())

        // Non-zero PCM resumes -> clears banner & verification state
        val recovered = policy.onAudiblePcm(8192, nowMs = 21_100L)
        assertNotNull(recovered)
        assertTrue(recovered!!.resumedAfterRebuild)
        assertEquals(1, recovered.attempt)
        assertEquals(800L, recovered.elapsedSinceRebuildMs)
        assertFalse(recovered.snapshot.active)
        assertEquals(SilenceRecoveryAction.NONE, recovered.snapshot.action)
        assertFalse(policy.isAwaitingAudibleVerification())

        // Subsequent audible peaks do not emit duplicate recovery results
        assertNull(policy.onAudiblePcm(12000, nowMs = 21_500L))

        // Session cap still bounds total rebuilds (only 1 attempt remains even after flicker)
        val d2 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 40_000L,
        )
        assertTrue(d2 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        assertEquals(2, (d2 as SilenceRecoveryPolicy.Decision.TriggerAutoRebuild).attempt)
        policy.onRebuildFinished(succeeded = true, keepLocalOutput = false, nowMs = 40_200L)

        // Reset clears quota for new session / manual mute disable
        policy.reset()
        assertEquals(0, policy.attemptsUsed())
        assertFalse(policy.snapshot().active)
        assertFalse(policy.isAwaitingAudibleVerification())
    }

    @Test
    fun seamlessMode_surfacesCompatibilityFallbackWithoutAutoRebuild() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 2, cooldownMs = 15_000L)

        // Startup peak=0 on Flyme 10.5 -> immediately offers Switch to Compatibility Mode
        val dStartup = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.WIRELESS_DEBUG,
            phase = SilenceRecoveryPolicy.PHASE_STARTUP_SILENT,
            hasPositivePlaybackEvidence = false,
            keepLocalOutput = false,
            nowMs = 10_000L,
        )
        assertTrue("Expected ShowFallbackOnly, got $dStartup", dStartup is SilenceRecoveryPolicy.Decision.ShowFallbackOnly)
        val snap = (dStartup as SilenceRecoveryPolicy.Decision.ShowFallbackOnly).snapshot
        assertTrue(snap.active)
        assertEquals(CaptureEngineMode.WIRELESS_DEBUG, snap.engineMode)
        assertEquals(SilenceRecoveryAction.SWITCH_TO_COMPATIBILITY_MODE, snap.action)
        assertEquals(0, policy.attemptsUsed())

        // Duplicate tick while fallback is already shown -> NoOp
        assertEquals(
            SilenceRecoveryPolicy.Decision.NoOp,
            policy.onSustainedSilence(
                engineMode = CaptureEngineMode.WIRELESS_DEBUG,
                phase = SilenceRecoveryPolicy.PHASE_STARTUP_SILENT,
                hasPositivePlaybackEvidence = true,
                keepLocalOutput = false,
                nowMs = 11_000L,
            ),
        )

        // Audible PCM clears fallback banner
        val cleared = policy.onAudiblePcm(4096, nowMs = 12_000L)
        assertNotNull(cleared)
        assertFalse(cleared!!.resumedAfterRebuild)
        assertFalse(cleared.snapshot.active)
        assertEquals(SilenceRecoveryAction.NONE, cleared.snapshot.action)

        // Mid-stream silence in Seamless mode WITHOUT playback evidence -> suppressed (user paused music)
        assertEquals(
            SilenceRecoveryPolicy.Decision.NoOp,
            policy.onSustainedSilence(
                engineMode = CaptureEngineMode.WIRELESS_DEBUG,
                phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
                hasPositivePlaybackEvidence = false,
                keepLocalOutput = false,
                nowMs = 30_000L,
            ),
        )

        // Mid-stream silence in Seamless mode WITH playback evidence -> offers Compatibility fallback
        val dMid = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.WIRELESS_DEBUG,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 31_000L,
        )
        assertTrue(dMid is SilenceRecoveryPolicy.Decision.ShowFallbackOnly)
        assertEquals(
            SilenceRecoveryAction.SWITCH_TO_COMPATIBILITY_MODE,
            (dMid as SilenceRecoveryPolicy.Decision.ShowFallbackOnly).snapshot.action,
        )
    }

    @Test
    fun finalRebuildFailure_immediatelyTransitionsToExhaustedAction() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 2, cooldownMs = 15_000L)

        policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 10_000L,
        )
        policy.onRebuildFinished(succeeded = false, keepLocalOutput = false, nowMs = 10_100L)

        policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 26_000L,
        )
        val afterSecondFail = policy.onRebuildFinished(succeeded = false, keepLocalOutput = false, nowMs = 26_100L)

        assertTrue(afterSecondFail.active)
        assertFalse(afterSecondFail.rebuildInProgress)
        assertEquals(SilenceRecoveryAction.DISABLE_LOCAL_MUTE, afterSecondFail.action)
    }

    @Test
    fun autoRebuilding_clearsWhenPlaybackPausedOrInactive_andPreservesUsedAttempts() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 2, cooldownMs = 15_000L)

        val d1 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 10_000L,
        )
        assertTrue(d1 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        policy.onRebuildFinished(succeeded = true, keepLocalOutput = false, nowMs = 10_200L)
        assertTrue(policy.snapshot().active)
        assertEquals(SilenceRecoveryAction.AUTO_REBUILDING, policy.snapshot().action)
        assertFalse(policy.snapshot().rebuildInProgress)

        // Music paused / CastService paused -> clears spinner without resetting used attempts
        val cleared = policy.onPlaybackPausedOrInactive()
        assertNotNull(cleared)
        assertFalse(cleared!!.active)
        assertEquals(SilenceRecoveryAction.NONE, cleared.action)
        assertFalse(policy.isAwaitingAudibleVerification())
        assertEquals(1, policy.attemptsUsed())
        assertNull("Repeated pause signal must be idempotent", policy.onPlaybackPausedOrInactive())

        // After cooldown, playback resumes silently -> attempt 2/2 triggers; then no-evidence tick clears spinner
        val d2 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 26_000L,
        )
        assertTrue(d2 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        assertEquals(2, (d2 as SilenceRecoveryPolicy.Decision.TriggerAutoRebuild).attempt)
        policy.onRebuildFinished(succeeded = true, keepLocalOutput = false, nowMs = 26_200L)

        val clearedByDecision = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = false,
            keepLocalOutput = false,
            nowMs = 27_000L,
        )
        assertTrue("Expected Decision.Cleared, got $clearedByDecision", clearedByDecision is SilenceRecoveryPolicy.Decision.Cleared)
        assertFalse(policy.snapshot().active)
        assertEquals(SilenceRecoveryAction.NONE, policy.snapshot().action)
        assertEquals(2, policy.attemptsUsed())
    }

    @Test
    fun autoRebuildAbortedEarly_rollsBackQuotaAndClearsAutoRebuilding() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 2, cooldownMs = 15_000L)

        val d1 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 10_000L,
        )
        assertTrue(d1 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        assertTrue(policy.isRebuildInProgress())
        assertEquals(1, policy.attemptsUsed())

        // Aborted before execution (e.g. paused in between scheduling and lock acquisition)
        val aborted = policy.onRebuildAborted()
        assertFalse(aborted.active)
        assertEquals(SilenceRecoveryAction.NONE, aborted.action)
        assertFalse(policy.isRebuildInProgress())
        assertFalse(policy.isAwaitingAudibleVerification())
        assertEquals(0, policy.attemptsUsed())

        // Next sustained silence immediately gets full attempt 1 without spurious cooldown
        val retry1 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 11_000L,
        )
        assertTrue(retry1 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        assertEquals(1, (retry1 as SilenceRecoveryPolicy.Decision.TriggerAutoRebuild).attempt)
        policy.onRebuildFinished(succeeded = true, keepLocalOutput = false, nowMs = 11_200L)

        // Start attempt 2 at t=27_000, abort it, verify attempt 2 can still run at t=27_500 (since t1 finished at 11_200)
        val d2 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 27_000L,
        )
        assertTrue(d2 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        assertEquals(2, (d2 as SilenceRecoveryPolicy.Decision.TriggerAutoRebuild).attempt)
        policy.onRebuildAborted()
        assertEquals(1, policy.attemptsUsed())
        assertFalse(policy.snapshot().active)

        val retry2 = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 27_500L,
        )
        assertTrue("Aborted attempt 2 must not impose new cooldown, got $retry2", retry2 is SilenceRecoveryPolicy.Decision.TriggerAutoRebuild)
        assertEquals(2, (retry2 as SilenceRecoveryPolicy.Decision.TriggerAutoRebuild).attempt)
    }

    @Test
    fun manualRebuildFailed_surfacesReconnectCastAndExhaustsAutoRebuilds() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 2, cooldownMs = 15_000L)

        val failedSnap = policy.onManualRebuildFailed(keepLocalOutput = true)
        assertTrue(failedSnap.active)
        assertFalse(failedSnap.rebuildInProgress)
        assertFalse(failedSnap.localMuteEnabled)
        assertEquals(SilenceRecoveryAction.RECONNECT_CAST, failedSnap.action)
        assertEquals(2, policy.attemptsUsed())

        // Subsequent sustained silence does not restart AUTO_REBUILDING on a dead capture
        val next = policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = true,
            nowMs = 60_000L,
        )
        assertEquals(SilenceRecoveryPolicy.Decision.NoOp, next)
        assertEquals(SilenceRecoveryAction.RECONNECT_CAST, policy.snapshot().action)
    }

    @Test
    fun secondRebuildFastAudibleResume_beforeFinishCallback_usesLatestRebuildTimestamp() {
        val policy = SilenceRecoveryPolicy(maxAutoRebuilds = 2, cooldownMs = 15_000L)

        policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 10_000L,
        )
        policy.onRebuildFinished(succeeded = true, keepLocalOutput = false, nowMs = 10_200L)

        policy.onSustainedSilence(
            engineMode = CaptureEngineMode.STANDARD,
            phase = SilenceRecoveryPolicy.PHASE_MID_STREAM_DROP,
            hasPositivePlaybackEvidence = true,
            keepLocalOutput = false,
            nowMs = 26_000L,
        )
        // New capture thread reports non-zero peak before onRebuildFinished(2) runs
        val resumed = policy.onAudiblePcm(peak = 12_000, nowMs = 26_400L)
        assertNotNull(resumed)
        assertTrue(resumed!!.resumedAfterRebuild)
        assertEquals(2, resumed.attempt)
        assertEquals(400L, resumed.elapsedSinceRebuildMs)
    }
}
