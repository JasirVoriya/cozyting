package com.cozyting.app

import android.content.Context
import android.os.Looper
import com.cozyting.app.capture.AudioCaptureBackend
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.PackageIdentity
import com.cozyting.app.capture.PackageIdentityLookup
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.capture.SilenceRecoverySnapshot
import com.cozyting.app.capture.shell.ShellCaptureBackend
import com.cozyting.app.capture.shell.ShellCaptureProtocol
import com.cozyting.app.capture.shell.ShellHelperLauncher
import com.cozyting.app.ui.AppLanguage
import com.cozyting.app.ui.AppLocaleManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CastServiceHotSwitchHardeningTest {

    private val pkgMusic = "com.example.music"
    private val pkgVideo = "com.example.shortdrama"
    private val uidMusic = 10101
    private val uidVideo = 10102

    @Before
    fun setUp() {
        resetStatics()
    }

    @After
    fun tearDown() {
        resetStatics()
        AppLocaleManager.saveSelectedLanguage(RuntimeEnvironment.getApplication(), AppLanguage.SYSTEM)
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
        CastService.silenceRecoveryState = SilenceRecoverySnapshot()
        CastService.targetChangeListener = null
        CastService.clearActiveReceiverIps()
        CastService.clearRecentEventsForTest()
    }

    private fun identityLookupFor(pkg: String, uid: Int): PackageIdentityLookup = object : PackageIdentityLookup {
        override fun lookup(packageName: String): PackageIdentity? {
            if (packageName != pkg) return null
            return PackageIdentity(
                packageName = pkg,
                uid = uid,
                sharedUserId = null,
                packagesSharingUid = listOf(pkg),
                sameUser = true,
                signingCertSha256 = "a".repeat(64),
            )
        }
    }

    private fun startScriptedShellBackend(
        initialUid: Int,
        initialKeepLocal: Boolean,
        running: AtomicBoolean,
        restoreSucceeds: Boolean,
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
                                    muteHandling = AudioCaptureBackend.LocalMuteHandling.ISOLATED_APP_LOOPBACK.name,
                                    status = "started uid=${cmd.uid}",
                                )
                                ShellCaptureProtocol.CMD_UPDATE_UID -> {
                                    if (cmd.uid == initialUid && restoreSucceeds) {
                                        ShellCaptureProtocol.encodeResponse(
                                            ok = true,
                                            muteHandling = AudioCaptureBackend.LocalMuteHandling.ISOLATED_APP_LOOPBACK.name,
                                            status = "restored uid=$initialUid",
                                        )
                                    } else {
                                        ShellCaptureProtocol.encodeResponse(ok = false, error = "update_uid failed for ${cmd.uid}")
                                    }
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
                }, "fake-cast-shell-helper").apply {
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
    fun activeAudioUidMismatch_rejectsFailClosedAndSuppressesCandidateUid() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val hotSwitchCalls = AtomicInteger(0)
        val spyBackend = object : AudioCaptureBackend {
            override fun start(
                request: AudioCaptureBackend.CaptureRequest,
                onPcmFrame: (pcm: ByteArray, length: Int) -> Unit,
                onFatalError: (reasonZh: String) -> Unit,
            ): AudioCaptureBackend.StartResult = AudioCaptureBackend.StartResult.Failed("unused")

            override fun hotSwitchUid(newUid: Int, keepLocalOutput: Boolean): AudioCaptureBackend.StartResult {
                hotSwitchCalls.incrementAndGet()
                return AudioCaptureBackend.StartResult.Failed("must not be called")
            }

            override fun stop() {}
        }

        CastService.running.set(true)
        CastService.source = "app"
        CastService.activeEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = pkgMusic
        CastService.targetLabel = "Music"
        service.packageIdentityLookupForTest = identityLookupFor(pkgVideo, uidVideo)
        service.setCaptureBackendForTest(spyBackend, uid = uidMusic, keepLocalOutput = false)

        val clonedCandidateUid = 99910102
        service.hotSwitchCaptureTarget(
            newPackage = pkgVideo,
            newLabel = "ShortDrama",
            trigger = CastService.HotSwitchTrigger.ACTIVE_AUDIO_UID,
            candidateUid = clonedCandidateUid,
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, hotSwitchCalls.get())
        assertTrue(CastService.running.get())
        assertEquals(pkgMusic, CastService.targetPackage)
        assertTrue(
            "Candidate UID $clonedCandidateUid must be suppressed after UID mismatch rejection",
            clonedCandidateUid in service.activeAudioUidSelector.suppressedUidsSnapshot(),
        )
        assertTrue(
            "Expected UID_MISMATCH log in events, got ${CastService.recentEventsSnapshot()}",
            CastService.recentEventsSnapshot().any { it.contains("UID_MISMATCH") },
        )

        controller.destroy()
    }

    @Test
    fun shellHotSwitchFailureWithSuccessfulRestore_preservesCastAndSuppressesFailedUid() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val running = AtomicBoolean(true)
        val backend = startScriptedShellBackend(
            initialUid = uidMusic,
            initialKeepLocal = false,
            running = running,
            restoreSucceeds = true,
        )

        try {
            CastService.running.set(true)
            CastService.handle = 0L
            CastService.source = "app"
            CastService.activeEngineMode = CaptureEngineMode.WIRELESS_DEBUG
            CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
            CastService.targetPackage = pkgMusic
            CastService.targetLabel = "Music"
            service.packageIdentityLookupForTest = identityLookupFor(pkgVideo, uidVideo)
            service.setCaptureBackendForTest(backend, uid = uidMusic, keepLocalOutput = false)

            service.hotSwitchCaptureTarget(
                newPackage = pkgVideo,
                newLabel = "ShortDrama",
                trigger = CastService.HotSwitchTrigger.ACTIVE_AUDIO_UID,
                candidateUid = uidVideo,
            )
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue("Cast must remain active when original UID restore succeeds", CastService.running.get())
            assertEquals(pkgMusic, CastService.targetPackage)
            assertEquals("", CastService.lastFailMessage)
            assertEquals(uidMusic, backend.currentUidForTest())
            assertTrue(
                "Failed candidate UID $uidVideo must be suppressed to avoid 500ms retry loop",
                uidVideo in service.activeAudioUidSelector.suppressedUidsSnapshot(),
            )
        } finally {
            running.set(false)
            backend.stop()
            controller.destroy()
        }
    }

    @Test
    fun shellHotSwitchFailureWithFailedRestore_stopsCastFailClosed() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val running = AtomicBoolean(true)
        val backend = startScriptedShellBackend(
            initialUid = uidMusic,
            initialKeepLocal = false,
            running = running,
            restoreSucceeds = false,
        )

        try {
            CastService.running.set(true)
            CastService.handle = 0L
            CastService.source = "app"
            CastService.activeEngineMode = CaptureEngineMode.WIRELESS_DEBUG
            CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
            CastService.targetPackage = pkgMusic
            CastService.targetLabel = "Music"
            service.packageIdentityLookupForTest = identityLookupFor(pkgVideo, uidVideo)
            service.setCaptureBackendForTest(backend, uid = uidMusic, keepLocalOutput = false)

            service.hotSwitchCaptureTarget(
                newPackage = pkgVideo,
                newLabel = "ShortDrama",
                trigger = CastService.HotSwitchTrigger.ACTIVE_AUDIO_UID,
                candidateUid = uidVideo,
            )
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse("Cast must stop Fail-Closed when original UID restore also fails", CastService.running.get())
            assertTrue("Expected failure message recorded", CastService.lastFailMessage.isNotBlank())
        } finally {
            running.set(false)
            backend.stop()
            controller.destroy()
        }
    }
}
