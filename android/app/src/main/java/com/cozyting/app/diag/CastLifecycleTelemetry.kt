package com.cozyting.app.diag

/**
 * 投送活跃期的轻量化、严格限频（默认同类事件每 5 秒最多 1 条）生命周期与卡顿遥测助手。
 *
 * - 纯 Kotlin 零 Android 框架依赖，便于单测确定性验证阈值、限频与抑制计数；
 * - 稳态播放路径（帧间隔与编码耗时均未超过阈值）零字符串分配，避免热路径 GC 抖动与日志刷屏；
 * - 覆盖息屏/亮屏、省电模式变化、系统 AudioManager 模式切换，以及捕获帧到达间隔 / 编码阻塞尖峰（> 60ms）。
 */
class CastLifecycleTelemetry(
    private val rateLimitMs: Long = DEFAULT_RATE_LIMIT_MS,
    private val frameGapThresholdMs: Long = DEFAULT_FRAME_GAP_THRESHOLD_MS,
    private val encodeStallThresholdMs: Long = DEFAULT_ENCODE_STALL_THRESHOLD_MS,
) {
    companion object {
        const val DEFAULT_RATE_LIMIT_MS = 5_000L
        const val DEFAULT_FRAME_GAP_THRESHOLD_MS = 60L
        const val DEFAULT_ENCODE_STALL_THRESHOLD_MS = 60L
    }

    private enum class EventKind {
        SCREEN_OFF,
        SCREEN_ON,
        POWER_SAVE_CHANGED,
        AUDIO_MODE_CHANGED,
        CAPTURE_FRAME_GAP,
        CAPTURE_ENCODE_STALL,
    }

    private class Bucket {
        var lastEmitMs: Long = Long.MIN_VALUE
        var suppressedCount: Int = 0
        var maxObservedValue: Long = 0L

        fun reset() {
            lastEmitMs = Long.MIN_VALUE
            suppressedCount = 0
            maxObservedValue = 0L
        }
    }

    private val buckets = EventKind.entries.associateWith { Bucket() }
    private var lastFrameArrivalMs: Long = 0L
    private var lastAudioMode: Int? = null

    @Synchronized
    fun reset() {
        buckets.values.forEach { it.reset() }
        lastFrameArrivalMs = 0L
        lastAudioMode = null
    }

    /**
     * 暂停/恢复、热切音源或原地重建捕获时重置帧到达基线，
     * 避免恢复首帧把停播空档误报为捕获卡顿。
     */
    @Synchronized
    fun resetCaptureTiming() {
        lastFrameArrivalMs = 0L
    }

    @Synchronized
    fun recordScreenEvent(
        screenOn: Boolean,
        interactive: Boolean?,
        powerSave: Boolean?,
        engine: String,
        paused: Boolean,
        nowMs: Long,
    ): String? {
        val kind = if (screenOn) EventKind.SCREEN_ON else EventKind.SCREEN_OFF
        val suppressed = tryAcquireEmit(kind, observedValue = 0L, nowMs = nowMs) ?: return null
        val eventName = if (screenOn) "screen_on" else "screen_off"
        return "CAST_LIFECYCLE event=$eventName interactive=${interactive ?: "unknown"} " +
            "powerSave=${powerSave ?: "unknown"} engine=$engine paused=$paused suppressed=$suppressed"
    }

    @Synchronized
    fun recordPowerSaveChanged(
        powerSave: Boolean,
        interactive: Boolean?,
        engine: String,
        paused: Boolean,
        nowMs: Long,
    ): String? {
        val suppressed = tryAcquireEmit(EventKind.POWER_SAVE_CHANGED, observedValue = 0L, nowMs = nowMs) ?: return null
        return "CAST_LIFECYCLE event=power_save_changed powerSave=$powerSave " +
            "interactive=${interactive ?: "unknown"} engine=$engine paused=$paused suppressed=$suppressed"
    }

    @Synchronized
    fun recordAudioModeIfChanged(
        audioMode: Int,
        engine: String,
        nowMs: Long,
    ): String? {
        val prev = lastAudioMode
        lastAudioMode = audioMode
        if (prev == null || prev == audioMode) return null
        val suppressed = tryAcquireEmit(EventKind.AUDIO_MODE_CHANGED, observedValue = 0L, nowMs = nowMs) ?: return null
        return "CAST_LIFECYCLE event=audio_mode_changed from=$prev to=$audioMode engine=$engine suppressed=$suppressed"
    }

    /**
     * 记录单帧 PCM 到达时间与编码+推流耗时；仅在超出阈值且通过 5s 限频窗口时产出结构化告警日志。
     */
    @Synchronized
    fun recordCaptureTiming(
        frameArrivalMs: Long,
        encodeElapsedMs: Long,
        engine: String,
    ): List<String> {
        val prevArrival = lastFrameArrivalMs
        lastFrameArrivalMs = frameArrivalMs
        val gapMs = if (prevArrival > 0L) (frameArrivalMs - prevArrival).coerceAtLeast(0L) else 0L
        val safeEncodeMs = encodeElapsedMs.coerceAtLeast(0L)

        // 稳态快速路径：绝大部分 21.3ms 正常帧不产生任何集合或字符串分配
        if (gapMs <= frameGapThresholdMs && safeEncodeMs <= encodeStallThresholdMs) {
            return emptyList()
        }

        val emitted = ArrayList<String>(2)
        if (gapMs > frameGapThresholdMs) {
            tryAcquireStallEmit(EventKind.CAPTURE_FRAME_GAP, gapMs, frameArrivalMs)?.let { (suppressed, maxGap) ->
                emitted += "CAPTURE_STALL kind=frame_gap gapMs=$gapMs maxGapMs=$maxGap " +
                    "thresholdMs=$frameGapThresholdMs suppressed=$suppressed engine=$engine"
            }
        }
        if (safeEncodeMs > encodeStallThresholdMs) {
            tryAcquireStallEmit(EventKind.CAPTURE_ENCODE_STALL, safeEncodeMs, frameArrivalMs)?.let { (suppressed, maxEncode) ->
                emitted += "CAPTURE_STALL kind=encode_block elapsedMs=$safeEncodeMs maxElapsedMs=$maxEncode " +
                    "thresholdMs=$encodeStallThresholdMs suppressed=$suppressed engine=$engine"
            }
        }
        return emitted
    }

    private fun tryAcquireEmit(kind: EventKind, observedValue: Long, nowMs: Long): Int? {
        val bucket = buckets.getValue(kind)
        if (bucket.lastEmitMs != Long.MIN_VALUE && (nowMs - bucket.lastEmitMs) < rateLimitMs) {
            bucket.suppressedCount++
            if (observedValue > bucket.maxObservedValue) {
                bucket.maxObservedValue = observedValue
            }
            return null
        }
        val suppressed = bucket.suppressedCount
        bucket.suppressedCount = 0
        bucket.maxObservedValue = 0L
        bucket.lastEmitMs = nowMs
        return suppressed
    }

    private fun tryAcquireStallEmit(kind: EventKind, observedValue: Long, nowMs: Long): Pair<Int, Long>? {
        val bucket = buckets.getValue(kind)
        if (bucket.lastEmitMs != Long.MIN_VALUE && (nowMs - bucket.lastEmitMs) < rateLimitMs) {
            bucket.suppressedCount++
            if (observedValue > bucket.maxObservedValue) {
                bucket.maxObservedValue = observedValue
            }
            return null
        }
        val suppressed = bucket.suppressedCount
        val maxVal = maxOf(bucket.maxObservedValue, observedValue)
        bucket.suppressedCount = 0
        bucket.maxObservedValue = 0L
        bucket.lastEmitMs = nowMs
        return suppressed to maxVal
    }
}
