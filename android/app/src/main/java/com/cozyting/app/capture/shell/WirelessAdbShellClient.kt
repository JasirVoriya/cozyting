package com.cozyting.app.capture.shell

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/**
 * 极简 AOSP 无线 ADB TLS 客户端（仅覆盖连接认证与单次 `shell:` 点火命令，零额外 native 库）。
 */
object WirelessAdbShellClient {
    const val A_CNXN = 0x4E584E43 // "CNXN"
    const val A_AUTH = 0x48545541 // "AUTH"
    const val A_OPEN = 0x4E45504F // "OPEN"
    const val A_OKAY = 0x59414B4F // "OKAY"
    const val A_CLSE = 0x45534C43 // "CLSE"
    const val A_WRTE = 0x45545257 // "WRTE"
    const val A_STLS = 0x534C5453 // "STLS"

    const val A_VERSION = 0x01000001
    const val A_STLS_VERSION = 0x01000000
    const val MAX_DATA = 1024 * 1024
    const val HEADER_SIZE = 24

    data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray = ByteArray(0),
    ) {
        fun encode(): ByteArray {
            val bb = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(command)
            bb.putInt(arg0)
            bb.putInt(arg1)
            bb.putInt(payload.size)
            bb.putInt(checksum(payload))
            bb.putInt(command xor -1)
            bb.put(payload)
            return bb.array()
        }

        companion object {
            fun checksum(data: ByteArray): Int {
                var sum = 0
                for (b in data) sum += b.toInt() and 0xff
                return sum
            }

            fun readFrom(input: InputStream): AdbPacket {
                val dis = DataInputStream(input)
                val hdr = ByteArray(HEADER_SIZE)
                dis.readFully(hdr)
                val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val cmd = bb.int
                val arg0 = bb.int
                val arg1 = bb.int
                val len = bb.int
                bb.int // checksum（A_VERSION >= 0x01000001 允许省略，保持宽容解析）
                val magic = bb.int
                require(magic == (cmd xor -1)) {
                    "ADB 包 magic 校验失败：cmd=0x${cmd.toUInt().toString(16)}"
                }
                require(len in 0..MAX_DATA) { "非法 ADB 载荷长度：$len" }
                val data = ByteArray(len)
                if (len > 0) dis.readFully(data)
                return AdbPacket(cmd, arg0, arg1, data)
            }
        }
    }

    enum class ErrorKind {
        CERT_UNTRUSTED,
        HANDSHAKE_INCOMPLETE,
        CONNECTION_FAILED,
    }

    sealed class ShellResult {
        data class Ok(val output: String) : ShellResult()
        data class Error(
            val messageZh: String,
            val cause: Throwable? = null,
            val kind: ErrorKind = ErrorKind.CONNECTION_FAILED,
            val detail: String? = null,
        ) : ShellResult()
    }

    private val CERT_UNTRUSTED_ALERT_MARKERS = listOf(
        "SSLV3_ALERT_CERTIFICATE_UNKNOWN",
        "CERTIFICATE_UNKNOWN",
        "SSLV3_ALERT_BAD_CERTIFICATE",
        "BAD_CERTIFICATE",
        "TLSV1_ALERT_UNKNOWN_CA",
        "UNKNOWN_CA",
        "SSLV3_ALERT_CERTIFICATE_REVOKED",
        "CERTIFICATE_REVOKED",
        "CERT_REVOKED",
        "SSLV3_ALERT_CERTIFICATE_EXPIRED",
        "CERTIFICATE_EXPIRED",
        "CERT_EXPIRED",
        "TLSV13_ALERT_CERTIFICATE_REQUIRED",
        "CERTIFICATE_REQUIRED",
        "SSLV3_ALERT_UNSUPPORTED_CERTIFICATE",
        "UNSUPPORTED_CERTIFICATE",
    )

    private val CERT_UNTRUSTED_SSL_SPACED_MARKERS = listOf(
        "certificate unknown",
        "bad certificate",
        "unknown ca",
        "certificate revoked",
        "certificate expired",
        "certificate required",
        "unsupported certificate",
    )

    internal fun containsCertUntrustedMarker(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return CERT_UNTRUSTED_ALERT_MARKERS.any { text.contains(it, ignoreCase = true) }
    }

    internal fun isCertUntrustedException(throwable: Throwable?): Boolean {
        if (throwable == null) return false
        val visited = HashSet<Throwable>(8)
        var hasSslInChain = false
        var cur: Throwable? = throwable
        var depth = 0
        while (cur != null && depth < 16 && visited.add(cur)) {
            if (cur is SSLException || cur is CertificateException) {
                hasSslInChain = true
            }
            if (containsCertUntrustedMarker(cur.message)) {
                return true
            }
            cur = cur.cause
            depth++
        }
        if (!hasSslInChain) return false
        visited.clear()
        cur = throwable
        depth = 0
        while (cur != null && depth < 16 && visited.add(cur)) {
            val msg = cur.message
            if (!msg.isNullOrBlank() && CERT_UNTRUSTED_SSL_SPACED_MARKERS.any { msg.contains(it, ignoreCase = true) }) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    internal fun classifyException(e: Throwable): ShellResult.Error {
        val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        return if (isCertUntrustedException(e)) {
            ShellResult.Error(
                messageZh = "无线调试配对证书已失效或未被系统信任，请前往配置向导重新配对",
                cause = e,
                kind = ErrorKind.CERT_UNTRUSTED,
                detail = detail,
            )
        } else {
            ShellResult.Error(
                messageZh = "无线 ADB 连接失败：$detail",
                cause = e,
                kind = ErrorKind.CONNECTION_FAILED,
                detail = detail,
            )
        }
    }

    /**
     * 构造 ADB `A_OPEN` 目标服务串：
     * - `exec:<cmd>`（API 21+ 原生支持，非 PTY 裸流，避免 PTY 退出时触发 `SIGHUP` 或 `\r\n` 改写）；
     * - `shell:<cmd>`（兼容回退路径）。
     */
    fun buildServiceDestination(command: String, useExec: Boolean = true): String =
        if (useExec) "exec:$command\u0000" else "shell:$command\u0000"

    /**
     * 连接本机无线调试端口，通过 `A_STLS` 升级 TLS 1.3 并执行一条命令。
     * 用于连接测试（如 `id`）或点火拉起 `app_process` 后台采集 Helper。
     */
    fun runShellCommand(
        host: String,
        port: Int,
        identity: AdbCrypto.AdbIdentity,
        command: String,
        timeoutMs: Int = 6_000,
        useExec: Boolean = true,
    ): ShellResult {
        var rawSocket: Socket? = null
        var tlsSocket: SSLSocket? = null
        return try {
            val sock = Socket()
            rawSocket = sock
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            sock.soTimeout = timeoutMs

            var input: InputStream = sock.inputStream
            var output: OutputStream = sock.outputStream

            // 1. 发送初始 CNXN
            val cnxnBanner = "host::features=shell_v2,cmd\u0000".toByteArray(Charsets.US_ASCII)
            writePacket(output, AdbPacket(A_CNXN, A_VERSION, MAX_DATA, cnxnBanner))

            // 2. 处理 A_STLS 升级或直接收到 A_CNXN
            var connected = false
            for (step in 0 until 4) {
                val pkt = AdbPacket.readFrom(input)
                when (pkt.command) {
                    A_STLS -> {
                        writePacket(output, AdbPacket(A_STLS, A_STLS_VERSION, 0))
                        val sslCtx = WirelessAdbPairingClient.buildAdbTlsContext(identity)
                        val upgraded = (sslCtx.socketFactory.createSocket(sock, host, port, true) as SSLSocket).apply {
                            enabledProtocols = arrayOf("TLSv1.3")
                            useClientMode = true
                            soTimeout = timeoutMs
                        }
                        tlsSocket = upgraded
                        upgraded.startHandshake()
                        input = upgraded.inputStream
                        output = upgraded.outputStream
                    }
                    A_CNXN -> {
                        connected = true
                        break
                    }
                    A_AUTH -> {
                        return ShellResult.Error(
                            messageZh = "无线调试配对证书已失效或未被系统信任，请前往配置向导重新配对",
                            kind = ErrorKind.CERT_UNTRUSTED,
                            detail = "A_AUTH",
                        )
                    }
                }
            }
            if (!connected) {
                return ShellResult.Error(
                    messageZh = "无线 ADB 握手未完成，请确认「无线调试」已开启",
                    kind = ErrorKind.HANDSHAKE_INCOMPLETE,
                )
            }

            // 3. 打开 exec:<command>（非 PTY 裸流）或 shell:<command> 流
            val localId = 1
            val dest = buildServiceDestination(command, useExec).toByteArray(Charsets.UTF_8)
            writePacket(output, AdbPacket(A_OPEN, localId, 0, dest))

            var remoteId = 0
            val outBuf = ByteArrayOutputStream()
            while (true) {
                val pkt = AdbPacket.readFrom(input)
                when (pkt.command) {
                    A_OKAY -> {
                        if (pkt.arg1 == localId) remoteId = pkt.arg0
                    }
                    A_WRTE -> {
                        if (pkt.arg1 == localId) {
                            if (remoteId == 0) remoteId = pkt.arg0
                            outBuf.write(pkt.payload)
                            writePacket(output, AdbPacket(A_OKAY, localId, remoteId))
                        }
                    }
                    A_CLSE -> {
                        if (pkt.arg1 == localId) {
                            if (remoteId == 0) remoteId = pkt.arg0
                            runCatching { writePacket(output, AdbPacket(A_CLSE, localId, remoteId)) }
                            break
                        }
                    }
                }
            }
            ShellResult.Ok(outBuf.toString("UTF-8").trim())
        } catch (e: Exception) {
            classifyException(e)
        } finally {
            runCatching { tlsSocket?.close() }
            runCatching { rawSocket?.close() }
        }
    }

    private fun writePacket(out: OutputStream, pkt: AdbPacket) {
        out.write(pkt.encode())
        out.flush()
    }
}
