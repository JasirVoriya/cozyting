package com.cozyting.app.cast

import android.media.session.PlaybackState
import android.view.KeyEvent
import com.cozyting.app.cast.MediaControlDispatchPolicy.ControlAction
import com.cozyting.app.cast.MediaControlDispatchPolicy.DispatchChannel
import com.cozyting.app.cast.MediaControlDispatchPolicy.DispatchOutcome
import com.cozyting.app.cast.MediaControlDispatchPolicy.PendingPlayPauseFallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaControlDispatchPolicyTest {

    @Test
    fun media3ServiceActions_coverSessionAndLibraryServices() {
        assertTrue(
            MediaControlDispatchPolicy.MEDIA3_SERVICE_ACTIONS.contains(
                "androidx.media3.session.MediaSessionService",
            ),
        )
        assertTrue(
            MediaControlDispatchPolicy.MEDIA3_SERVICE_ACTIONS.contains(
                "androidx.media3.session.MediaLibraryService",
            ),
        )
    }

    @Test
    fun resolvePlayPauseAction_usesExplicitPlayOrPauseAndNeverToggleKeyCode() {
        assertEquals(
            ControlAction.PAUSE,
            MediaControlDispatchPolicy.resolvePlayPauseAction(PlaybackState.STATE_PLAYING),
        )
        assertEquals(
            ControlAction.PAUSE,
            MediaControlDispatchPolicy.resolvePlayPauseAction(PlaybackState.STATE_BUFFERING),
        )
        assertEquals(
            ControlAction.PLAY,
            MediaControlDispatchPolicy.resolvePlayPauseAction(PlaybackState.STATE_PAUSED),
        )
        assertEquals(
            ControlAction.PLAY,
            MediaControlDispatchPolicy.resolvePlayPauseAction(PlaybackState.STATE_STOPPED),
        )
        assertEquals(
            ControlAction.PLAY,
            MediaControlDispatchPolicy.resolvePlayPauseAction(PlaybackState.STATE_NONE),
        )
        assertEquals(
            ControlAction.PLAY,
            MediaControlDispatchPolicy.resolvePlayPauseAction(PlaybackState.STATE_CONNECTING),
        )
        assertEquals(
            ControlAction.PLAY,
            MediaControlDispatchPolicy.resolvePlayPauseAction(null),
        )

        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, ControlAction.PLAY.mediaKeyCode)
        assertEquals(KeyEvent.KEYCODE_MEDIA_PAUSE, ControlAction.PAUSE.mediaKeyCode)
        assertEquals(KeyEvent.KEYCODE_MEDIA_NEXT, ControlAction.SKIP_NEXT.mediaKeyCode)
        assertEquals(KeyEvent.KEYCODE_MEDIA_PREVIOUS, ControlAction.SKIP_PREVIOUS.mediaKeyCode)
        ControlAction.entries.forEach { action ->
            assertNotEquals(
                "Must never dispatch ambiguous KEYCODE_MEDIA_PLAY_PAUSE",
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                action.mediaKeyCode,
            )
        }
    }

    @Test
    fun media3Session_plansDirectMediaButtonWithTransportFallbackAndNoDelayedFallback() {
        for (action in ControlAction.entries) {
            val plan = MediaControlDispatchPolicy.planDispatch(
                action = action,
                isMedia3ServiceSession = true,
            )
            assertEquals(DispatchChannel.MEDIA_BUTTON, plan.primaryChannel)
            assertEquals(DispatchChannel.TRANSPORT_CONTROLS, plan.fallbackOnPrimaryFailure)
            assertNull(plan.delayedFallbackChannel)
            assertEquals(0L, plan.delayedFallbackDelayMs)
        }
    }

    @Test
    fun media3Session_executeImmediateSucceedsWithoutCallingTransportControls() {
        val sentButtons = mutableListOf<Int>()
        val sentTransport = mutableListOf<ControlAction>()

        for (action in ControlAction.entries) {
            val plan = MediaControlDispatchPolicy.planDispatch(action, isMedia3ServiceSession = true)
            val outcome = MediaControlDispatchPolicy.executeImmediate(
                plan = plan,
                sendTransport = { sentTransport += it },
                sendMediaButton = { keyCode ->
                    sentButtons += keyCode
                    true
                },
            )
            assertEquals(DispatchOutcome.MEDIA_BUTTON_SENT, outcome)
        }

        assertEquals(
            listOf(
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_NEXT,
                KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            ),
            sentButtons,
        )
        assertTrue(sentTransport.isEmpty())
    }

    @Test
    fun media3Session_dispatchMediaButtonReturnsFalse_fallsBackToTransportControls() {
        val sentButtons = mutableListOf<Int>()
        val sentTransport = mutableListOf<ControlAction>()

        val plan = MediaControlDispatchPolicy.planDispatch(
            action = ControlAction.SKIP_NEXT,
            isMedia3ServiceSession = true,
        )
        val outcome = MediaControlDispatchPolicy.executeImmediate(
            plan = plan,
            sendTransport = { sentTransport += it },
            sendMediaButton = { keyCode ->
                sentButtons += keyCode
                false
            },
        )

        assertEquals(DispatchOutcome.MEDIA_BUTTON_FAILED_TRANSPORT_FALLBACK, outcome)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_NEXT), sentButtons)
        assertEquals(listOf(ControlAction.SKIP_NEXT), sentTransport)
    }

    @Test
    fun regularPlayer_skipControlsUseTransportOnlyAndNeverScheduleDelayedFallback() {
        for (action in listOf(ControlAction.SKIP_NEXT, ControlAction.SKIP_PREVIOUS)) {
            val plan = MediaControlDispatchPolicy.planDispatch(
                action = action,
                isMedia3ServiceSession = false,
            )
            assertEquals(DispatchChannel.TRANSPORT_CONTROLS, plan.primaryChannel)
            assertNull(plan.fallbackOnPrimaryFailure)
            assertNull(plan.delayedFallbackChannel)
            assertEquals(0L, plan.delayedFallbackDelayMs)

            val sentButtons = mutableListOf<Int>()
            val sentTransport = mutableListOf<ControlAction>()
            val outcome = MediaControlDispatchPolicy.executeImmediate(
                plan = plan,
                sendTransport = { sentTransport += it },
                sendMediaButton = {
                    sentButtons += it
                    true
                },
            )
            assertEquals(DispatchOutcome.TRANSPORT_SENT, outcome)
            assertEquals(listOf(action), sentTransport)
            assertTrue("Regular player skip must never also send media button", sentButtons.isEmpty())
        }
    }

    @Test
    fun regularPlayer_playPauseUsesTransportPrimaryWithDelayedIdempotentMediaButtonFallback() {
        for (action in listOf(ControlAction.PLAY, ControlAction.PAUSE)) {
            val plan = MediaControlDispatchPolicy.planDispatch(
                action = action,
                isMedia3ServiceSession = false,
            )
            assertEquals(DispatchChannel.TRANSPORT_CONTROLS, plan.primaryChannel)
            assertNull(plan.fallbackOnPrimaryFailure)
            assertEquals(DispatchChannel.MEDIA_BUTTON, plan.delayedFallbackChannel)
            assertEquals(MediaControlDispatchPolicy.PLAY_PAUSE_FALLBACK_DELAY_MS, plan.delayedFallbackDelayMs)

            val sentButtons = mutableListOf<Int>()
            val sentTransport = mutableListOf<ControlAction>()
            val outcome = MediaControlDispatchPolicy.executeImmediate(
                plan = plan,
                sendTransport = { sentTransport += it },
                sendMediaButton = {
                    sentButtons += it
                    true
                },
            )
            assertEquals(DispatchOutcome.TRANSPORT_SENT, outcome)
            assertEquals(listOf(action), sentTransport)
            assertTrue(sentButtons.isEmpty())
        }
    }

    @Test
    fun delayedFallback_pauseCancelsWhenPausedAndFiresWhenStillPlayingOrBuffering() {
        val pending = PendingPlayPauseFallback(
            generation = 7L,
            tokenKey = "com.example.player@1",
            packageName = "com.example.player",
            action = ControlAction.PAUSE,
            initialPlaybackState = PlaybackState.STATE_PLAYING,
        )

        // Periodic position tick still in STATE_PLAYING or STATE_BUFFERING does not cancel
        assertFalse(
            MediaControlDispatchPolicy.shouldCancelDelayedPlayPauseFallback(
                pending = pending,
                eventTokenKey = "com.example.player@1",
                newPlaybackState = PlaybackState.STATE_PLAYING,
            ),
        )
        assertFalse(
            MediaControlDispatchPolicy.shouldCancelDelayedPlayPauseFallback(
                pending = pending,
                eventTokenKey = "com.example.player@1",
                newPlaybackState = PlaybackState.STATE_BUFFERING,
            ),
        )
        assertTrue(
            MediaControlDispatchPolicy.shouldFireDelayedPlayPauseFallback(
                pending = pending,
                activeGeneration = 7L,
                currentTokenKey = "com.example.player@1",
                currentPlaybackState = PlaybackState.STATE_PLAYING,
            ),
        )

        // Transition to PAUSED / STOPPED / null cancels and prevents firing
        for (nonPlayingState in listOf(PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED, null)) {
            assertTrue(
                MediaControlDispatchPolicy.shouldCancelDelayedPlayPauseFallback(
                    pending = pending,
                    eventTokenKey = "com.example.player@1",
                    newPlaybackState = nonPlayingState,
                ),
            )
            assertFalse(
                MediaControlDispatchPolicy.shouldFireDelayedPlayPauseFallback(
                    pending = pending,
                    activeGeneration = 7L,
                    currentTokenKey = "com.example.player@1",
                    currentPlaybackState = nonPlayingState,
                ),
            )
        }
    }

    @Test
    fun delayedFallback_playCancelsWhenPlayingBufferingOrConnectingAndFiresWhenStillPaused() {
        val pending = PendingPlayPauseFallback(
            generation = 3L,
            tokenKey = "com.example.player@2",
            packageName = "com.example.player",
            action = ControlAction.PLAY,
            initialPlaybackState = PlaybackState.STATE_PAUSED,
        )

        assertFalse(
            MediaControlDispatchPolicy.shouldCancelDelayedPlayPauseFallback(
                pending = pending,
                eventTokenKey = "com.example.player@2",
                newPlaybackState = PlaybackState.STATE_PAUSED,
            ),
        )
        assertTrue(
            MediaControlDispatchPolicy.shouldFireDelayedPlayPauseFallback(
                pending = pending,
                activeGeneration = 3L,
                currentTokenKey = "com.example.player@2",
                currentPlaybackState = PlaybackState.STATE_PAUSED,
            ),
        )

        for (startedState in listOf(
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_CONNECTING,
        )) {
            assertTrue(
                MediaControlDispatchPolicy.shouldCancelDelayedPlayPauseFallback(
                    pending = pending,
                    eventTokenKey = "com.example.player@2",
                    newPlaybackState = startedState,
                ),
            )
            assertFalse(
                MediaControlDispatchPolicy.shouldFireDelayedPlayPauseFallback(
                    pending = pending,
                    activeGeneration = 3L,
                    currentTokenKey = "com.example.player@2",
                    currentPlaybackState = startedState,
                ),
            )
        }
    }

    @Test
    fun delayedFallback_blocksStaleGenerationSwitchedSessionAndNonPlayPauseActions() {
        val pending = PendingPlayPauseFallback(
            generation = 10L,
            tokenKey = "com.example.player@10",
            packageName = "com.example.player",
            action = ControlAction.PAUSE,
            initialPlaybackState = PlaybackState.STATE_PLAYING,
        )

        // Unrelated session state change must not cancel target pending fallback
        assertFalse(
            MediaControlDispatchPolicy.shouldCancelDelayedPlayPauseFallback(
                pending = pending,
                eventTokenKey = "com.example.other@99",
                newPlaybackState = PlaybackState.STATE_PAUSED,
            ),
        )

        // Stale generation (subsequent tap or tracker stop) must never fire
        assertFalse(
            MediaControlDispatchPolicy.shouldFireDelayedPlayPauseFallback(
                pending = pending,
                activeGeneration = 11L,
                currentTokenKey = "com.example.player@10",
                currentPlaybackState = PlaybackState.STATE_PLAYING,
            ),
        )

        // Active session switched or cleared must never fire
        assertFalse(
            MediaControlDispatchPolicy.shouldFireDelayedPlayPauseFallback(
                pending = pending,
                activeGeneration = 10L,
                currentTokenKey = "com.example.other@99",
                currentPlaybackState = PlaybackState.STATE_PLAYING,
            ),
        )
        assertFalse(
            MediaControlDispatchPolicy.shouldFireDelayedPlayPauseFallback(
                pending = pending,
                activeGeneration = 10L,
                currentTokenKey = null,
                currentPlaybackState = PlaybackState.STATE_PLAYING,
            ),
        )

        // Skip actions are never eligible for delayed fallback even if manually constructed
        val skipPending = pending.copy(action = ControlAction.SKIP_NEXT)
        assertFalse(
            MediaControlDispatchPolicy.shouldFireDelayedPlayPauseFallback(
                pending = skipPending,
                activeGeneration = 10L,
                currentTokenKey = "com.example.player@10",
                currentPlaybackState = PlaybackState.STATE_PLAYING,
            ),
        )
    }
}
