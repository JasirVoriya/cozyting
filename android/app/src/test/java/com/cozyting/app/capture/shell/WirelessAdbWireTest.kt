package com.cozyting.app.capture.shell

import com.cozyting.app.MainActivity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLProtocolException

class WirelessAdbWireTest {
    @Test
    fun adbPacketEncodesAndDecodesHeaderMagicAndPayload() {
        val payload = "host::features=shell_v2,cmd\u0000".toByteArray(Charsets.US_ASCII)
        val pkt = WirelessAdbShellClient.AdbPacket(
            command = WirelessAdbShellClient.A_CNXN,
            arg0 = WirelessAdbShellClient.A_VERSION,
            arg1 = WirelessAdbShellClient.MAX_DATA,
            payload = payload,
        )
        val raw = pkt.encode()
        assertEquals(WirelessAdbShellClient.HEADER_SIZE + payload.size, raw.size)

        val parsed = WirelessAdbShellClient.AdbPacket.readFrom(ByteArrayInputStream(raw))
        assertEquals(WirelessAdbShellClient.A_CNXN, parsed.command)
        assertEquals(WirelessAdbShellClient.A_VERSION, parsed.arg0)
        assertEquals(WirelessAdbShellClient.MAX_DATA, parsed.arg1)
        assertArrayEquals(payload, parsed.payload)
    }

    @Test
    fun adbPacketRejectsCorruptedMagic() {
        val pkt = WirelessAdbShellClient.AdbPacket(
            command = WirelessAdbShellClient.A_STLS,
            arg0 = WirelessAdbShellClient.A_STLS_VERSION,
            arg1 = 0,
        )
        val raw = pkt.encode()
        raw[20] = (raw[20].toInt() xor 0xff).toByte()
        var threw = false
        try {
            WirelessAdbShellClient.AdbPacket.readFrom(ByteArrayInputStream(raw))
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun buildServiceDestinationDefaultsToNonPtyExec() {
        assertEquals("exec:id\u0000", WirelessAdbShellClient.buildServiceDestination("id"))
        assertEquals("shell:id\u0000", WirelessAdbShellClient.buildServiceDestination("id", useExec = false))
    }

    @Test
    fun classifyExceptionDetectsBoringSslCertificateUnknown() {
        val rawMsg =
            "Read error: ssl=0x0: Failure in SSL library, usually a protocol error " +
                "error:10000416:SSL routines:OPENSSL_internal:SSLV3_ALERT_CERTIFICATE_UNKNOWN"
        val err = WirelessAdbShellClient.classifyException(SSLProtocolException(rawMsg))
        assertEquals(WirelessAdbShellClient.ErrorKind.CERT_UNTRUSTED, err.kind)
        assertFalse(
            "User-facing message should not dump raw BoringSSL alert string",
            err.messageZh.contains("SSLV3_ALERT_CERTIFICATE_UNKNOWN"),
        )
        assertEquals(rawMsg, err.detail)
    }

    @Test
    fun classifyExceptionDetectsCertRejectionInCauseChain() {
        val samples = listOf<Throwable>(
            IOException("socket read failed", SSLHandshakeException("Received fatal alert: BAD_CERTIFICATE")),
            RuntimeException("wrapped", IOException("outer", SSLException("TLSV1_ALERT_UNKNOWN_CA"))),
            SSLException("OPENSSL_internal:SSLV3_ALERT_CERTIFICATE_REVOKED"),
            IOException("wrapped", SSLException("CERT_REVOKED")),
            SSLHandshakeException("Received fatal alert: certificate_expired"),
            SSLHandshakeException("TLSV13_ALERT_CERTIFICATE_REQUIRED"),
            SSLException("Received fatal alert: certificate unknown"),
        )
        for (ex in samples) {
            val err = WirelessAdbShellClient.classifyException(ex)
            assertEquals(
                "Expected CERT_UNTRUSTED for ${ex.javaClass.simpleName}: ${ex.message}",
                WirelessAdbShellClient.ErrorKind.CERT_UNTRUSTED,
                err.kind,
            )
        }
    }

    @Test
    fun classifyExceptionKeepsNonCertConnectionFailuresAsConnectionFailed() {
        val samples = listOf<Throwable>(
            SocketTimeoutException("Read timed out"),
            ConnectException("Connection refused"),
            SSLException("Connection reset by peer"),
            IOException("EOF"),
        )
        for (ex in samples) {
            val err = WirelessAdbShellClient.classifyException(ex)
            assertEquals(
                "Expected CONNECTION_FAILED for ${ex.javaClass.simpleName}: ${ex.message}",
                WirelessAdbShellClient.ErrorKind.CONNECTION_FAILED,
                err.kind,
            )
            assertFalse(WirelessAdbShellClient.isCertUntrustedException(ex))
        }
    }

    @Test
    fun isCertUntrustedExceptionHandlesCyclicCauseChainSafely() {
        val a = IOException("outer")
        val b = SSLException("connection reset", a)
        a.initCause(b)
        assertFalse(WirelessAdbShellClient.isCertUntrustedException(a))
    }

    @Test
    fun runShellCommandClassifiesAuthResponseAsCertUntrusted() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverThread = Thread {
            server.use { srv ->
                srv.soTimeout = 3_000
                srv.accept().use { client ->
                    client.soTimeout = 3_000
                    val req = WirelessAdbShellClient.AdbPacket.readFrom(client.inputStream)
                    assertEquals(WirelessAdbShellClient.A_CNXN, req.command)
                    val authReply = WirelessAdbShellClient.AdbPacket(
                        command = WirelessAdbShellClient.A_AUTH,
                        arg0 = 1,
                        arg1 = 0,
                        payload = ByteArray(20) { it.toByte() },
                    )
                    client.outputStream.write(authReply.encode())
                    client.outputStream.flush()
                }
            }
        }
        serverThread.start()
        try {
            val identity = AdbCrypto.generateIdentity("CozyTingWireTest")
            val res = WirelessAdbShellClient.runShellCommand("127.0.0.1", port, identity, "id", timeoutMs = 3_000)
            assertTrue("Expected Error result on A_AUTH", res is WirelessAdbShellClient.ShellResult.Error)
            val err = res as WirelessAdbShellClient.ShellResult.Error
            assertEquals(WirelessAdbShellClient.ErrorKind.CERT_UNTRUSTED, err.kind)
            assertEquals("A_AUTH", err.detail)
        } finally {
            serverThread.join(3_000)
            runCatching { server.close() }
        }
    }

    @Test
    fun classifyWirelessRecoveryRecognizesWirelessAdbAndCertErrorsAcrossLocales() {
        assertEquals(
            MainActivity.WirelessRecoveryKind.REPAIR_CERT_UNTRUSTED,
            MainActivity.classifyWirelessRecovery("无线调试配对证书已失效或未被系统信任，请前往配置向导重新配对"),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.REPAIR_CERT_UNTRUSTED,
            MainActivity.classifyWirelessRecovery("Wireless Debugging pairing certificate expired or is no longer trusted."),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.REPAIR_CERT_UNTRUSTED,
            MainActivity.classifyWirelessRecovery("ワイヤレスデバッグのペアリング証明書が期限切れか信頼されていません。"),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.REPAIR_CERT_UNTRUSTED,
            MainActivity.classifyWirelessRecovery("无线 ADB 连接失败：SSLV3_ALERT_CERTIFICATE_UNKNOWN"),
        )

        assertEquals(
            MainActivity.WirelessRecoveryKind.REENABLE_WIRELESS_DEBUG,
            MainActivity.classifyWirelessRecovery("无线 ADB 连接失败：Connection refused"),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.REENABLE_WIRELESS_DEBUG,
            MainActivity.classifyWirelessRecovery("Wireless ADB connection failed: Connection refused"),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.REENABLE_WIRELESS_DEBUG,
            MainActivity.classifyWirelessRecovery("ワイヤレス ADB 接続に失敗しました：Connection refused"),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.REENABLE_WIRELESS_DEBUG,
            MainActivity.classifyWirelessRecovery("Silent Capture Helper handshake failed"),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.REENABLE_WIRELESS_DEBUG,
            MainActivity.classifyWirelessRecovery("サイレントキャプチャエンジンの起動に失敗しました"),
        )

        assertEquals(
            MainActivity.WirelessRecoveryKind.NONE,
            MainActivity.classifyWirelessRecovery(""),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.NONE,
            MainActivity.classifyWirelessRecovery("Speaker 192.0.2.10 unreachable"),
        )
    }
}
