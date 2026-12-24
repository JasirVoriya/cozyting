package com.cozyting.app.capture.shell

import android.content.Context
import android.os.Process
import android.util.Log
import kotlin.system.exitProcess

/**
 * Shizuku `UserService` 实现：运行在 Shizuku 拉起的特权进程中（ADB 模式为 `uid=2000`，Root 模式为 `uid=0`）。
 *
 * 同时提供 `(Context)` 构造器（供 Shizuku v13+ 直接注入系统 `Context`）与无参构造器（兼容回退，
 * 由 [ShellAudioHelperSession.bootstrapPrivilegedContext] 复用进程内 `ActivityThread.currentActivityThread()`）。
 *
 * 仅作为极薄的生命周期桥接，实际音频采集、256-bit 环回 Token 鉴权、PCM 推流与看门狗清理
 * 100% 复用 [ShellAudioHelperSession]。
 */
class ShizukuShellHelperService(
    private val serviceContext: Context?,
) : IShellHelperService.Stub() {
    @Suppress("unused")
    constructor() : this(null)

    companion object {
        private const val TAG = "MiPlayShizukuHelper"
    }

    private val lock = Any()
    @Volatile private var activeSession: ShellAudioHelperSession? = null

    override fun startHelper(ctlPort: Int, pcmPort: Int, tokenHex: String?) {
        val hex = tokenHex.orEmpty()
        val tokenBytes = ShellCaptureProtocol.fromHex(hex)
        if (ctlPort !in 1..65535 || pcmPort !in 1..65535 || tokenBytes == null) {
            runCatching { Log.w(TAG, "startHelper rejected invalid args: ctl=$ctlPort pcm=$pcmPort") }
            return
        }
        val prev: ShellAudioHelperSession?
        val next = ShellAudioHelperSession(baseContext = serviceContext)
        synchronized(lock) {
            prev = activeSession
            activeSession = next
        }
        runCatching { prev?.stop() }
        Thread({
            next.runBlocking(ctlPort, pcmPort, hex, tokenBytes)
        }, "shizuku-shell-helper-$ctlPort").apply {
            isDaemon = true
            start()
        }
    }

    override fun getUid(): Int = Process.myUid()

    override fun destroy() {
        val cur = synchronized(lock) {
            val s = activeSession
            activeSession = null
            s
        }
        runCatching { cur?.stop() }
        // 按 Shizuku UserService 规范，destroy() 负责主动结束本独立服务进程，避免残留
        exitProcess(0)
    }
}
