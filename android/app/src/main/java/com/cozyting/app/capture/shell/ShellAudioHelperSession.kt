package com.cozyting.app.capture.shell

import android.content.Context
import android.os.Looper
import android.os.Process
import android.util.Log
import com.cozyting.app.capture.AudioCaptureBackend
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.compat.ShellCaptureCompat
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 可复用的特权音频采集会话核心（运行于 `uid=2000` 或 `uid=0` 进程上下文）。
 *
 * 既可由独立 `app_process`（[ShellAudioHelperMain]，经无线 ADB 或 Root `su` 点火）运行，
 * 也可由 Shizuku `UserService`（[ShizukuShellHelperService]）在进程内线程运行。
 *
 * 严守三重防卡死清理协议：
 * 1. 收到 `stop` 指令：停采集 → 释放 AudioRecord → `unregisterAudioPolicy` → 关连接；
 * 2. 控制口 `EOF` 或 PCM 写通道 `IOException`/`EPIPE`：立即清理资源并结束本会话；
 * 3. 心跳看门狗（`6.0s` 无 `ping` 或写阻塞超 `4.5s`）：立即反注册策略并结束本会话。
 */
internal class ShellAudioHelperSession(
    private val baseContext: Context? = null,
    private val onTerminal: (exitCode: Int) -> Unit = {},
) {
    companion object {
        private const val TAG = "MiPlayShellHelper"

        /**
         * 在特权进程（独立 `app_process` 或 Shizuku `UserService` 工作线程）中安全获取系统 `Context`：
         * 1. 若调用方（如 Shizuku `UserService` 构造注入）已提供 `baseContext`，直接复用；
         * 2. 否则优先复用进程内已有的 `ActivityThread.currentActivityThread().getSystemContext()`，
         *    避免在无 `Looper` 的工作线程上重复调用 `ActivityThread.systemMain()` 触发 `Handler` 构造崩溃；
         * 3. 仅当进程尚未初始化 `ActivityThread`（独立 `app_process` 冷启动）时，确保当前线程具备 `Looper`
         *    后再调用 `ActivityThread.systemMain().getSystemContext()`。
         */
        internal fun <T : Any> resolveRawSystemContext(
            providedContext: T?,
            currentSystemContext: () -> T?,
            hasMainLooper: () -> Boolean,
            hasThreadLooper: () -> Boolean,
            prepareMainLooper: () -> Unit,
            prepareThreadLooper: () -> Unit,
            createSystemMainContext: () -> T,
        ): T {
            if (providedContext != null) return providedContext
            currentSystemContext()?.let { return it }
            if (!hasMainLooper()) {
                prepareMainLooper()
            } else if (!hasThreadLooper()) {
                prepareThreadLooper()
            }
            return createSystemMainContext()
        }

        fun bootstrapPrivilegedContext(baseContext: Context? = null): Context {
            val rawSystemCtx = resolveRawSystemContext(
                providedContext = baseContext,
                currentSystemContext = {
                    runCatching {
                        val atCls = Class.forName("android.app.ActivityThread")
                        val currentAt = atCls.getMethod("currentActivityThread").invoke(null)
                        if (currentAt != null) {
                            atCls.getMethod("getSystemContext").invoke(currentAt) as? Context
                        } else {
                            null
                        }
                    }.getOrNull()
                },
                hasMainLooper = { Looper.getMainLooper() != null },
                hasThreadLooper = { Looper.myLooper() != null },
                prepareMainLooper = {
                    @Suppress("DEPRECATION")
                    Looper.prepareMainLooper()
                },
                prepareThreadLooper = { Looper.prepare() },
                createSystemMainContext = {
                    val atCls = Class.forName("android.app.ActivityThread")
                    val systemMain = atCls.getMethod("systemMain").invoke(null)
                    atCls.getMethod("getSystemContext").invoke(systemMain) as Context
                },
            )
            return ShellCaptureCompat.wrapAsShellContext(rawSystemCtx)
        }
    }

    private val exiting = AtomicBoolean(false)
    private val captureLock = Any()
    private val captureGen = AtomicLong(0L)
    private val lastHeartbeatMs = AtomicLong(0L)
    private val writeStartMs = AtomicLong(0L)

    @Volatile private var activeHandle: AudioPolicyReflector.CaptureHandle? = null
    @Volatile private var currentScopeMode: CaptureScopeMode? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var controlSocket: Socket? = null
    @Volatile private var pcmSocket: Socket? = null
    @Volatile private var pcmOut: OutputStream? = null

    fun runBlocking(ctlPort: Int, pcmPort: Int, tokenHex: String, tokenBytes: ByteArray) {
        try {
            val uid = Process.myUid()
            val pkg = ShellCaptureCompat.privilegedPackageNameForUid(uid)
            logInfo("starting uid=$uid pkg=$pkg ctlPort=$ctlPort pcmPort=$pcmPort")
            AudioPolicyReflector.ensureHiddenApiBypass()
            val privilegedContext = bootstrapPrivilegedContext(baseContext)
            connectAndServe(privilegedContext, ctlPort, pcmPort, tokenHex, tokenBytes)
        } catch (t: Throwable) {
            logError("fatal: ${t.message}", t)
            cleanupAndTerminate(1)
        }
    }

    fun stop() {
        cleanupAndTerminate(0)
    }

    fun cleanupResourcesOnly() {
        synchronized(captureLock) {
            stopActiveCaptureLocked()
        }
        runCatching { pcmSocket?.close() }
        runCatching { controlSocket?.close() }
        pcmSocket = null
        controlSocket = null
        pcmOut = null
    }

    private fun connectAndServe(
        context: Context,
        ctlPort: Int,
        pcmPort: Int,
        tokenHex: String,
        tokenBytes: ByteArray,
    ) {
        val ctl = Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(ShellCaptureProtocol.LOOPBACK_HOST, ctlPort), 3_000)
        }
        controlSocket = ctl

        val pcm = Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(ShellCaptureProtocol.LOOPBACK_HOST, pcmPort), 3_000)
        }
        pcmSocket = pcm
        pcmOut = pcm.outputStream

        // 1. 立即完成双通道 256-bit 随机 Token 握手
        val ctlWriter = BufferedWriter(OutputStreamWriter(ctl.outputStream, Charsets.UTF_8))
        val ctlReader = BufferedReader(InputStreamReader(ctl.inputStream, Charsets.UTF_8))
        ctlWriter.write(ShellCaptureProtocol.encodeAuthLine(tokenHex))
        ctlWriter.newLine()
        ctlWriter.flush()

        pcm.outputStream.write(tokenBytes)
        pcm.outputStream.flush()

        lastHeartbeatMs.set(System.currentTimeMillis())

        // 2. 启动心跳与写阻塞看门狗（第三重防卡死兜底）
        Thread({
            while (!exiting.get()) {
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    break
                }
                val now = System.currentTimeMillis()
                if (now - lastHeartbeatMs.get() > ShellCaptureProtocol.HEARTBEAT_TIMEOUT_MS) {
                    logError("heartbeat timeout, cleaning up AudioPolicy")
                    cleanupAndTerminate(0)
                    return@Thread
                }
                val ws = writeStartMs.get()
                if (ws > 0L && now - ws > ShellCaptureProtocol.WRITE_STALL_TIMEOUT_MS) {
                    logError("PCM pipe write stall, cleaning up AudioPolicy")
                    cleanupAndTerminate(0)
                    return@Thread
                }
            }
        }, "shell-helper-watchdog").apply {
            isDaemon = true
            start()
        }

        // 3. 控制指令主循环（读到 EOF 即主进程死亡/断连 → 立即清理退出）
        while (!exiting.get()) {
            val line = runCatching { ctlReader.readLine() }.getOrNull() ?: break
            lastHeartbeatMs.set(System.currentTimeMillis())
            val parsed = ShellCaptureProtocol.parseCommand(line) ?: continue
            val resp = when (parsed.cmd) {
                ShellCaptureProtocol.CMD_PING -> {
                    val activeMediaUids = if (currentScopeMode == CaptureScopeMode.SINGLE_APP) {
                        AudioPlaybackUidProbe.probeActiveMediaUids(context)
                    } else {
                        emptyList()
                    }
                    ShellCaptureProtocol.encodeResponse(
                        ok = true,
                        pong = true,
                        activeMediaUids = activeMediaUids,
                    )
                }

                ShellCaptureProtocol.CMD_START_SINGLE_UID ->
                    handleStartOrSwitch(context, CaptureScopeMode.SINGLE_APP, parsed.uid, parsed.muteLocal, isHotSwitch = false)

                ShellCaptureProtocol.CMD_START_GLOBAL_MEDIA ->
                    handleStartOrSwitch(context, CaptureScopeMode.GLOBAL_MEDIA, -1, parsed.muteLocal, isHotSwitch = false)

                ShellCaptureProtocol.CMD_UPDATE_UID ->
                    handleStartOrSwitch(context, CaptureScopeMode.SINGLE_APP, parsed.uid, parsed.muteLocal, isHotSwitch = true)

                ShellCaptureProtocol.CMD_STOP -> {
                    synchronized(captureLock) { stopActiveCaptureLocked() }
                    runCatching {
                        ctlWriter.write(ShellCaptureProtocol.encodeResponse(ok = true, status = "stopped"))
                        ctlWriter.newLine()
                        ctlWriter.flush()
                    }
                    cleanupAndTerminate(0)
                    return
                }

                else -> ShellCaptureProtocol.encodeResponse(ok = false, error = "未知控制命令：${parsed.cmd}")
            }
            lastHeartbeatMs.set(System.currentTimeMillis())
            ctlWriter.write(resp)
            ctlWriter.newLine()
            ctlWriter.flush()
        }

        cleanupAndTerminate(0)
    }

    private fun handleStartOrSwitch(
        context: Context,
        scopeMode: CaptureScopeMode,
        uid: Int,
        muteLocal: Boolean,
        isHotSwitch: Boolean,
    ): String = synchronized(captureLock) {
        stopActiveCaptureLocked()
        val retryDelays = if (isHotSwitch) longArrayOf(0L, 60L, 150L) else longArrayOf(0L)
        var lastErr = "无法启动音频捕获"
        for (delayMs in retryDelays) {
            if (exiting.get()) return ShellCaptureProtocol.encodeResponse(ok = false, error = "Helper 正在退出")
            if (delayMs > 0L) runCatching { Thread.sleep(delayMs) }
            when (val opened = AudioPolicyReflector.openCapture(context, scopeMode, uid, muteLocal)) {
                is AudioPolicyReflector.OpenResult.Ok -> {
                    currentScopeMode = scopeMode
                    startPcmPumpLocked(opened.handle)
                    val diag = opened.handle.snapshotDiagAfterStart()
                    logInfo("capture started ${diag.toLogSummary()}")
                    return ShellCaptureProtocol.encodeResponse(
                        ok = true,
                        muteHandling = opened.handle.muteHandling.name,
                        status = opened.handle.statusLine,
                        diag = diag,
                    )
                }
                is AudioPolicyReflector.OpenResult.Error -> {
                    lastErr = opened.messageZh
                }
            }
        }
        ShellCaptureProtocol.encodeResponse(ok = false, error = lastErr)
    }

    private fun startPcmPumpLocked(handle: AudioPolicyReflector.CaptureHandle) {
        activeHandle = handle
        val myGen = captureGen.incrementAndGet()
        handle.record.startRecording()
        captureThread = Thread({
            val chunk = AudioCaptureBackend.BYTES_PER_FRAME
            val buf = ByteArray(chunk)
            val out = pcmOut
            if (out == null) {
                cleanupAndTerminate(1)
                return@Thread
            }
            while (!exiting.get() && captureGen.get() == myGen) {
                var off = 0
                while (off < chunk && !exiting.get() && captureGen.get() == myGen) {
                    val n = handle.record.read(buf, off, chunk - off)
                    if (n <= 0) {
                        if (!exiting.get() && captureGen.get() == myGen) {
                            System.err.println("ShellAudioHelperSession: AudioRecord.read returned $n")
                        }
                        return@Thread
                    }
                    off += n
                }
                if (exiting.get() || captureGen.get() != myGen) break
                try {
                    writeStartMs.set(System.currentTimeMillis())
                    out.write(buf, 0, chunk)
                    writeStartMs.set(0L)
                } catch (e: Exception) {
                    writeStartMs.set(0L)
                    if (!exiting.get()) {
                        System.err.println("ShellAudioHelperSession: PCM write failed (${e.message}), cleaning up")
                        cleanupAndTerminate(0)
                    }
                    return@Thread
                }
            }
        }, "shell-pcm-pump-$myGen").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun stopActiveCaptureLocked() {
        captureGen.incrementAndGet()
        val oldHandle = activeHandle
        activeHandle = null
        currentScopeMode = null
        val oldThread = captureThread
        captureThread = null
        runCatching { oldHandle?.release() }
        oldThread?.interrupt()
        if (oldThread != null && oldThread !== Thread.currentThread()) {
            runCatching { oldThread.join(400L) }
        }
    }

    private fun cleanupAndTerminate(code: Int) {
        if (!exiting.compareAndSet(false, true)) return
        cleanupResourcesOnly()
        onTerminal(code)
    }

    private fun logInfo(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun logError(msg: String, t: Throwable? = null) {
        System.err.println("ShellAudioHelperSession $msg")
        runCatching {
            if (t != null) Log.e(TAG, msg, t) else Log.e(TAG, msg)
        }
    }
}
