package com.cozyting.app

import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import com.cozyting.app.cast.CastStopDiagnostics
import com.cozyting.app.ui.AppLocaleManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [CastServiceProjectionStopTest.ShadowTestMediaProjection::class])
class CastServiceProjectionStopTest {

    @Implements(MediaProjection::class)
    class ShadowTestMediaProjection {
        val events = mutableListOf<String>()
        var registeredCallback: MediaProjection.Callback? = null
        var registeredHandler: Handler? = null
        var simulateAsyncOnStopEvenAfterUnregister: Boolean = false
        private var lastCallbackForSimulatedAsyncStop: MediaProjection.Callback? = null

        @Implementation
        fun registerCallback(callback: MediaProjection.Callback, handler: Handler?) {
            events += "register"
            registeredCallback = callback
            registeredHandler = handler
            lastCallbackForSimulatedAsyncStop = callback
        }

        @Implementation
        fun unregisterCallback(callback: MediaProjection.Callback) {
            events += "unregister"
            if (registeredCallback === callback) {
                registeredCallback = null
            }
        }

        @Implementation
        fun stop() {
            events += "stop"
            val cb = registeredCallback ?: if (simulateAsyncOnStopEvenAfterUnregister) {
                lastCallbackForSimulatedAsyncStop
            } else {
                null
            }
            if (cb != null) {
                val h = registeredHandler
                if (h != null) {
                    h.post { cb.onStop() }
                } else {
                    cb.onStop()
                }
            }
        }
    }

    private fun newTestMediaProjection(): Pair<MediaProjection, ShadowTestMediaProjection> {
        val projection = ReflectionHelpers.callConstructor(MediaProjection::class.java)
        val shadow = Shadow.extract<ShadowTestMediaProjection>(projection)
        return projection to shadow
    }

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
        CastService.lastStats = ""
        CastService.lastEvent = "空闲"
        CastService.lastFailMessage = ""
        CastService.clearActiveReceiverIps()
        CastService.clearRecentEventsForTest()
    }

    @Test
    fun normalActionStop_unregistersCallbackBeforeProjectionStop_andNeverSetsFalseRevocation() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val (projection, shadowProj) = newTestMediaProjection()
        shadowProj.simulateAsyncOnStopEvenAfterUnregister = true

        CastService.running.set(true)
        service.registerProjectionCallback(projection)

        val stopIntent = Intent(service, CastService::class.java)
            .setAction(CastService.ACTION_STOP)
            .putExtra(CastService.EXTRA_STOP_SOURCE, CastService.STOP_SOURCE_MAIN_UI)
        service.onStartCommand(stopIntent, 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("register", "unregister", "stop"), shadowProj.events)
        assertFalse(CastService.running.get())
        assertEquals("", CastService.lastFailMessage)
        assertTrue(shadowOf(service).isStoppedBySelf)

        val events = CastService.recentEventsSnapshot()
        val triggerIdx = events.indexOfFirst {
            it.contains("trigger=action_stop") && it.contains("source=main_ui") && it.contains("running=true")
        }
        val cleanupIdx = events.indexOfFirst {
            it.contains("停止投送并清理资源[trigger=action_stop:main_ui]")
        }
        assertTrue("Expected ACTION_STOP trigger event, got: $events", triggerIdx >= 0)
        assertTrue("Expected stop cleanup event after trigger, got: $events", cleanupIdx > triggerIdx)
        assertFalse(
            "Normal stop must not log projection revocation, got: $events",
            events.any { it.contains(CastStopDiagnostics.TRIGGER_MEDIA_PROJECTION_REVOKED) },
        )

        controller.destroy()
    }

    @Test
    fun externalProjectionRevocation_setsRevokedMessageLogsTriggerAndStopsService() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val (projection, shadowProj) = newTestMediaProjection()

        CastService.running.set(true)
        val callback = service.registerProjectionCallback(projection)

        // System externally revokes MediaProjection while casting is active
        callback.onStop()
        shadowOf(Looper.getMainLooper()).idle()

        val expectedMsg = AppLocaleManager.localizedContext(service)
            .getString(R.string.cast_err_projection_revoked)
        assertFalse(CastService.running.get())
        assertEquals(expectedMsg, CastService.lastFailMessage)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals(listOf("register", "unregister", "stop"), shadowProj.events)

        val events = CastService.recentEventsSnapshot()
        val revokeIdx = events.indexOfFirst {
            it.contains("trigger=media_projection_revoked") && it.contains("MediaProjection")
        }
        val cleanupIdx = events.indexOfFirst {
            it.contains("停止投送并清理资源[trigger=media_projection_revoked]")
        }
        assertTrue("Expected revocation event, got: $events", revokeIdx >= 0)
        assertTrue("Expected cleanup event after revocation event, got: $events", cleanupIdx > revokeIdx)

        controller.destroy()
    }

    @Test
    fun onDestroyWhileRunning_logsOnDestroyTriggerAndDoesNotSetFalseRevocation() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val (projection, shadowProj) = newTestMediaProjection()
        shadowProj.simulateAsyncOnStopEvenAfterUnregister = true

        CastService.running.set(true)
        service.registerProjectionCallback(projection)

        controller.destroy()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("register", "unregister", "stop"), shadowProj.events)
        assertFalse(CastService.running.get())
        assertEquals("", CastService.lastFailMessage)

        val events = CastService.recentEventsSnapshot()
        val destroyIdx = events.indexOfFirst {
            it.contains("trigger=on_destroy") && it.contains("running=true")
        }
        val cleanupIdx = events.indexOfFirst {
            it.contains("停止投送并清理资源[trigger=on_destroy]")
        }
        assertTrue("Expected onDestroy trigger event, got: $events", destroyIdx >= 0)
        assertTrue("Expected cleanup event after onDestroy event, got: $events", cleanupIdx > destroyIdx)
        assertFalse(
            "onDestroy teardown must not log projection revocation, got: $events",
            events.any { it.contains(CastStopDiagnostics.TRIGGER_MEDIA_PROJECTION_REVOKED) },
        )
    }

    @Test
    fun actionStop_distinguishesQuickPanelNotificationAutomationAndUnspecifiedSources() {
        val cases = listOf(
            CastService.STOP_SOURCE_QUICK_PANEL to "quick_panel",
            CastService.STOP_SOURCE_NOTIFICATION to "notification",
            CastService.STOP_SOURCE_AUTOMATION to "automation",
            null to "unspecified",
        )
        for ((extraSource, expectedSource) in cases) {
            resetCastServiceStatics()
            val controller = Robolectric.buildService(CastService::class.java).create()
            val service = controller.get()
            CastService.running.set(true)

            val intent = Intent(service, CastService::class.java).setAction(CastService.ACTION_STOP)
            if (extraSource != null) {
                intent.putExtra(CastService.EXTRA_STOP_SOURCE, extraSource)
            }
            service.onStartCommand(intent, 0, 1)
            shadowOf(Looper.getMainLooper()).idle()

            val events = CastService.recentEventsSnapshot()
            assertTrue(
                "Expected source=$expectedSource in $events",
                events.any { it.contains("trigger=action_stop") && it.contains("source=$expectedSource") },
            )
            assertTrue(
                "Expected cleanup trigger=action_stop:$expectedSource in $events",
                events.any { it.contains("停止投送并清理资源[trigger=action_stop:$expectedSource]") },
            )
            assertEquals("", CastService.lastFailMessage)
            controller.destroy()
        }
    }

    @Test
    fun staleCallbackFromPreviousSession_doesNotRevokeNewSession() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        // Session 1
        val (proj1, _) = newTestMediaProjection()
        CastService.running.set(true)
        val cb1 = service.registerProjectionCallback(proj1)
        service.stopCast(CastStopDiagnostics.actionStopTriggerLabel(CastService.STOP_SOURCE_MAIN_UI))
        shadowOf(Looper.getMainLooper()).idle()

        // Session 2 starts before stale cb1.onStop() arrives
        val (proj2, _) = newTestMediaProjection()
        CastService.running.set(true)
        val cb2 = service.registerProjectionCallback(proj2)

        cb1.onStop()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Stale callback from session 1 must not stop session 2", CastService.running.get())
        assertEquals("", CastService.lastFailMessage)

        // Genuine external revocation on session 2 still works
        cb2.onStop()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(CastService.running.get())
        assertEquals(
            AppLocaleManager.localizedContext(service).getString(R.string.cast_err_projection_revoked),
            CastService.lastFailMessage,
        )
        controller.destroy()
    }

    @Test
    fun intentionalStopAfterFatalError_preservesOriginalFailMessage() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val (projection, shadowProj) = newTestMediaProjection()
        shadowProj.simulateAsyncOnStopEvenAfterUnregister = true

        CastService.running.set(true)
        service.registerProjectionCallback(projection)

        CastService.lastFailMessage = "original capture error"
        service.stopCast(CastStopDiagnostics.TRIGGER_CAPTURE_FATAL_ERROR)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("register", "unregister", "stop"), shadowProj.events)
        assertEquals("original capture error", CastService.lastFailMessage)
        controller.destroy()
    }
}
