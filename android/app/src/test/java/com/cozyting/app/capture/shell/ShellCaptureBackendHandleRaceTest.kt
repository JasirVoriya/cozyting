package com.cozyting.app.capture.shell

import android.content.Context
import com.cozyting.app.capture.AudioCaptureBackend
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.ShellAuthMethod
import org.junit.Assert.assertEquals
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShellCaptureBackendHandleRaceTest {
    private fun spawnFakeLoopbackHelper(
        ctlPort: Int,
        pcmPort: Int,
        tokenHex: String,
        acceptStart: Boolean,
    ): Thread = Thread({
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
                    ShellCaptureProtocol.CMD_START_SINGLE_UID,
                    ShellCaptureProtocol.CMD_START_GLOBAL_MEDIA,
                    -> if (acceptStart) {
                        ShellCaptureProtocol.encodeResponse(
                            ok = true,
                            muteHandling = AudioCaptureBackend.LocalMuteHandling.ISOLATED_APP_LOOPBACK.name,
                            status = "fake helper started",
                        )
                    } else {
                        ShellCaptureProtocol.encodeResponse(ok = false, error = "fake helper rejected start")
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
                if (!acceptStart) break
            }
        } finally {
            runCatching { pcm?.close() }
            runCatching { ctl?.close() }
        }
    }, "fake-loopback-helper").apply {
        isDaemon = true
        start()
    }

    @Test
    fun lateLaunchHandleAttachedAfterStartIsReleasedOnStop() {
        val app = RuntimeEnvironment.getApplication()
        val allowLaunchReturn = CountDownLatch(1)
        val launchReturned = CountDownLatch(1)
        val releasedCount = AtomicInteger(0)
        val running = AtomicBoolean(true)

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
                spawnFakeLoopbackHelper(ctlPort, pcmPort, tokenHex, acceptStart = true)
                // 故意等到主线程 start() 返回之后再交付 ActiveHandle，复现竞态 A
                assertTrue(allowLaunchReturn.await(3, TimeUnit.SECONDS))
                return ShellHelperLauncher.LaunchOutcome.Launched(
                    object : ShellHelperLauncher.ActiveHandle {
                        override fun release() {
                            releasedCount.incrementAndGet()
                        }
                    },
                ).also { launchReturned.countDown() }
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
                targetUid = 10123,
                keepLocalOutput = false,
            ),
            onPcmFrame = { _, _ -> },
            onFatalError = {},
        )
        assertTrue("Expected Started but got $started", started is AudioCaptureBackend.StartResult.Started)

        allowLaunchReturn.countDown()
        assertTrue(launchReturned.await(3, TimeUnit.SECONDS))
        // 等待点火守护线程完成 attach 调用后再 stop
        Thread.sleep(50L)
        assertEquals(0, releasedCount.get())

        running.set(false)
        backend.stop()
        assertEquals(1, releasedCount.get())
    }

    @Test
    fun lateLaunchHandleArrivingAfterStopIsImmediatelyReleased() {
        val app = RuntimeEnvironment.getApplication()
        val allowLaunchReturn = CountDownLatch(1)
        val releasedLatch = CountDownLatch(1)
        val releasedCount = AtomicInteger(0)
        val running = AtomicBoolean(true)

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
                spawnFakeLoopbackHelper(ctlPort, pcmPort, tokenHex, acceptStart = true)
                assertTrue(allowLaunchReturn.await(3, TimeUnit.SECONDS))
                return ShellHelperLauncher.LaunchOutcome.Launched(
                    object : ShellHelperLauncher.ActiveHandle {
                        override fun release() {
                            releasedCount.incrementAndGet()
                            releasedLatch.countDown()
                        }
                    },
                )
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
                targetUid = 10123,
                keepLocalOutput = false,
            ),
            onPcmFrame = { _, _ -> },
            onFatalError = {},
        )
        assertTrue("Expected Started but got $started", started is AudioCaptureBackend.StartResult.Started)

        // 先停止，再让点火线程晚到返回 ActiveHandle（复现竞态 B）
        running.set(false)
        backend.stop()
        allowLaunchReturn.countDown()

        assertTrue("Late ActiveHandle must be released immediately", releasedLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1, releasedCount.get())
    }

    @Test
    fun lateLaunchHandleArrivingAfterStartFailureIsImmediatelyReleased() {
        val app = RuntimeEnvironment.getApplication()
        val allowLaunchReturn = CountDownLatch(1)
        val releasedLatch = CountDownLatch(1)
        val releasedCount = AtomicInteger(0)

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
                spawnFakeLoopbackHelper(ctlPort, pcmPort, tokenHex, acceptStart = false)
                assertTrue(allowLaunchReturn.await(3, TimeUnit.SECONDS))
                return ShellHelperLauncher.LaunchOutcome.Launched(
                    object : ShellHelperLauncher.ActiveHandle {
                        override fun release() {
                            releasedCount.incrementAndGet()
                            releasedLatch.countDown()
                        }
                    },
                )
            }
        }

        val backend = ShellCaptureBackend(
            context = app,
            isSessionRunning = { true },
            onEvent = {},
            authMethod = ShellAuthMethod.SHIZUKU,
            launcher = launcher,
        )
        val result = backend.start(
            request = AudioCaptureBackend.CaptureRequest(
                scopeMode = CaptureScopeMode.SINGLE_APP,
                targetUid = 10123,
                keepLocalOutput = false,
            ),
            onPcmFrame = { _, _ -> },
            onFatalError = {},
        )
        assertTrue("Expected Failed but got $result", result is AudioCaptureBackend.StartResult.Failed)

        allowLaunchReturn.countDown()
        assertTrue("Late ActiveHandle after failure must be released immediately", releasedLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1, releasedCount.get())
    }
}
