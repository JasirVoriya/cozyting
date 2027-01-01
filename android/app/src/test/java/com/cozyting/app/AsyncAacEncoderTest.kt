package com.cozyting.app

import com.cozyting.app.diag.CastLifecycleTelemetry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AsyncAacEncoderTest {

    private fun frameWithSeq(seq: Int, size: Int = 4096): ByteArray =
        ByteArray(size) { idx ->
            when (idx) {
                0 -> (seq and 0xff).toByte()
                1 -> ((seq ushr 8) and 0xff).toByte()
                else -> ((seq + idx) and 0xff).toByte()
            }
        }

    private fun extractSeq(pcm: ByteArray): Int =
        (pcm[0].toInt() and 0xff) or ((pcm[1].toInt() and 0xff) shl 8)

    @Test
    fun normalFifoHandoff_preservesOrderRunsOnDedicatedAudioWorkerAndReleasesCleanly() {
        val frameCount = 64
        val batchSize = 8
        val capacity = 16
        val doneLatch = CountDownLatch(frameCount)
        val batchDone = AtomicReference<CountDownLatch?>(null)
        val receivedSeqs = CopyOnWriteArrayList<Int>()
        val receivedLens = CopyOnWriteArrayList<Int>()
        val workerThreadNames = CopyOnWriteArrayList<String>()
        val workerStartedLatch = CountDownLatch(1)
        val workerStartThread = AtomicReference<String?>(null)
        val released = AtomicInteger(0)

        val fakeEncoder = object : PcmAacEncoder {
            @Volatile override var produced: Long = 0L
                private set

            override fun encode(pcm: ByteArray, len: Int) {
                workerThreadNames.add(Thread.currentThread().name)
                receivedSeqs.add(extractSeq(pcm))
                receivedLens.add(len)
                produced++
                batchDone.get()?.countDown()
                doneLatch.countDown()
            }

            override fun release() {
                released.incrementAndGet()
            }
        }

        val clock = AtomicLong(1_000L)
        val producerThreadName = Thread.currentThread().name
        val async = AsyncAacEncoder(
            encoder = fakeEncoder,
            capacity = capacity,
            clockMs = { clock.get() },
            onWorkerThreadStart = {
                workerStartThread.set(Thread.currentThread().name)
                workerStartedLatch.countDown()
            },
            threadName = "test-aac-fifo",
        )

        try {
            assertTrue("Worker thread must start promptly", workerStartedLatch.await(2, TimeUnit.SECONDS))
            assertEquals("test-aac-fifo", workerStartThread.get())
            assertNotEquals(producerThreadName, workerStartThread.get())

            // Paced in batches <= capacity / 2 using deterministic latches (zero sleep, zero scheduler flakiness)
            for (batchStart in 0 until frameCount step batchSize) {
                val count = minOf(batchSize, frameCount - batchStart)
                val latch = CountDownLatch(count)
                batchDone.set(latch)
                for (i in batchStart until (batchStart + count)) {
                    clock.addAndGet(21L)
                    val res = async.enqueue(frameWithSeq(i), 4096)
                    assertTrue("Frame $i should be accepted", res.accepted)
                    assertFalse("Frame $i should not trigger drop under normal pace", res.droppedOldest)
                }
                assertTrue("Batch starting at $batchStart must drain", latch.await(5, TimeUnit.SECONDS))
            }

            assertTrue("All $frameCount frames must be encoded", doneLatch.await(5, TimeUnit.SECONDS))
            assertEquals((0 until frameCount).toList(), receivedSeqs.toList())
            assertTrue(receivedLens.all { it == 4096 })
            assertEquals(frameCount.toLong(), async.produced)
            assertEquals(0L, async.droppedFrames)
            assertEquals(0, async.queueSize)
            assertTrue(workerThreadNames.all { it == "test-aac-fifo" })
        } finally {
            assertTrue("Worker should exit cleanly", async.stopAndRelease(2_000L))
        }

        assertTrue(async.isClosed)
        assertFalse(async.isWorkerAlive)
        assertEquals(1, released.get())
        // Idempotent second close must not double-release
        assertTrue(async.stopAndRelease(500L))
        assertEquals(1, released.get())
    }

    @Test
    fun simulatedMediaCodecStall_producerNeverBlocksAndBoundedDropOldestKeepsFreshestWindow() {
        val capacity = 8
        val totalFrames = 24 // ~512ms at 21.3ms/frame: frame 0 in-flight + 23 arriving during stall
        val expectedDrops = (totalFrames - 1) - capacity // 15 oldest dropped, 8 freshest kept
        val expectedEncodedTotal = 1 + capacity // frame 0 + frames 16..23

        val firstFrameEnteredEncode = CountDownLatch(1)
        val releaseStallLatch = CountDownLatch(1)
        val allEncodedLatch = CountDownLatch(expectedEncodedTotal)
        val encodedSeqs = CopyOnWriteArrayList<Int>()
        val timingEvents = CopyOnWriteArrayList<Long>()
        val fakeClock = AtomicLong(10_000L)

        val fakeEncoder = object : PcmAacEncoder {
            @Volatile override var produced: Long = 0L
                private set

            override fun encode(pcm: ByteArray, len: Int) {
                val seq = extractSeq(pcm)
                if (seq == 0) {
                    firstFrameEnteredEncode.countDown()
                    assertTrue(releaseStallLatch.await(5, TimeUnit.SECONDS))
                    // Simulate 520ms MediaCodec Binder stall on virtual clock
                    fakeClock.addAndGet(520L)
                }
                encodedSeqs.add(seq)
                produced++
                allEncodedLatch.countDown()
            }

            override fun release() {}
        }

        val async = AsyncAacEncoder(
            encoder = fakeEncoder,
            capacity = capacity,
            clockMs = { fakeClock.get() },
            onEncodeTiming = { _, elapsedMs, _, _ -> timingEvents.add(elapsedMs) },
            onWorkerThreadStart = {},
            threadName = "test-aac-stall",
        )

        try {
            // Enqueue frame 0 and wait deterministically until worker is blocked inside encode()
            assertTrue(async.enqueue(frameWithSeq(0), 4096, enqueuedAtMs = 10_000L).accepted)
            assertTrue("Worker must enter encode() for frame 0", firstFrameEnteredEncode.await(2, TimeUnit.SECONDS))

            // While worker is stalled inside encode(), producer enqueues 23 more frames (~500ms burst)
            val startNanos = System.nanoTime()
            var dropCountObserved = 0
            for (seq in 1 until totalFrames) {
                val res = async.enqueue(frameWithSeq(seq), 4096, enqueuedAtMs = 10_000L + seq * 21L)
                assertTrue(res.accepted)
                assertTrue("Queue size must never exceed capacity=$capacity", res.queueSize <= capacity)
                if (res.droppedOldest) dropCountObserved++
            }
            val producerElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue(
                "Producer enqueue loop must return immediately without blocking on encode stall (took ${producerElapsedMs}ms)",
                producerElapsedMs < 100L,
            )
            assertEquals(expectedDrops, dropCountObserved)
            assertEquals(expectedDrops.toLong(), async.droppedFrames)
            assertEquals(capacity, async.queueSize)

            // Unblock simulated MediaCodec stall and verify only the freshest bounded window is encoded
            releaseStallLatch.countDown()
            assertTrue("Queued frames must drain after stall ends", allEncodedLatch.await(5, TimeUnit.SECONDS))

            val expectedSeqs = listOf(0) + ((totalFrames - capacity) until totalFrames).toList()
            assertEquals(expectedSeqs, encodedSeqs.toList())
            assertEquals(expectedEncodedTotal.toLong(), async.produced)
            assertTrue("Encode stall timing >= 500ms must be reported", timingEvents.any { it >= 500L })
        } finally {
            releaseStallLatch.countDown()
            assertTrue(async.stopAndRelease(2_000L))
        }
    }

    @Test
    fun simulatedReal500msEncodeBlock_captureProducerFinishesImmediately() {
        val enteredEncode = CountDownLatch(1)
        val stallDurationMs = 500L
        val capacity = AsyncAacEncoder.DEFAULT_QUEUE_CAPACITY // 16 (< MAX_LIVE_BACKLOG_AUS=28)
        val totalFrames = 24
        val expectedEncoded = 1 + capacity
        val allDone = CountDownLatch(expectedEncoded)
        val encodedCount = AtomicInteger(0)

        val fakeEncoder = object : PcmAacEncoder {
            @Volatile override var produced: Long = 0L
                private set

            override fun encode(pcm: ByteArray, len: Int) {
                if (extractSeq(pcm) == 0) {
                    enteredEncode.countDown()
                    Thread.sleep(stallDurationMs)
                }
                produced++
                encodedCount.incrementAndGet()
                allDone.countDown()
            }

            override fun release() {}
        }

        val async = AsyncAacEncoder(
            encoder = fakeEncoder,
            capacity = capacity,
            clockMs = { System.currentTimeMillis() },
            onWorkerThreadStart = {},
            threadName = "test-aac-500ms",
        )

        try {
            async.enqueue(frameWithSeq(0), 4096)
            assertTrue(enteredEncode.await(2, TimeUnit.SECONDS))

            val t0 = System.nanoTime()
            for (seq in 1 until totalFrames) {
                val res = async.enqueue(frameWithSeq(seq), 4096)
                assertTrue(res.accepted)
            }
            val enqueueElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue(
                "23 enqueues during 500ms encode() block must complete far faster than 500ms (actual=${enqueueElapsedMs}ms)",
                enqueueElapsedMs < 150L,
            )

            assertTrue("Frames must finish encoding after 500ms stall clears", allDone.await(5, TimeUnit.SECONDS))
            assertEquals(expectedEncoded, encodedCount.get())
            assertEquals((totalFrames - 1 - capacity).toLong(), async.droppedFrames)
        } finally {
            assertTrue(async.stopAndRelease(2_000L))
        }
    }

    @Test
    fun bufferMutationSafety_reusingAndMutatingCallerArrayDoesNotCorruptQueuedPcm() {
        val frame0Entered = CountDownLatch(1)
        val releaseFrame0 = CountDownLatch(1)
        val encodedFrames = CopyOnWriteArrayList<ByteArray>()
        val allDone = CountDownLatch(5)

        val fakeEncoder = object : PcmAacEncoder {
            @Volatile override var produced: Long = 0L
                private set

            override fun encode(pcm: ByteArray, len: Int) {
                if (encodedFrames.isEmpty()) {
                    frame0Entered.countDown()
                    assertTrue(releaseFrame0.await(5, TimeUnit.SECONDS))
                }
                encodedFrames.add(pcm.copyOf(len))
                produced++
                allDone.countDown()
            }

            override fun release() {}
        }

        val async = AsyncAacEncoder(
            encoder = fakeEncoder,
            capacity = 8,
            clockMs = { 0L },
            onWorkerThreadStart = {},
            threadName = "test-aac-buffer-safety",
        )

        try {
            val sharedBuf = ByteArray(4096)
            val expectedCopies = ArrayList<ByteArray>(5)

            for (seq in 0 until 5) {
                val pattern = frameWithSeq(seq + 100, 4096)
                System.arraycopy(pattern, 0, sharedBuf, 0, 4096)
                expectedCopies.add(pattern)

                val res = async.enqueue(sharedBuf, 4096)
                assertTrue(res.accepted)

                // Immediately clobber caller's shared buffer right after enqueue returns
                sharedBuf.fill(0x5A)

                if (seq == 0) {
                    assertTrue(frame0Entered.await(2, TimeUnit.SECONDS))
                }
            }

            // Invalid lengths must be rejected cleanly without throwing
            assertFalse(async.enqueue(sharedBuf, 0).accepted)
            assertFalse(async.enqueue(sharedBuf, -4).accepted)
            assertFalse(async.enqueue(sharedBuf, sharedBuf.size + 1).accepted)

            releaseFrame0.countDown()
            assertTrue(allDone.await(5, TimeUnit.SECONDS))
            assertEquals(5, encodedFrames.size)
            for (i in 0 until 5) {
                assertArrayEquals("Queued frame $i must match snapshot at enqueue time", expectedCopies[i], encodedFrames[i])
            }
        } finally {
            releaseFrame0.countDown()
            assertTrue(async.stopAndRelease(2_000L))
        }
    }

    @Test
    fun clearPending_dropsQueuedOldGenerationAndSuppressesInFlightAuDelivery() {
        val frame0Entered = CountDownLatch(1)
        val releaseFrame0 = CountDownLatch(1)
        val newGenDone = CountDownLatch(3)
        val encodedSeqs = CopyOnWriteArrayList<Int>()
        val deliveredAuSeqs = CopyOnWriteArrayList<Int>()
        val asyncRef = AtomicReference<AsyncAacEncoder?>(null)

        val fakeEncoder = object : PcmAacEncoder {
            @Volatile override var produced: Long = 0L
                private set

            override fun encode(pcm: ByteArray, len: Int) {
                val seq = extractSeq(pcm)
                if (seq == 0) {
                    frame0Entered.countDown()
                    assertTrue(releaseFrame0.await(5, TimeUnit.SECONDS))
                }
                encodedSeqs.add(seq)
                produced++
                if (asyncRef.get()!!.canDeliverCurrentAu()) {
                    deliveredAuSeqs.add(seq)
                }
                if (seq >= 10) {
                    newGenDone.countDown()
                }
            }

            override fun release() {}
        }

        val async = AsyncAacEncoder(
            encoder = fakeEncoder,
            capacity = 8,
            clockMs = { 0L },
            onWorkerThreadStart = {},
            threadName = "test-aac-epoch",
        )
        asyncRef.set(async)

        try {
            // Generation 1: frame 0 enters encode(), frames 1..4 wait in queue
            assertTrue(async.enqueue(frameWithSeq(0), 4096).accepted)
            assertTrue(frame0Entered.await(2, TimeUnit.SECONDS))
            for (seq in 1..4) {
                assertTrue(async.enqueue(frameWithSeq(seq), 4096).accepted)
            }
            assertEquals(4, async.queueSize)

            // Hot-switch / pause clears pending frames and advances generation
            val cleared = async.clearPending()
            assertEquals(4, cleared)
            assertEquals(0, async.queueSize)

            // Generation 2 frames enqueued while generation 1 frame 0 is still finishing
            for (seq in 10..12) {
                assertTrue(async.enqueue(frameWithSeq(seq), 4096).accepted)
            }

            releaseFrame0.countDown()
            assertTrue(newGenDone.await(5, TimeUnit.SECONDS))

            // Queued generation 1 frames 1..4 were never encoded; in-flight frame 0's AU was suppressed
            assertEquals(listOf(0, 10, 11, 12), encodedSeqs.toList())
            assertEquals(listOf(10, 11, 12), deliveredAuSeqs.toList())
        } finally {
            releaseFrame0.countDown()
            assertTrue(async.stopAndRelease(2_000L))
        }
    }

    @Test
    fun stopDuringInFlightEncode_neverReleasesConcurrentlyAndTerminatesWorkerCleanly() {
        val enteredEncode = CountDownLatch(1)
        val allowEncodeExit = CountDownLatch(1)
        val inEncode = AtomicBoolean(false)
        val releasedWhileEncoding = AtomicBoolean(false)
        val encodeAfterRelease = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        val auDeliveredAfterStop = AtomicBoolean(false)
        val asyncRef = AtomicReference<AsyncAacEncoder?>(null)

        val fakeEncoder = object : PcmAacEncoder {
            @Volatile override var produced: Long = 0L
                private set

            override fun encode(pcm: ByteArray, len: Int) {
                if (released.get()) {
                    encodeAfterRelease.set(true)
                }
                inEncode.set(true)
                try {
                    enteredEncode.countDown()
                    assertTrue(allowEncodeExit.await(5, TimeUnit.SECONDS))
                    produced++
                    if (asyncRef.get()!!.canDeliverCurrentAu()) {
                        auDeliveredAfterStop.set(true)
                    }
                } finally {
                    inEncode.set(false)
                }
            }

            override fun release() {
                if (inEncode.get()) {
                    releasedWhileEncoding.set(true)
                }
                released.set(true)
            }
        }

        val async = AsyncAacEncoder(
            encoder = fakeEncoder,
            capacity = 4,
            clockMs = { 0L },
            onWorkerThreadStart = {},
            threadName = "test-aac-stop-race",
        )
        asyncRef.set(async)

        assertTrue(async.enqueue(frameWithSeq(1), 4096).accepted)
        assertTrue(enteredEncode.await(2, TimeUnit.SECONDS))
        // Queue another frame that must be discarded on stop
        assertTrue(async.enqueue(frameWithSeq(2), 4096).accepted)

        val stopDone = CountDownLatch(1)
        val stopResult = AtomicBoolean(false)
        val stopCaller = Thread({
            stopResult.set(async.stopAndRelease(3_000L))
            stopDone.countDown()
        }, "test-stop-caller")
        stopCaller.start()

        // While encode() is still blocked, stopAndRelease must have marked closed but NOT released encoder
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (!async.isClosed && System.nanoTime() < deadline) {
            Thread.yield()
        }
        assertTrue("AsyncAacEncoder must be marked closed promptly", async.isClosed)
        assertFalse("Encoder must NOT be released while encode() is still executing", released.get())
        assertFalse("Enqueue after close must be rejected", async.enqueue(frameWithSeq(3), 4096).accepted)

        // Allow in-flight encode() to finish
        allowEncodeExit.countDown()
        assertTrue(stopDone.await(3, TimeUnit.SECONDS))
        assertTrue("stopAndRelease must join worker cleanly", stopResult.get())
        assertTrue("Encoder must be released after encode() finishes", released.get())
        assertFalse("release() must never overlap encode()", releasedWhileEncoding.get())
        assertFalse("encode() must never run after release()", encodeAfterRelease.get())
        assertFalse("In-flight AU must not be delivered after stop", auDeliveredAfterStop.get())
        assertFalse("Worker thread must be terminated", async.isWorkerAlive)
    }

    @Test
    fun concurrentMultiSessionLifecycleStress_zeroLeaksAcrossSessionsAndZeroUseAfterRelease() {
        val sessions = 6
        val errors = Collections.synchronizedList(ArrayList<Throwable>())
        val useAfterReleaseDetected = AtomicBoolean(false)
        val crossSessionLeakDetected = AtomicBoolean(false)

        for (sessionId in 1..sessions) {
            val sessionOutputs = CopyOnWriteArrayList<Int>()
            val released = AtomicBoolean(false)
            val asyncRef = AtomicReference<AsyncAacEncoder?>(null)
            val activeSessionId = AtomicInteger(sessionId)

            val fakeEncoder = object : PcmAacEncoder {
                @Volatile override var produced: Long = 0L
                    private set

                override fun encode(pcm: ByteArray, len: Int) {
                    if (released.get()) {
                        useAfterReleaseDetected.set(true)
                    }
                    val tag = extractSeq(pcm)
                    val encSession = tag ushr 8
                    produced++
                    if (asyncRef.get()?.canDeliverCurrentAu() == true) {
                        if (encSession != activeSessionId.get()) {
                            crossSessionLeakDetected.set(true)
                        }
                        sessionOutputs.add(tag)
                    }
                }

                override fun release() {
                    if (!released.compareAndSet(false, true)) {
                        errors.add(IllegalStateException("Double release in session $sessionId"))
                    }
                }
            }

            val async = AsyncAacEncoder(
                encoder = fakeEncoder,
                capacity = 4,
                clockMs = { 0L },
                onWorkerError = { errors.add(it) },
                onWorkerThreadStart = {},
                threadName = "test-aac-stress-$sessionId",
            )
            asyncRef.set(async)

            val stopProducing = AtomicBoolean(false)
            val producerStarted = CountDownLatch(1)
            val producer = Thread({
                producerStarted.countDown()
                val buf = ByteArray(4096)
                var seq = 0
                while (!stopProducing.get()) {
                    val tag = (sessionId shl 8) or (seq and 0xff)
                    buf[0] = (tag and 0xff).toByte()
                    buf[1] = ((tag ushr 8) and 0xff).toByte()
                    async.enqueue(buf, 4096)
                    seq++
                    if (seq % 16 == 0) {
                        Thread.yield()
                    }
                }
            }, "test-producer-$sessionId")
            producer.start()

            assertTrue(producerStarted.await(2, TimeUnit.SECONDS))
            // Exercise concurrent clearPending while producer is hammering enqueue()
            repeat(3) {
                async.clearPending()
                Thread.yield()
            }

            // Stop session while producer is still running, then join producer
            assertTrue("Session $sessionId worker must terminate cleanly", async.stopAndRelease(2_000L))
            stopProducing.set(true)
            producer.join(2_000L)
            assertFalse(producer.isAlive)
            assertFalse("Worker thread must not leak in session $sessionId", async.isWorkerAlive)
            assertTrue("Encoder must be released in session $sessionId", released.get())
            // Advance activeSessionId after stop to verify nothing else delivers late
            activeSessionId.set(sessionId + 1)
            assertTrue(sessionOutputs.all { (it ushr 8) == sessionId })
        }

        assertTrue("Unexpected errors: $errors", errors.isEmpty())
        assertFalse("Detected encode() after release()", useAfterReleaseDetected.get())
        assertFalse("Detected frame leak across sessions", crossSessionLeakDetected.get())
    }

    @Test
    fun lifecycleTelemetry_separatesFrameGapEncodeBlockAndQueueDropBuckets() {
        val telemetry = CastLifecycleTelemetry(
            rateLimitMs = 5_000L,
            frameGapThresholdMs = 60L,
            encodeStallThresholdMs = 60L,
        )

        // Normal capture frame arrivals stay silent
        assertNull(telemetry.recordCaptureFrameArrival(frameArrivalMs = 10_000L, engine = "wireless_debug"))
        assertNull(telemetry.recordCaptureFrameArrival(frameArrivalMs = 10_021L, engine = "wireless_debug"))
        assertNull(telemetry.recordEncodeTiming(nowMs = 10_025L, encodeElapsedMs = 4L, engine = "wireless_debug", queueDepth = 0, queueWaitMs = 1L))

        // Encode thread stalls 510ms while capture frames keep arriving every 21ms (zero frame_gap!)
        for (i in 1..20) {
            assertNull(
                telemetry.recordCaptureFrameArrival(
                    frameArrivalMs = 10_021L + i * 21L,
                    engine = "wireless_debug",
                ),
            )
        }

        // Queue overflow emits encode_queue_drop independently and rate-limits within 5s
        val drop1 = telemetry.recordEncodeQueueDrop(
            nowMs = 10_400L,
            queueSize = 16,
            capacity = 16,
            droppedTotal = 1L,
            engine = "wireless_debug",
        )
        assertNotNull(drop1)
        assertTrue(drop1!!.contains("CAPTURE_STALL kind=encode_queue_drop"))
        assertTrue(drop1.contains("queueSize=16"))
        assertTrue(drop1.contains("capacity=16"))
        assertTrue(drop1.contains("droppedTotal=1"))
        assertTrue(drop1.contains("suppressed=0"))

        assertNull(
            telemetry.recordEncodeQueueDrop(
                nowMs = 10_421L,
                queueSize = 16,
                capacity = 16,
                droppedTotal = 2L,
                engine = "wireless_debug",
            ),
        )
        assertNull(
            telemetry.recordEncodeQueueDrop(
                nowMs = 10_442L,
                queueSize = 16,
                capacity = 16,
                droppedTotal = 3L,
                engine = "wireless_debug",
            ),
        )

        // Encode thread unblocks and reports encode_block with queueDepth & queueWaitMs
        val encodeBlock = telemetry.recordEncodeTiming(
            nowMs = 10_535L,
            encodeElapsedMs = 510L,
            engine = "wireless_debug",
            queueDepth = 15,
            queueWaitMs = 490L,
        )
        assertNotNull(encodeBlock)
        assertTrue(encodeBlock!!.contains("CAPTURE_STALL kind=encode_block"))
        assertTrue(encodeBlock.contains("elapsedMs=510"))
        assertTrue(encodeBlock.contains("queueDepth=15"))
        assertTrue(encodeBlock.contains("queueWaitMs=490"))
        assertTrue(encodeBlock.contains("suppressed=0"))

        // After 5s cooldown, next queue drop summarizes suppressed count and max droppedTotal
        val dropAfterCooldown = telemetry.recordEncodeQueueDrop(
            nowMs = 15_500L,
            queueSize = 16,
            capacity = 16,
            droppedTotal = 4L,
            engine = "wireless_debug",
        )
        assertNotNull(dropAfterCooldown)
        assertTrue(dropAfterCooldown!!.contains("suppressed=2"))
        assertTrue(dropAfterCooldown.contains("droppedTotal=4"))
    }
}
