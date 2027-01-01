package com.cozyting.app

import android.os.Looper
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.cast.CastStopDiagnostics
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CastServiceAsyncEncoderTest {

    @Before
    fun setUp() {
        resetStatics()
    }

    @After
    fun tearDown() {
        resetStatics()
    }

    private fun resetStatics() {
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

    private fun pcmFrameWithSample(sample: Short, tag: Byte, size: Int = 4096): ByteArray {
        val buf = ByteArray(size)
        buf[0] = (sample.toInt() and 0xff).toByte()
        buf[1] = ((sample.toInt() ushr 8) and 0xff).toByte()
        buf[2] = tag
        return buf
    }

    @Test
    fun onCapturedPcmFrame_decouplesFromStalledEncoderUpdatesPeakAndStopCastReleasesCleanly() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()

        val firstEntered = CountDownLatch(1)
        val allowUnblock = CountDownLatch(1)
        val encodedFrames = CopyOnWriteArrayList<ByteArray>()
        val encodedDone = CountDownLatch(3)
        val released = AtomicBoolean(false)

        val fakeEncoder = object : PcmAacEncoder {
            @Volatile override var produced: Long = 0L
                private set

            override fun encode(pcm: ByteArray, len: Int) {
                if (encodedFrames.isEmpty()) {
                    firstEntered.countDown()
                    assertTrue(allowUnblock.await(5, TimeUnit.SECONDS))
                }
                encodedFrames.add(pcm.copyOf(len))
                produced++
                encodedDone.countDown()
            }

            override fun release() {
                released.set(true)
            }
        }

        val clock = AtomicLong(20_000L)
        service.clockMsProvider = { clock.get() }
        val asyncEnc = AsyncAacEncoder(
            encoder = fakeEncoder,
            capacity = 4,
            clockMs = { clock.get() },
            onWorkerThreadStart = {},
            threadName = "test-cast-svc-aac",
        )

        try {
            CastService.running.set(true)
            CastService.source = "app"
            CastService.paused = false
            CastService.activeEngineMode = CaptureEngineMode.WIRELESS_DEBUG
            service.resetSessionCounters()
            service.setEncoderForTest(asyncEnc)

            val sharedBuf = ByteArray(4096)
            val expected0 = pcmFrameWithSample(sample = 1200, tag = 10)
            val expected1 = pcmFrameWithSample(sample = 2400, tag = 11)
            val expected2 = pcmFrameWithSample(sample = 3600, tag = 12)

            System.arraycopy(expected0, 0, sharedBuf, 0, 4096)
            service.onCapturedPcmFrame(asyncEnc, sharedBuf, 4096)
            sharedBuf.fill(0)
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS))

            // While encode() is blocked, subsequent onCapturedPcmFrame calls must return immediately
            val t0 = System.nanoTime()
            clock.addAndGet(21L)
            System.arraycopy(expected1, 0, sharedBuf, 0, 4096)
            service.onCapturedPcmFrame(asyncEnc, sharedBuf, 4096)
            sharedBuf.fill(0)

            clock.addAndGet(21L)
            System.arraycopy(expected2, 0, sharedBuf, 0, 4096)
            service.onCapturedPcmFrame(asyncEnc, sharedBuf, 4096)
            sharedBuf.fill(0)
            val captureElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)

            assertTrue("onCapturedPcmFrame must not block while encoder is stalled (took ${captureElapsedMs}ms)", captureElapsedMs < 100L)
            assertTrue("PCM peak detection must still run synchronously on capture thread", service.silenceTracker.everHadAudiblePcm)

            allowUnblock.countDown()
            assertTrue(encodedDone.await(5, TimeUnit.SECONDS))
            assertEquals(3, encodedFrames.size)
            assertArrayEquals(expected0, encodedFrames[0])
            assertArrayEquals(expected1, encodedFrames[1])
            assertArrayEquals(expected2, encodedFrames[2])

            // stopCast must cleanly stop & release the async encoder and terminate its worker thread
            service.stopCast(CastStopDiagnostics.actionStopTriggerLabel(CastService.STOP_SOURCE_MAIN_UI))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(asyncEnc.isClosed)
            assertFalse(asyncEnc.isWorkerAlive)
            assertTrue(released.get())
        } finally {
            allowUnblock.countDown()
            asyncEnc.stopAndRelease(1_000L)
            controller.destroy()
        }
    }
}
