package com.cozyting.app.capture.shell

import android.util.Log
import kotlin.system.exitProcess

/**
 * 运行于 `com.android.shell`（`uid=2000`）或 `root`（`uid=0`）上下文的内置极简音频采集 Helper 进程入口。
 *
 * 启动方式：由主 App 经本机无线调试或 Root (`su`) 执行 `/system/bin/app_process` 点火
 * （开发期亦可经 `adb shell` 直测）；具体协议与三重防卡死清理逻辑封装在 [ShellAudioHelperSession]。
 */
object ShellAudioHelperMain {
    private const val TAG = "MiPlayShellHelper"

    @JvmStatic
    fun main(args: Array<String>) {
        var ctlPort = 0
        var pcmPort = 0
        var tokenHex = ""
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--ctl-port" -> if (i + 1 < args.size) ctlPort = args[++i].toIntOrNull() ?: 0
                "--pcm-port" -> if (i + 1 < args.size) pcmPort = args[++i].toIntOrNull() ?: 0
                "--token" -> if (i + 1 < args.size) tokenHex = args[++i]
            }
            i++
        }
        val tokenBytes = ShellCaptureProtocol.fromHex(tokenHex)
        if (ctlPort !in 1..65535 || pcmPort !in 1..65535 || tokenBytes == null) {
            System.err.println("ShellAudioHelperMain: invalid args")
            exitProcess(2)
        }

        val session = ShellAudioHelperSession(onTerminal = { code -> exitProcess(code) })
        Thread.setDefaultUncaughtExceptionHandler { _, t ->
            System.err.println("ShellAudioHelperMain uncaught: ${t.message}")
            runCatching { Log.e(TAG, "uncaught: ${t.message}", t) }
            session.cleanupResourcesOnly()
            exitProcess(1)
        }
        Runtime.getRuntime().addShutdownHook(Thread { session.cleanupResourcesOnly() })

        session.runBlocking(ctlPort, pcmPort, tokenHex, tokenBytes)
    }
}
