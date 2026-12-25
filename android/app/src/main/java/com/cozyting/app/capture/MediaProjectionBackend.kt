package com.cozyting.app.capture

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.projection.MediaProjection
import com.cozyting.app.diag.AppLog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 标准投屏采集后端（API 29–36 默认零依赖兜底）。
 *
 * 从 `CastService` 原样抽离，严格保持 Fail-Closed 单 UID `PlaybackCaptureFactory`、
 * `4×chunk` 紧致环缓、热切源异步反注册退避重试与 `captureGen` 代际隔离语义。
 */
class MediaProjectionBackend internal constructor(
    private val projection: MediaProjection,
    private val isSessionRunning: () -> Boolean,
    private val onEvent: (String) -> Unit,
    private val recordOpener: ((uid: Int, chunk: Int, minBuf: Int, bufBytes: Int) -> OpenRecordResult)?,
) : AudioCaptureBackend {
    constructor(
        projection: MediaProjection,
        isSessionRunning: () -> Boolean,
        onEvent: (String) -> Unit,
    ) : this(projection, isSessionRunning, onEvent, null)

    companion object {
        private const val TAG = "MediaProjectionBackend"
    }

    internal interface RecordSession {
        val state: Int
        val recordingState: Int
        val bufferSizeInFrames: Int
        val sampleRate: Int
        val routedDeviceType: Int
        val audioSessionId: Int
        fun startRecording()
        fun read(buf: ByteArray, offset: Int, length: Int): Int
        fun stop()
        fun release()
    }

    internal sealed class OpenRecordResult {
        data class Ready(val session: RecordSession) : OpenRecordResult()
        data class Failed(val messageZh: String) : OpenRecordResult()
    }

    private class RealRecordSession(private val record: AudioRecord) : RecordSession {
        override val state: Int get() = record.state
        override val recordingState: Int get() = runCatching { record.recordingState }.getOrDefault(-1)
        override val bufferSizeInFrames: Int get() = runCatching { record.bufferSizeInFrames }.getOrDefault(-1)
        override val sampleRate: Int get() = runCatching { record.sampleRate }.getOrDefault(AudioCaptureBackend.SAMPLE_RATE_HZ)
        override val routedDeviceType: Int get() = runCatching { record.routedDevice?.type ?: -1 }.getOrDefault(-1)
        override val audioSessionId: Int get() = runCatching { record.audioSessionId }.getOrDefault(-1)
        override fun startRecording() = record.startRecording()
        override fun read(buf: ByteArray, offset: Int, length: Int): Int = record.read(buf, offset, length)
        override fun stop() = record.stop()
        override fun release() = record.release()
    }

    private val captureGen = AtomicLong(0L)
    private val active = AtomicBoolean(false)

    @Volatile private var record: RecordSession? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var frameCallback: ((ByteArray, Int) -> Unit)? = null
    @Volatile private var fatalCallback: ((String) -> Unit)? = null
    @Volatile private var currentUid: Int = -1
    @Volatile private var currentKeepLocal: Boolean = false

    override fun start(
        request: AudioCaptureBackend.CaptureRequest,
        onPcmFrame: (pcm: ByteArray, length: Int) -> Unit,
        onFatalError: (reasonZh: String) -> Unit,
    ): AudioCaptureBackend.StartResult {
        if (request.scopeMode != CaptureScopeMode.SINGLE_APP) {
            return AudioCaptureBackend.StartResult.Failed(
                "标准投屏模式仅允许严格单 App UID 捕获（Fail-Closed 拒绝全局捕获）",
            )
        }
        frameCallback = onPcmFrame
        fatalCallback = onFatalError
        return startInternal(request.targetUid, request.keepLocalOutput, isHotSwitch = false)
    }

    override fun hotSwitchUid(newUid: Int, keepLocalOutput: Boolean): AudioCaptureBackend.StartResult {
        val prevUid = currentUid
        val prevKeep = currentKeepLocal
        stopCaptureLoopOnly()
        val switched = startInternal(newUid, keepLocalOutput, isHotSwitch = true)
        if (switched is AudioCaptureBackend.StartResult.Started) return switched
        // Fail-closed：尝试恢复原 UID；若亦失败则交由调用方停止会话，绝不回退全系统捕获。
        if (isSessionRunning() && prevUid >= 0) {
            val restored = startInternal(prevUid, prevKeep, isHotSwitch = true)
            if (restored is AudioCaptureBackend.StartResult.Started) {
                return AudioCaptureBackend.StartResult.Failed(
                    "系统限制无法热切换至新音源，已恢复原音源（uid=$prevUid）",
                )
            }
        }
        return switched
    }

    override fun rebuildCapture(uid: Int, keepLocalOutput: Boolean): AudioCaptureBackend.StartResult {
        val targetUid = if (uid >= 0) uid else currentUid
        if (targetUid < 0) {
            return AudioCaptureBackend.StartResult.Failed("UID 无效，无法重建捕获")
        }
        stopCaptureLoopOnly()
        return startInternal(
            uid = targetUid,
            keepLocalOutput = keepLocalOutput,
            isHotSwitch = true,
            actionLabel = "auto_rebuild",
        )
    }

    override fun stop() {
        active.set(false)
        stopCaptureLoopOnly()
        frameCallback = null
        fatalCallback = null
    }

    private fun stopCaptureLoopOnly() {
        captureGen.incrementAndGet()
        val oldRec = record
        record = null
        val oldThread = captureThread
        captureThread = null
        runCatching { oldRec?.stop() }
        oldThread?.interrupt()
        if (oldThread != null && oldThread !== Thread.currentThread()) {
            runCatching { oldThread.join(500) }
        }
        runCatching { oldRec?.release() }
    }

    private fun openRealRecord(uid: Int, bufBytes: Int): OpenRecordResult {
        val config = try {
            PlaybackCaptureFactory.buildAppCapture(projection, uid)
        } catch (e: Exception) {
            return OpenRecordResult.Failed("无法构建 UID 过滤捕获：${e.message}")
        }
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AudioCaptureBackend.SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        @Suppress("MissingPermission")
        val attempt = try {
            AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setAudioPlaybackCaptureConfig(config)
                // 4×chunk ≈ 85ms 紧致捕获环缓，降低捕获侧积压
                .setBufferSizeInBytes(bufBytes)
                .build()
        } catch (e: Exception) {
            return OpenRecordResult.Failed("AudioRecord 创建失败（可能被拒绝捕获）：${e.message}")
        }
        return if (attempt.state == AudioRecord.STATE_INITIALIZED) {
            OpenRecordResult.Ready(RealRecordSession(attempt))
        } else {
            runCatching { attempt.release() }
            OpenRecordResult.Failed("AudioRecord 未初始化，拒绝捕获或设备不支持")
        }
    }

    private fun startInternal(
        uid: Int,
        keepLocalOutput: Boolean,
        isHotSwitch: Boolean,
        actionLabel: String = if (isHotSwitch) "hot_switch" else "start",
    ): AudioCaptureBackend.StartResult {
        if (uid < 0) {
            return AudioCaptureBackend.StartResult.Failed("UID 无效，拒绝开始捕获")
        }
        val chunk = AudioCaptureBackend.BYTES_PER_FRAME
        val minBuf = if (recordOpener != null) {
            chunk * 4
        } else {
            AudioRecord.getMinBufferSize(
                AudioCaptureBackend.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        }
        val bufBytes = maxOf(chunk * 4, minBuf)

        // 热切换时 AOSP AudioRecord.release() 内部异步反注册旧 AudioPolicy，短暂退避重试避免竞态误判失败。
        val retryDelaysMs = if (isHotSwitch) longArrayOf(0L, 60L, 150L) else longArrayOf(0L)
        var rec: RecordSession? = null
        var lastBuildErr: String? = null
        var attempts = 0
        for (delayMs in retryDelaysMs) {
            if (!isSessionRunning()) {
                return AudioCaptureBackend.StartResult.Failed("投送会话已停止")
            }
            if (delayMs > 0L) {
                runCatching { Thread.sleep(delayMs) }
                if (!isSessionRunning()) {
                    return AudioCaptureBackend.StartResult.Failed("投送会话已停止")
                }
            }
            attempts++
            when (val opened = recordOpener?.invoke(uid, chunk, minBuf, bufBytes) ?: openRealRecord(uid, bufBytes)) {
                is OpenRecordResult.Ready -> {
                    if (opened.session.state == AudioRecord.STATE_INITIALIZED) {
                        rec = opened.session
                        break
                    } else {
                        lastBuildErr = "AudioRecord 未初始化，拒绝捕获或设备不支持"
                        runCatching { opened.session.release() }
                    }
                }
                is OpenRecordResult.Failed -> {
                    lastBuildErr = opened.messageZh
                }
            }
        }
        val initializedRec = rec
            ?: return AudioCaptureBackend.StartResult.Failed(
                lastBuildErr ?: "AudioRecord 未初始化，拒绝捕获或设备不支持",
            )

        record = initializedRec
        currentUid = uid
        currentKeepLocal = keepLocalOutput
        active.set(true)
        val myGen = captureGen.incrementAndGet()
        initializedRec.startRecording()
        val recState = initializedRec.recordingState
        val status = "AudioPlaybackCapture 已开始（uid=$uid, state=$recState）"
        AppLog.i(
            TAG,
            "MP_CAPTURE_DIAG action=$actionLabel " +
                "uid=$uid keepLocal=$keepLocalOutput attempts=$attempts " +
                "state=${initializedRec.state} recState=$recState " +
                "bufBytes=$bufBytes minBuf=$minBuf bufFrames=${initializedRec.bufferSizeInFrames} " +
                "sampleRate=${initializedRec.sampleRate} routedDevType=${initializedRec.routedDeviceType} " +
                "sessionId=${initializedRec.audioSessionId}",
        )
        onEvent(status)

        captureThread = Thread({
            val buf = ByteArray(chunk)
            while (active.get() && isSessionRunning() && captureGen.get() == myGen) {
                var off = 0
                while (off < chunk && active.get() && isSessionRunning() && captureGen.get() == myGen) {
                    val n = initializedRec.read(buf, off, chunk - off)
                    if (n <= 0) {
                        if (captureGen.get() == myGen && isSessionRunning() && active.compareAndSet(true, false)) {
                            val errRecState = runCatching { initializedRec.recordingState }.getOrDefault(-1)
                            AppLog.w(TAG, "MP_CAPTURE_READ_ERROR code=$n uid=$uid recState=$errRecState")
                            onEvent("AudioRecord.read 返回 $n")
                            fatalCallback?.invoke("音频捕获异常中断（AudioRecord.read 返回 $n）")
                        }
                        return@Thread
                    }
                    off += n
                }
                if (captureGen.get() != myGen || !active.get()) break
                frameCallback?.invoke(buf, chunk)
            }
        }, "audio-capture-$myGen").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        val muteHandling = if (keepLocalOutput) {
            AudioCaptureBackend.LocalMuteHandling.KEEP_LOCAL_OUTPUT
        } else {
            AudioCaptureBackend.LocalMuteHandling.MANAGED_BY_GLOBAL_STREAM_MUTE
        }
        return AudioCaptureBackend.StartResult.Started(muteHandling, status)
    }
}
