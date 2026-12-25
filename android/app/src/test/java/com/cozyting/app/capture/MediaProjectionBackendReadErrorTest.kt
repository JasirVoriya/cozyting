package com.cozyting.app.capture

import android.media.AudioRecord
import android.media.projection.MediaProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaProjectionBackendReadErrorTest {

    private fun newProjection(): MediaProjection =
        ReflectionHelpers.callConstructor(MediaProjection::class.java)

    private class FakeRecordSession(
        private val readBehavior: (ByteArray, Int, Int) -> Int,
        private val onStopCalled: () -> Unit = {},
    ) : MediaProjectionBackend.RecordSession {
        override val state: Int = AudioRecord.STATE_INITIALIZED
        override var recordingState: Int = AudioRecord.RECORDSTATE_STOPPED
            private set
        override val bufferSizeInFrames: Int = 4096
        override val sampleRate: Int = AudioCaptureBackend.SAMPLE_RATE_HZ
        override val routedDeviceType: Int = 2
        override val audioSessionId: Int = 42

        override fun startRecording() {
            recordingState = AudioRecord.RECORDSTATE_RECORDING
        }

        override fun read(buf: ByteArray, offset: Int, length: Int): Int =
            readBehavior(buf, offset, length)

        override fun stop() {
            recordingState = AudioRecord.RECORDSTATE_STOPPED
            onStopCalled()
        }

        override fun release() {
            recordingState = AudioRecord.RECORDSTATE_STOPPED
        }
    }

    @Test
    fun readReturningNegativeError_invokesFatalCallbackOnceAfterDeliveringEarlierFrames() {
        val calls = AtomicInteger(0)
        val frames = AtomicInteger(0)
        val fatalReasons = CopyOnWriteArrayList<String>()
        val fatalLatch = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val running = AtomicBoolean(true)

        val fakeSession = FakeRecordSession(
            readBehavior = { buf, off, len ->
                if (calls.getAndIncrement() == 0) {
                    buf.fill(1, off, off + len)
                    len
                } else {
                    AudioRecord.ERROR_DEAD_OBJECT
                }
            },
        )

        val backend = MediaProjectionBackend(
            projection = newProjection(),
            isSessionRunning = { running.get() },
            onEvent = { events += it },
            recordOpener = { _, _, _, _ -> MediaProjectionBackend.OpenRecordResult.Ready(fakeSession) },
        )

        val res = backend.start(
            request = AudioCaptureBackend.CaptureRequest(
                scopeMode = CaptureScopeMode.SINGLE_APP,
                targetUid = 10200,
                keepLocalOutput = false,
            ),
            onPcmFrame = { _, _ -> frames.incrementAndGet() },
            onFatalError = { reason ->
                fatalReasons += reason
                fatalLatch.countDown()
            },
        )
        assertTrue("Expected Started, got $res", res is AudioCaptureBackend.StartResult.Started)
        assertTrue("Expected fatalCallback on read() < 0", fatalLatch.await(3, TimeUnit.SECONDS))

        assertEquals(1, frames.get())
        assertEquals(1, fatalReasons.size)
        assertTrue("Fatal reason should mention error code -6: ${fatalReasons[0]}", fatalReasons[0].contains("-6"))
        assertTrue("Events should log read error: $events", events.any { it.contains("AudioRecord.read 返回 -6") })

        running.set(false)
        backend.stop()
    }

    @Test
    fun readReturningZero_invokesFatalCallbackOnce() {
        val fatalReasons = CopyOnWriteArrayList<String>()
        val fatalLatch = CountDownLatch(1)
        val running = AtomicBoolean(true)

        val fakeSession = FakeRecordSession(
            readBehavior = { _, _, _ -> 0 },
        )

        val backend = MediaProjectionBackend(
            projection = newProjection(),
            isSessionRunning = { running.get() },
            onEvent = {},
            recordOpener = { _, _, _, _ -> MediaProjectionBackend.OpenRecordResult.Ready(fakeSession) },
        )

        val res = backend.start(
            request = AudioCaptureBackend.CaptureRequest(
                scopeMode = CaptureScopeMode.SINGLE_APP,
                targetUid = 10201,
                keepLocalOutput = true,
            ),
            onPcmFrame = { _, _ -> },
            onFatalError = { reason ->
                fatalReasons += reason
                fatalLatch.countDown()
            },
        )
        assertTrue(res is AudioCaptureBackend.StartResult.Started)
        assertTrue("Expected fatalCallback on read() == 0", fatalLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1, fatalReasons.size)
        assertTrue(fatalReasons[0].contains("0"))

        running.set(false)
        backend.stop()
    }

    @Test
    fun intentionalStop_doesNotInvokeFatalCallbackWhenBlockedReadReturnsError() {
        val readEntered = CountDownLatch(1)
        val unblockRead = CountDownLatch(1)
        val fatalCount = AtomicInteger(0)
        val running = AtomicBoolean(true)

        val fakeSession = FakeRecordSession(
            readBehavior = { _, _, _ ->
                readEntered.countDown()
                unblockRead.await(3, TimeUnit.SECONDS)
                AudioRecord.ERROR_INVALID_OPERATION
            },
            onStopCalled = {
                unblockRead.countDown()
            },
        )

        val backend = MediaProjectionBackend(
            projection = newProjection(),
            isSessionRunning = { running.get() },
            onEvent = {},
            recordOpener = { _, _, _, _ -> MediaProjectionBackend.OpenRecordResult.Ready(fakeSession) },
        )

        val res = backend.start(
            request = AudioCaptureBackend.CaptureRequest(
                scopeMode = CaptureScopeMode.SINGLE_APP,
                targetUid = 10202,
                keepLocalOutput = false,
            ),
            onPcmFrame = { _, _ -> },
            onFatalError = { fatalCount.incrementAndGet() },
        )
        assertTrue(res is AudioCaptureBackend.StartResult.Started)
        assertTrue(readEntered.await(3, TimeUnit.SECONDS))

        // Intentional stop while read() unblocks with negative error code
        backend.stop()
        running.set(false)
        Thread.sleep(50L)

        assertEquals("Intentional stop must not fire fatalCallback", 0, fatalCount.get())
    }
}
