package com.cozyting.app.capture.shell

import android.content.Context
import com.cozyting.app.capture.AudioCaptureBackend
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.ShellAuthMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShellCaptureBackendHotSwitchTest {

    private fun startBackendWithScriptedHelper(
        initialUid: Int,
        initialKeepLocal: Boolean,
        running: AtomicBoolean,
        recordedUpdateCmds: CopyOnWriteArrayList<ShellCaptureProtocol.ParsedCommand>,
        onUpdateUid: (cmd: ShellCaptureProtocol.ParsedCommand, ctlSocket: Socket) -> String?,
    ): ShellCaptureBackend {
        val app = RuntimeEnvironment.getApplication()
        val launcher = object : ShellHelperLauncher {
            override val authMethod: ShellAuthMethod = ShellAuthMethod.SHIZUKU
            override fun launch(
                context: Context,
                ctlPort: Int,
                pcmPort: Int,
                tokenHex: String,
                isRespawn: Boolean,
                handshakeDone: () -> Boolean,
                onEvent: (String) -> Unit,
            ): ShellHelperLauncher.LaunchOutcome {
                Thread({
                    var ctl: Socket? = null
                    var pcm: Socket? = null
                    try {
                        val tokenBytes = ShellCaptureProtocol.fromHex(tokenHex) ?: return@Thread
                        ctl = Socket().apply {
                            tcpNoDelay = true
                            connect(InetSocketAddress(ShellCaptureProtocol.LOOPBACK_HOST, ctlPort), 2_000)
                        }
                        pcm = Socket().apply {
                            tcpNoDelay = true
                            connect(InetSocketAddress(ShellCaptureProtocol.LOOPBACK_HOST, pcmPort), 2_000)
                        }
                        val writer = BufferedWriter(OutputStreamWriter(ctl.outputStream, Charsets.UTF_8))
                        val reader = BufferedReader(InputStreamReader(ctl.inputStream, Charsets.UTF_8))
                        writer.write(ShellCaptureProtocol.encodeAuthLine(tokenHex))
                        writer.newLine()
                        writer.flush()
                        pcm.outputStream.write(tokenBytes)
                        pcm.outputStream.flush()

                        while (true) {
                            val line = runCatching { reader.readLine() }.getOrNull() ?: break
                            val cmd = ShellCaptureProtocol.parseCommand(line) ?: continue
                            val resp = when (cmd.cmd) {
                                ShellCaptureProtocol.CMD_START_SINGLE_UID -> ShellCaptureProtocol.encodeResponse(
                                    ok = true,
                                    muteHandling = if (cmd.muteLocal) {
                                        AudioCaptureBackend.LocalMuteHandling.ISOLATED_APP_LOOPBACK.name
                                    } else {
                                        AudioCaptureBackend.LocalMuteHandling.KEEP_LOCAL_OUTPUT.name
                                    },
                                    status = "started uid=${cmd.uid}",
                                )
                                ShellCaptureProtocol.CMD_UPDATE_UID -> {
                                    recordedUpdateCmds += cmd
                                    onUpdateUid(cmd, ctl) ?: break
                                }
                                ShellCaptureProtocol.CMD_PING -> ShellCaptureProtocol.encodeResponse(ok = true, pong = true)
                                ShellCaptureProtocol.CMD_STOP -> {
                                    runCatching {
                                        writer.write(ShellCaptureProtocol.encodeResponse(ok = true, status = "stopped"))
                                        writer.newLine()
                                        writer.flush()
                                    }
                                    break
                                }
                                else -> ShellCaptureProtocol.encodeResponse(ok = false, error = "unknown")
                            }
                            writer.write(resp)
                            writer.newLine()
                            writer.flush()
                        }
                    } finally {
                        runCatching { pcm?.close() }
                        runCatching { ctl?.close() }
                    }
                }, "fake-hotswitch-helper").apply {
                    isDaemon = true
                    start()
                }
                return ShellHelperLauncher.LaunchOutcome.Launched(null)
            }
        }

        val backend = ShellCaptureBackend(
            context = app,
            isSessionRunning = { running.get() },
            onEvent = {},
            authMethod = ShellAuthMethod.SHIZUKU,
            launcher = launcher,
        )
        val started = backend.start(
            request = AudioCaptureBackend.CaptureRequest(
                scopeMode = CaptureScopeMode.SINGLE_APP,
                targetUid = initialUid,
                keepLocalOutput = initialKeepLocal,
            ),
            onPcmFrame = { _, _ -> },
            onFatalError = {},
        )
        assertTrue("Expected Started but got $started", started is AudioCaptureBackend.StartResult.Started)
        return backend
    }

    @Test
    fun hotSwitchFailureWithSuccessfulRestoreKeepsPreviousUidAndMarksRestored() {
        val running = AtomicBoolean(true)
        val updateCmds = CopyOnWriteArrayList<ShellCaptureProtocol.ParsedCommand>()
        val backend = startBackendWithScriptedHelper(
            initialUid = 10101,
            initialKeepLocal = true,
            running = running,
            recordedUpdateCmds = updateCmds,
        ) { cmd, _ ->
            when (cmd.uid) {
                10102 -> ShellCaptureProtocol.encodeResponse(ok = false, error = "target uid capture blocked")
                10101 -> ShellCaptureProtocol.encodeResponse(
                    ok = true,
                    muteHandling = AudioCaptureBackend.LocalMuteHandling.KEEP_LOCAL_OUTPUT.name,
                    status = "restored uid=10101",
                )
                else -> ShellCaptureProtocol.encodeResponse(ok = false, error = "unexpected uid=${cmd.uid}")
            }
        }

        try {
            val result = backend.hotSwitchUid(newUid = 10102, keepLocalOutput = false)
            assertTrue("Expected Failed but got $result", result is AudioCaptureBackend.StartResult.Failed)
            val failed = result as AudioCaptureBackend.StartResult.Failed
            assertTrue(
                "Restored failure must include '已恢复原音源' marker, got: ${failed.messageZh}",
                failed.messageZh.contains("已恢复原音源"),
            )
            assertTrue(failed.messageZh.contains("target uid capture blocked"))
            assertEquals(10101, backend.currentUidForTest())
            assertEquals(true, backend.currentKeepLocalForTest())

            assertEquals(2, updateCmds.size)
            assertEquals(10102, updateCmds[0].uid)
            assertEquals(true, updateCmds[0].muteLocal)
            assertEquals(10101, updateCmds[1].uid)
            assertEquals(false, updateCmds[1].muteLocal)
        } finally {
            running.set(false)
            backend.stop()
        }
    }

    @Test
    fun hotSwitchFailureWithFailedRestoreReturnsNonRestoredFailure() {
        val running = AtomicBoolean(true)
        val updateCmds = CopyOnWriteArrayList<ShellCaptureProtocol.ParsedCommand>()
        val backend = startBackendWithScriptedHelper(
            initialUid = 10101,
            initialKeepLocal = false,
            running = running,
            recordedUpdateCmds = updateCmds,
        ) { cmd, _ ->
            when (cmd.uid) {
                10102 -> ShellCaptureProtocol.encodeResponse(ok = false, error = "switch rejected (已恢复原音源 fake text)")
                10101 -> ShellCaptureProtocol.encodeResponse(ok = false, error = "restore also failed")
                else -> ShellCaptureProtocol.encodeResponse(ok = false, error = "unexpected uid=${cmd.uid}")
            }
        }

        try {
            val result = backend.hotSwitchUid(newUid = 10102, keepLocalOutput = false)
            assertTrue("Expected Failed but got $result", result is AudioCaptureBackend.StartResult.Failed)
            val failed = result as AudioCaptureBackend.StartResult.Failed
            assertFalse(
                "Unrestored failure must NOT contain '已恢复原音源', got: ${failed.messageZh}",
                failed.messageZh.contains("已恢复原音源"),
            )
            assertEquals(2, updateCmds.size)
            assertEquals(10102, updateCmds[0].uid)
            assertEquals(10101, updateCmds[1].uid)
        } finally {
            running.set(false)
            backend.stop()
        }
    }

    @Test
    fun hotSwitchFailureOnDisconnectedControlChannelReturnsNonRestoredFailure() {
        val running = AtomicBoolean(true)
        val updateCmds = CopyOnWriteArrayList<ShellCaptureProtocol.ParsedCommand>()
        val backend = startBackendWithScriptedHelper(
            initialUid = 10101,
            initialKeepLocal = false,
            running = running,
            recordedUpdateCmds = updateCmds,
        ) { _, ctlSocket ->
            runCatching { ctlSocket.close() }
            null
        }

        try {
            val result = backend.hotSwitchUid(newUid = 10102, keepLocalOutput = false)
            assertTrue("Expected Failed but got $result", result is AudioCaptureBackend.StartResult.Failed)
            val failed = result as AudioCaptureBackend.StartResult.Failed
            assertFalse(
                "Disconnected failure must NOT contain '已恢复原音源', got: ${failed.messageZh}",
                failed.messageZh.contains("已恢复原音源"),
            )
            assertEquals(1, updateCmds.size)
        } finally {
            running.set(false)
            backend.stop()
        }
    }
}
