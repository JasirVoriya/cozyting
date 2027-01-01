package com.cozyting.app

import android.os.Process
import android.os.SystemClock
import com.cozyting.app.capture.AudioCaptureBackend
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 有界异步 AAC 编码管线：将 PCM 采集读线程与 [PcmAacEncoder.encode]（MediaCodec Binder IPC）解耦。
 *
 * 设计要点：
 * - **非阻塞生产者（采集读线程）**：[enqueue] 在微秒级锁内将调用方 PCM 字节拷贝到独立池化缓冲
 *   （彻底隔离采集后端复用的 `ByteArray` 防止数据别名覆盖），永不等待 MediaCodec；
 * - **有界队列 + 确定性淘汰最旧帧（drop-oldest）**：默认上限 [DEFAULT_QUEUE_CAPACITY] 帧
 *   （16 × 21.33ms ≈ 341ms，占用约 64 KiB），既可无损吸收 10–300ms 常规切应用/锁屏调度抖动，
 *   又在 500ms+ OEM MediaCodec Binder 阻塞时丢弃最旧陈旧帧、保留最新音频窗口，防止恢复后突发积压
 *   超过 L1 `MAX_LIVE_BACKLOG_AUS = 28` 触发大面积裁帧与延迟锁死；
 * - **专用音频优先级工作线程**：独立消费线程按 FIFO 编码，在 `Process.THREAD_PRIORITY_AUDIO` 与
 *   `Thread.MAX_PRIORITY` 下运行，且绝不在持有队列锁期间调用 `encode()`；
 * - **代际守卫与零 use-after-release**：[clearPending] 递增代际号并清空积压帧，同时使在途旧代际帧的
 *   [canDeliverCurrentAu] 立即失效；[stopAndRelease] 标记关闭后仅由工作线程在退出 `finally` 中调用
 *   [PcmAacEncoder.release]，杜绝并发释放 MediaCodec 崩溃。
 */
class AsyncAacEncoder(
    private val encoder: PcmAacEncoder,
    val capacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val defaultFrameBytes: Int = AudioCaptureBackend.BYTES_PER_FRAME,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val onEncodeTiming: ((encodeEndMs: Long, encodeElapsedMs: Long, queueWaitMs: Long, queueDepthAfterDequeue: Int) -> Unit)? = null,
    private val onWorkerError: ((Exception) -> Unit)? = null,
    private val onWorkerThreadStart: () -> Unit = {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
    },
    threadName: String = "aac-encode-${threadSeq.incrementAndGet()}",
) {
    companion object {
        /** 默认有界队列帧数：16 帧 ≈ 341ms（48kHz / 1024 samples），严格低于 L1 `MAX_LIVE_BACKLOG_AUS = 28`。 */
        const val DEFAULT_QUEUE_CAPACITY = 16
        const val DEFAULT_STOP_JOIN_TIMEOUT_MS = 800L
        private val threadSeq = AtomicInteger(0)
    }

    data class EnqueueResult(
        val accepted: Boolean,
        val droppedOldest: Boolean,
        val queueSize: Int,
        val droppedTotal: Long,
    )

    private class QueuedFrame(
        val data: ByteArray,
        val length: Int,
        val enqueuedAtMs: Long,
        val generation: Long,
    )

    init {
        require(capacity >= 1) { "capacity must be >= 1, got $capacity" }
        require(defaultFrameBytes >= 1) { "defaultFrameBytes must be >= 1, got $defaultFrameBytes" }
    }

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val queue = ArrayDeque<QueuedFrame>(capacity)
    private val freePool = ArrayDeque<ByteArray>(capacity + 1)

    private var generation: Long = 1L
    private var closed: Boolean = false
    private var droppedFramesCount: Long = 0L

    @Volatile private var closedFlag: Boolean = false
    @Volatile private var currentGeneration: Long = 1L
    @Volatile private var inFlightGeneration: Long = 0L
    @Volatile var queueSize: Int = 0
        private set
    @Volatile var droppedFrames: Long = 0L
        private set

    val produced: Long
        get() = encoder.produced

    val isClosed: Boolean
        get() = closedFlag

    internal val isWorkerAlive: Boolean
        get() = workerThread.isAlive

    private val workerThread: Thread = Thread({ runWorker() }, threadName).apply {
        priority = Thread.MAX_PRIORITY
        start()
    }

    /**
     * 供 [AacEncoder] 的 `onAu` 回调在工作线程内同步校验：
     * 仅当编码管线未关闭且当前在途帧仍属于最新代际时允许投递到下游 `NativeBridge.pushAac`。
     */
    fun canDeliverCurrentAu(): Boolean {
        if (closedFlag) return false
        val inFlight = inFlightGeneration
        return inFlight != 0L && inFlight == currentGeneration
    }

    /**
     * 非阻塞投递一帧 PCM。调用方在返回后可立即复用或覆盖 [pcm]。
     */
    fun enqueue(pcm: ByteArray, len: Int, enqueuedAtMs: Long = clockMs()): EnqueueResult {
        if (len <= 0 || len > pcm.size) {
            return EnqueueResult(
                accepted = false,
                droppedOldest = false,
                queueSize = queueSize,
                droppedTotal = droppedFrames,
            )
        }
        return lock.withLock {
            if (closed) {
                return@withLock EnqueueResult(
                    accepted = false,
                    droppedOldest = false,
                    queueSize = 0,
                    droppedTotal = droppedFramesCount,
                )
            }
            var droppedOldest = false
            val targetBuf: ByteArray = if (queue.size >= capacity) {
                val evicted = queue.removeFirst()
                droppedFramesCount++
                droppedFrames = droppedFramesCount
                droppedOldest = true
                if (evicted.data.size >= len) {
                    evicted.data
                } else {
                    recycleBufferLocked(evicted.data)
                    ByteArray(maxOf(len, defaultFrameBytes))
                }
            } else {
                borrowBufferLocked(len)
            }
            System.arraycopy(pcm, 0, targetBuf, 0, len)
            queue.addLast(
                QueuedFrame(
                    data = targetBuf,
                    length = len,
                    enqueuedAtMs = enqueuedAtMs,
                    generation = generation,
                ),
            )
            val newSize = queue.size
            queueSize = newSize
            notEmpty.signal()
            EnqueueResult(
                accepted = true,
                droppedOldest = droppedOldest,
                queueSize = newSize,
                droppedTotal = droppedFramesCount,
            )
        }
    }

    /**
     * 推进会话代际并清空队列中待编码的旧帧（用于暂停/恢复、热切音源、捕获重建）。
     * 正在进行的编码回调也会因代际变化被 [canDeliverCurrentAu] 拦截，不销毁工作线程与底层编码器。
     */
    fun clearPending(): Int = lock.withLock {
        if (closed) return@withLock 0
        generation++
        currentGeneration = generation
        val cleared = queue.size
        while (queue.isNotEmpty()) {
            recycleBufferLocked(queue.removeFirst().data)
        }
        queueSize = 0
        cleared
    }

    /**
     * 幂等关闭管线并等待编码线程退出释放底层 [PcmAacEncoder]。
     * @return 工作线程在 [joinTimeoutMs] 内干净退出返回 `true`；若底层 MediaCodec 极端卡死超时返回 `false`
     *   （此时绝不跨线程并发调用 `release()`，待在途 `encode()` 返回后由工作线程自身在 `finally` 释放）。
     */
    fun stopAndRelease(joinTimeoutMs: Long = DEFAULT_STOP_JOIN_TIMEOUT_MS): Boolean {
        lock.withLock {
            if (!closed) {
                closed = true
                closedFlag = true
                generation++
                currentGeneration = generation
                queue.clear()
                queueSize = 0
                freePool.clear()
                notEmpty.signalAll()
            }
        }
        if (Thread.currentThread() !== workerThread) {
            runCatching { workerThread.join(joinTimeoutMs.coerceAtLeast(1L)) }
        }
        return !workerThread.isAlive
    }

    private fun borrowBufferLocked(len: Int): ByteArray {
        if (len <= defaultFrameBytes && freePool.isNotEmpty()) {
            return freePool.removeLast()
        }
        return ByteArray(maxOf(len, defaultFrameBytes))
    }

    private fun recycleBufferLocked(buf: ByteArray) {
        if (buf.size == defaultFrameBytes && freePool.size < capacity + 1) {
            freePool.addLast(buf)
        }
    }

    private fun runWorker() {
        try {
            onWorkerThreadStart()
            runLoop()
        } finally {
            inFlightGeneration = 0L
            runCatching { encoder.release() }
            lock.withLock {
                closed = true
                closedFlag = true
                queue.clear()
                queueSize = 0
                freePool.clear()
            }
        }
    }

    private fun runLoop() {
        while (true) {
            var depthAfterDequeue = 0
            val frame: QueuedFrame = lock.withLock {
                while (!closed && queue.isEmpty()) {
                    try {
                        notEmpty.await()
                    } catch (_: InterruptedException) {
                        if (closed) return
                    }
                }
                if (closed) return
                val next = queue.removeFirst()
                depthAfterDequeue = queue.size
                queueSize = depthAfterDequeue
                if (next.generation != generation) {
                    recycleBufferLocked(next.data)
                    null
                } else {
                    inFlightGeneration = next.generation
                    next
                }
            } ?: continue

            val encodeStartMs = clockMs()
            val queueWaitMs = (encodeStartMs - frame.enqueuedAtMs).coerceAtLeast(0L)
            try {
                encoder.encode(frame.data, frame.length)
            } catch (e: Exception) {
                if (!closedFlag) {
                    onWorkerError?.invoke(e)
                }
            } finally {
                inFlightGeneration = 0L
                val encodeEndMs = clockMs()
                val encodeElapsedMs = (encodeEndMs - encodeStartMs).coerceAtLeast(0L)
                lock.withLock {
                    if (!closed) {
                        recycleBufferLocked(frame.data)
                    }
                }
                if (!closedFlag) {
                    onEncodeTiming?.invoke(encodeEndMs, encodeElapsedMs, queueWaitMs, depthAfterDequeue)
                }
            }
        }
    }
}
