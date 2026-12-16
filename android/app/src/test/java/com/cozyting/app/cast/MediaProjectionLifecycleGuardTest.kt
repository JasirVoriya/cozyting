package com.cozyting.app.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaProjectionLifecycleGuardTest {

    @Test
    fun externalRevocation_whileRunning_isHandledOnce() {
        val guard = MediaProjectionLifecycleGuard()
        val token = guard.registerProjection()

        assertEquals(
            MediaProjectionLifecycleGuard.StopCallbackDecision.HandleExternalRevocation,
            guard.onProjectionCallbackStop(token = token, isSessionRunning = true),
        )
        assertEquals(
            MediaProjectionLifecycleGuard.StopCallbackDecision.Ignore(
                MediaProjectionLifecycleGuard.IgnoreReason.STALE_OR_ALREADY_HANDLED,
            ),
            guard.onProjectionCallbackStop(token = token, isSessionRunning = true),
        )
    }

    @Test
    fun intentionalStop_ignoresProjectionOnStopRegardlessOfRunningFlag() {
        val guard = MediaProjectionLifecycleGuard()
        val token = guard.registerProjection()

        guard.beginIntentionalStop()

        assertEquals(
            MediaProjectionLifecycleGuard.StopCallbackDecision.Ignore(
                MediaProjectionLifecycleGuard.IgnoreReason.INTENTIONAL_STOP,
            ),
            guard.onProjectionCallbackStop(token = token, isSessionRunning = false),
        )
        assertEquals(
            MediaProjectionLifecycleGuard.StopCallbackDecision.Ignore(
                MediaProjectionLifecycleGuard.IgnoreReason.INTENTIONAL_STOP,
            ),
            guard.onProjectionCallbackStop(token = token, isSessionRunning = true),
        )
    }

    @Test
    fun alreadyStoppedSession_ignoresProjectionOnStopEvenBeforeBeginIntentionalStop() {
        val guard = MediaProjectionLifecycleGuard()
        val token = guard.registerProjection()

        assertEquals(
            MediaProjectionLifecycleGuard.StopCallbackDecision.Ignore(
                MediaProjectionLifecycleGuard.IgnoreReason.SESSION_NOT_RUNNING,
            ),
            guard.onProjectionCallbackStop(token = token, isSessionRunning = false),
        )
    }

    @Test
    fun staleCallbackFromPreviousSession_cannotRevokeNewSession() {
        val guard = MediaProjectionLifecycleGuard()
        val session1Token = guard.registerProjection()
        guard.beginIntentionalStop()

        val session2Token = guard.registerProjection()
        assertEquals(
            MediaProjectionLifecycleGuard.StopCallbackDecision.Ignore(
                MediaProjectionLifecycleGuard.IgnoreReason.STALE_OR_ALREADY_HANDLED,
            ),
            guard.onProjectionCallbackStop(token = session1Token, isSessionRunning = true),
        )
        assertEquals(
            MediaProjectionLifecycleGuard.StopCallbackDecision.HandleExternalRevocation,
            guard.onProjectionCallbackStop(token = session2Token, isSessionRunning = true),
        )
    }

    @Test
    fun resetAndInvalidTokens_areIgnored() {
        val guard = MediaProjectionLifecycleGuard()
        assertEquals(
            MediaProjectionLifecycleGuard.StopCallbackDecision.Ignore(
                MediaProjectionLifecycleGuard.IgnoreReason.STALE_OR_ALREADY_HANDLED,
            ),
            guard.onProjectionCallbackStop(token = 0L, isSessionRunning = true),
        )

        val token = guard.registerProjection()
        guard.reset()
        assertEquals(
            MediaProjectionLifecycleGuard.StopCallbackDecision.Ignore(
                MediaProjectionLifecycleGuard.IgnoreReason.STALE_OR_ALREADY_HANDLED,
            ),
            guard.onProjectionCallbackStop(token = token, isSessionRunning = true),
        )
    }

    @Test
    fun stopDiagnostics_normalizesSourcesAndFormatsExplicitTriggers() {
        assertEquals("main_ui", CastStopDiagnostics.normalizeActionStopSource("main_ui"))
        assertEquals("quick_panel", CastStopDiagnostics.normalizeActionStopSource(" quick_panel "))
        assertEquals("notification", CastStopDiagnostics.normalizeActionStopSource("notification"))
        assertEquals("automation", CastStopDiagnostics.normalizeActionStopSource("automation"))
        assertEquals("unspecified", CastStopDiagnostics.normalizeActionStopSource(null))
        assertEquals("unspecified", CastStopDiagnostics.normalizeActionStopSource(""))
        assertEquals("unspecified", CastStopDiagnostics.normalizeActionStopSource("untrusted\ninjected"))

        val stopEvent = CastStopDiagnostics.actionStopEvent("notification", running = true)
        assertTrue(stopEvent.contains("trigger=action_stop"))
        assertTrue(stopEvent.contains("source=notification"))
        assertTrue(stopEvent.contains("running=true"))
        assertEquals("action_stop:quick_panel", CastStopDiagnostics.actionStopTriggerLabel("quick_panel"))
        assertTrue(CastStopDiagnostics.onDestroyActiveEvent().contains("trigger=on_destroy"))
        assertTrue(CastStopDiagnostics.externalRevocationEvent().contains("trigger=media_projection_revoked"))
        assertTrue(CastStopDiagnostics.stopCleanupEvent("on_destroy").contains("trigger=on_destroy"))
    }
}
