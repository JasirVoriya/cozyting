package com.cozyting.app.capture.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WirelessAdbDiscoveryFallbackTest {
    @Test
    fun fallsBackFromStaleRefusedPortToLivePortInSameBurst() {
        val attemptedPorts = CopyOnWriteArrayList<Int>()
        val sourceClosed = AtomicBoolean(false)
        val stalePort = 40101
        val livePort = 40200

        val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
            timeoutMs = 2_000L,
            fallbackWaitAfterFailureMs = 800L,
            startSource = { onFound ->
                val emitter = Thread({
                    onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", stalePort, "adb-stale"))
                    Thread.sleep(15L)
                    onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", livePort, "adb-live"))
                }, "test-nsd-burst")
                emitter.start()
                AutoCloseable {
                    sourceClosed.set(true)
                    emitter.interrupt()
                }
            },
            onAttempting = { ep -> attemptedPorts.add(ep.port) },
            attempt = { ep ->
                if (ep.port == stalePort) {
                    WirelessAdbShellClient.classifyException(ConnectException("ECONNREFUSED (Connection refused)"))
                } else {
                    WirelessAdbShellClient.ShellResult.Ok("uid=2000(shell)")
                }
            },
        )

        assertTrue(sourceClosed.get())
        assertTrue("Expected Connected, got $outcome", outcome is WirelessAdbDiscovery.ShellDiscoveryResult.Connected)
        val connected = outcome as WirelessAdbDiscovery.ShellDiscoveryResult.Connected
        assertEquals(livePort, connected.endpoint.port)
        assertEquals("uid=2000(shell)", connected.result.output)
        assertEquals(1, connected.failedAttempts)
        assertEquals(listOf(stalePort, livePort), attemptedPorts)
    }

    @Test
    fun fallsBackOverRealLoopbackSocketsFromClosedPortToLiveAdbServer() {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val livePort = server.localPort
        val serverThread = Thread({
            server.use { srv ->
                srv.soTimeout = 3_000
                srv.accept().use { client ->
                    client.soTimeout = 3_000
                    val cnxn = WirelessAdbShellClient.AdbPacket.readFrom(client.inputStream)
                    assertEquals(WirelessAdbShellClient.A_CNXN, cnxn.command)
                    client.outputStream.write(
                        WirelessAdbShellClient.AdbPacket(
                            command = WirelessAdbShellClient.A_CNXN,
                            arg0 = WirelessAdbShellClient.A_VERSION,
                            arg1 = WirelessAdbShellClient.MAX_DATA,
                            payload = "device::\u0000".toByteArray(Charsets.US_ASCII),
                        ).encode(),
                    )
                    client.outputStream.flush()

                    val open = WirelessAdbShellClient.AdbPacket.readFrom(client.inputStream)
                    assertEquals(WirelessAdbShellClient.A_OPEN, open.command)
                    val remoteId = 7
                    client.outputStream.write(
                        WirelessAdbShellClient.AdbPacket(
                            command = WirelessAdbShellClient.A_OKAY,
                            arg0 = remoteId,
                            arg1 = open.arg0,
                        ).encode(),
                    )
                    client.outputStream.write(
                        WirelessAdbShellClient.AdbPacket(
                            command = WirelessAdbShellClient.A_WRTE,
                            arg0 = remoteId,
                            arg1 = open.arg0,
                            payload = "uid=2000(shell)\n".toByteArray(Charsets.UTF_8),
                        ).encode(),
                    )
                    client.outputStream.flush()

                    val wrteAck = WirelessAdbShellClient.AdbPacket.readFrom(client.inputStream)
                    assertEquals(WirelessAdbShellClient.A_OKAY, wrteAck.command)

                    client.outputStream.write(
                        WirelessAdbShellClient.AdbPacket(
                            command = WirelessAdbShellClient.A_CLSE,
                            arg0 = remoteId,
                            arg1 = open.arg0,
                        ).encode(),
                    )
                    client.outputStream.flush()
                }
            }
        }, "test-adb-live-server")
        serverThread.start()

        try {
            val identity = AdbCrypto.generateIdentity("CozyTingFallbackTest")
            val attemptedPorts = CopyOnWriteArrayList<Int>()
            val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
                timeoutMs = 2_500L,
                fallbackWaitAfterFailureMs = 1_000L,
                startSource = { onFound ->
                    onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", closedPort, "adb-stale"))
                    onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", livePort, "adb-live"))
                    AutoCloseable {}
                },
                onAttempting = { ep -> attemptedPorts.add(ep.port) },
                attempt = { ep ->
                    WirelessAdbShellClient.runShellCommand(ep.host, ep.port, identity, "id", timeoutMs = 2_500)
                },
            )

            assertTrue("Expected Connected, got $outcome", outcome is WirelessAdbDiscovery.ShellDiscoveryResult.Connected)
            val connected = outcome as WirelessAdbDiscovery.ShellDiscoveryResult.Connected
            assertEquals(livePort, connected.endpoint.port)
            assertEquals("uid=2000(shell)", connected.result.output)
            assertEquals(1, connected.failedAttempts)
            assertEquals(listOf(closedPort, livePort), attemptedPorts)
        } finally {
            serverThread.join(3_000)
            runCatching { server.close() }
        }
    }

    @Test
    fun connectsImmediatelyWhenFirstCandidateSucceedsWithoutSettleDelay() {
        val sourceClosed = AtomicBoolean(false)
        val startNs = System.nanoTime()

        val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
            timeoutMs = 3_500L,
            fallbackWaitAfterFailureMs = 2_000L,
            startSource = { onFound ->
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40200, "adb-live"))
                AutoCloseable { sourceClosed.set(true) }
            },
            attempt = { WirelessAdbShellClient.ShellResult.Ok("uid=2000(shell)") },
        )

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue(sourceClosed.get())
        assertTrue(outcome is WirelessAdbDiscovery.ShellDiscoveryResult.Connected)
        assertEquals(0, (outcome as WirelessAdbDiscovery.ShellDiscoveryResult.Connected).failedAttempts)
        assertTrue("Happy path should not sleep for settle window (elapsed=${elapsedMs}ms)", elapsedMs < 500L)
    }

    @Test
    fun reportsCleanErrorWhenAllCandidatesFail() {
        val sourceClosed = AtomicBoolean(false)
        val attemptedPorts = CopyOnWriteArrayList<Int>()

        val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
            timeoutMs = 500L,
            fallbackWaitAfterFailureMs = 60L,
            startSource = { onFound ->
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40101, "adb-stale-1"))
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40102, "adb-stale-2"))
                AutoCloseable { sourceClosed.set(true) }
            },
            onAttempting = { ep -> attemptedPorts.add(ep.port) },
            attempt = { ep ->
                WirelessAdbShellClient.classifyException(ConnectException("Connection refused: ${ep.port}"))
            },
        )

        assertTrue(sourceClosed.get())
        assertEquals(listOf(40101, 40102), attemptedPorts)
        assertTrue("Expected Failed, got $outcome", outcome is WirelessAdbDiscovery.ShellDiscoveryResult.Failed)
        val failed = outcome as WirelessAdbDiscovery.ShellDiscoveryResult.Failed
        assertEquals(WirelessAdbShellClient.ErrorKind.CONNECTION_FAILED, failed.error.kind)
        assertEquals(2, failed.attemptedCount)
        assertTrue(failed.error.detail?.contains("Connection refused") == true)
    }

    @Test
    fun stopsImmediatelyOnCertUntrustedWithoutOverwritingFromLaterStaleEndpoint() {
        val attemptedPorts = CopyOnWriteArrayList<Int>()

        val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
            timeoutMs = 2_000L,
            fallbackWaitAfterFailureMs = 800L,
            startSource = { onFound ->
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40200, "adb-live"))
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40101, "adb-stale"))
                AutoCloseable {}
            },
            onAttempting = { ep -> attemptedPorts.add(ep.port) },
            attempt = { ep ->
                if (ep.port == 40200) {
                    WirelessAdbShellClient.ShellResult.Error(
                        messageZh = "无线调试配对证书已失效或未被系统信任，请前往配置向导重新配对",
                        kind = WirelessAdbShellClient.ErrorKind.CERT_UNTRUSTED,
                        detail = "SSLV3_ALERT_CERTIFICATE_UNKNOWN",
                    )
                } else {
                    WirelessAdbShellClient.classifyException(ConnectException("Connection refused"))
                }
            },
        )

        assertEquals(listOf(40200), attemptedPorts)
        assertTrue(outcome is WirelessAdbDiscovery.ShellDiscoveryResult.Failed)
        val failed = outcome as WirelessAdbDiscovery.ShellDiscoveryResult.Failed
        assertEquals(WirelessAdbShellClient.ErrorKind.CERT_UNTRUSTED, failed.error.kind)
        assertEquals(40200, failed.endpoint.port)
        assertEquals(1, failed.attemptedCount)
    }

    @Test
    fun preservesCertUntrustedWhenSecondCandidateRepliesAuthAfterStaleRefusal() {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val authPort = server.localPort
        val serverThread = Thread({
            server.use { srv ->
                srv.soTimeout = 3_000
                srv.accept().use { client ->
                    client.soTimeout = 3_000
                    val req = WirelessAdbShellClient.AdbPacket.readFrom(client.inputStream)
                    assertEquals(WirelessAdbShellClient.A_CNXN, req.command)
                    client.outputStream.write(
                        WirelessAdbShellClient.AdbPacket(
                            command = WirelessAdbShellClient.A_AUTH,
                            arg0 = 1,
                            arg1 = 0,
                            payload = ByteArray(20) { it.toByte() },
                        ).encode(),
                    )
                    client.outputStream.flush()
                }
            }
        }, "test-adb-auth-server")
        serverThread.start()

        try {
            val identity = AdbCrypto.generateIdentity("CozyTingCertTest")
            val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
                timeoutMs = 2_500L,
                fallbackWaitAfterFailureMs = 1_000L,
                startSource = { onFound ->
                    onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", closedPort, "adb-stale"))
                    onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", authPort, "adb-live"))
                    AutoCloseable {}
                },
                attempt = { ep ->
                    WirelessAdbShellClient.runShellCommand(ep.host, ep.port, identity, "id", timeoutMs = 2_500)
                },
            )

            assertTrue(outcome is WirelessAdbDiscovery.ShellDiscoveryResult.Failed)
            val failed = outcome as WirelessAdbDiscovery.ShellDiscoveryResult.Failed
            assertEquals(WirelessAdbShellClient.ErrorKind.CERT_UNTRUSTED, failed.error.kind)
            assertEquals("A_AUTH", failed.error.detail)
            assertEquals(authPort, failed.endpoint.port)
            assertEquals(2, failed.attemptedCount)
        } finally {
            serverThread.join(3_000)
            runCatching { server.close() }
        }
    }

    @Test
    fun prefersHandshakeIncompleteOverLaterConnectionRefusedWhenAllFail() {
        val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
            timeoutMs = 500L,
            fallbackWaitAfterFailureMs = 60L,
            startSource = { onFound ->
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40200, "adb-1"))
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40101, "adb-2"))
                AutoCloseable {}
            },
            attempt = { ep ->
                if (ep.port == 40200) {
                    WirelessAdbShellClient.ShellResult.Error(
                        messageZh = "无线 ADB 握手未完成",
                        kind = WirelessAdbShellClient.ErrorKind.HANDSHAKE_INCOMPLETE,
                    )
                } else {
                    WirelessAdbShellClient.classifyException(ConnectException("Connection refused"))
                }
            },
        )

        assertTrue(outcome is WirelessAdbDiscovery.ShellDiscoveryResult.Failed)
        val failed = outcome as WirelessAdbDiscovery.ShellDiscoveryResult.Failed
        assertEquals(WirelessAdbShellClient.ErrorKind.HANDSHAKE_INCOMPLETE, failed.error.kind)
        assertEquals(40200, failed.endpoint.port)
        assertEquals(2, failed.attemptedCount)
    }

    @Test
    fun deduplicatesRepeatedHostPortWhileAllowingUpdatedPortForSameServiceName() {
        val attemptedPorts = CopyOnWriteArrayList<Int>()

        val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
            timeoutMs = 1_500L,
            fallbackWaitAfterFailureMs = 300L,
            startSource = { onFound ->
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40101, "adb-device-0001"))
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40101, "adb-device-0001"))
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40200, "adb-device-0001"))
                AutoCloseable {}
            },
            onAttempting = { ep -> attemptedPorts.add(ep.port) },
            attempt = { ep ->
                if (ep.port == 40101) {
                    WirelessAdbShellClient.classifyException(ConnectException("Connection refused"))
                } else {
                    WirelessAdbShellClient.ShellResult.Ok("uid=2000(shell)")
                }
            },
        )

        assertEquals(listOf(40101, 40200), attemptedPorts)
        assertTrue(outcome is WirelessAdbDiscovery.ShellDiscoveryResult.Connected)
        assertEquals(40200, (outcome as WirelessAdbDiscovery.ShellDiscoveryResult.Connected).endpoint.port)
    }

    @Test
    fun returnsNoServiceFoundWhenNoCandidatesArriveBeforeTimeout() {
        val sourceClosed = AtomicBoolean(false)
        val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
            timeoutMs = 80L,
            fallbackWaitAfterFailureMs = 40L,
            startSource = { AutoCloseable { sourceClosed.set(true) } },
            attempt = { error("attempt should not be called when no candidates arrive") },
        )

        assertTrue(sourceClosed.get())
        assertEquals(WirelessAdbDiscovery.ShellDiscoveryResult.NoServiceFound, outcome)
    }

    @Test
    fun respectsMaxCandidatesCapAndIgnoresInvalidEndpoints() {
        val attemptedPorts = CopyOnWriteArrayList<Int>()
        val outcome = WirelessAdbDiscovery.discoverAndRunShellWithSource(
            timeoutMs = 500L,
            fallbackWaitAfterFailureMs = 60L,
            maxCandidates = 3,
            startSource = { onFound ->
                onFound(WirelessAdbDiscovery.Endpoint("", 40001, "blank-host"))
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 0, "port-zero"))
                onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", 70000, "port-overflow"))
                for (p in 41001..41005) {
                    onFound(WirelessAdbDiscovery.Endpoint("127.0.0.1", p, "adb-$p"))
                }
                AutoCloseable {}
            },
            onAttempting = { ep -> attemptedPorts.add(ep.port) },
            attempt = { ep ->
                WirelessAdbShellClient.classifyException(ConnectException("Connection refused: ${ep.port}"))
            },
        )

        assertEquals(listOf(41001, 41002, 41003), attemptedPorts)
        assertTrue(outcome is WirelessAdbDiscovery.ShellDiscoveryResult.Failed)
        assertEquals(3, (outcome as WirelessAdbDiscovery.ShellDiscoveryResult.Failed).attemptedCount)
    }

    @Test
    fun toLocalEndpointOrNullEnforcesStrictLocalIpFiltering() {
        val localIps = setOf("127.0.0.1", "192.0.2.10")

        val loopback = WirelessAdbDiscovery.toLocalEndpointOrNull("127.0.0.1", 40200, "adb-local", localIps)
        assertEquals(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40200, "adb-local"), loopback)

        val localIface = WirelessAdbDiscovery.toLocalEndpointOrNull("192.0.2.10", 40200, "adb-iface", localIps)
        assertEquals(WirelessAdbDiscovery.Endpoint("127.0.0.1", 40200, "adb-iface"), localIface)

        assertNull(WirelessAdbDiscovery.toLocalEndpointOrNull("198.51.100.20", 40200, "adb-other-phone", localIps))
        assertNull(WirelessAdbDiscovery.toLocalEndpointOrNull("203.0.113.5", 40200, "adb-remote", localIps))
        assertNull(WirelessAdbDiscovery.toLocalEndpointOrNull(null, 40200, "adb-null", localIps))
        assertNull(WirelessAdbDiscovery.toLocalEndpointOrNull("", 40200, "adb-empty", localIps))
        assertNull(WirelessAdbDiscovery.toLocalEndpointOrNull("127.0.0.1", 0, "adb-zero", localIps))
        assertNull(WirelessAdbDiscovery.toLocalEndpointOrNull("127.0.0.1", 65536, "adb-high", localIps))
    }
}
