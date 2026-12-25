package com.cozyting.app.capture.shell

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellCaptureProtocolTest {
    @Test
    fun tokenHexRoundTripAndConstantTimeValidation() {
        val token = ShellCaptureProtocol.generateRandomTokenBytes()
        assertEquals(ShellCaptureProtocol.TOKEN_BYTES, token.size)

        val hex = ShellCaptureProtocol.toHex(token)
        assertEquals(64, hex.length)

        val decoded = ShellCaptureProtocol.fromHex(hex)
        assertNotNull(decoded)
        assertArrayEquals(token, decoded)
        assertTrue(ShellCaptureProtocol.constantTimeTokenEquals(token, decoded!!))

        val tampered = decoded.copyOf()
        tampered[0] = (tampered[0].toInt() xor 0x01).toByte()
        assertFalse(ShellCaptureProtocol.constantTimeTokenEquals(token, tampered))
        assertNull(ShellCaptureProtocol.fromHex("short"))
        assertNull(ShellCaptureProtocol.fromHex("z".repeat(64)))
    }

    @Test
    fun controlCommandAndResponseJsonRoundTrip() {
        val cmdLine = ShellCaptureProtocol.encodeCommand(
            cmd = ShellCaptureProtocol.CMD_START_SINGLE_UID,
            uid = 10234,
            muteLocal = true,
        )
        val parsed = ShellCaptureProtocol.parseCommand(cmdLine)!!
        assertEquals(ShellCaptureProtocol.CMD_START_SINGLE_UID, parsed.cmd)
        assertEquals(10234, parsed.uid)
        assertTrue(parsed.muteLocal)

        val respLine = ShellCaptureProtocol.encodeResponse(
            ok = true,
            muteHandling = "ISOLATED_APP_LOOPBACK",
            status = "ready",
        )
        val resp = ShellCaptureProtocol.parseResponse(respLine)!!
        assertTrue(resp.ok)
        assertEquals("ISOLATED_APP_LOOPBACK", resp.muteHandling)
        assertEquals("ready", resp.status)
        assertNull(resp.diag)
    }

    @Test
    fun controlResponseDiagMetadataRoundTripAndBackwardCompatibility() {
        val diag = ShellCaptureProtocol.CaptureDiagMeta(
            helperUid = 2000,
            helperPkg = "com.android.shell",
            targetUid = 10234,
            scope = "single_app",
            routeFlags = 0x2,
            focusIsolation = true,
            recordPath = "fallback_sink",
            explicitError = "SecurityException: invalid attr",
            regAddrSummary = "present(len=4,sha8=a1b2c3d4)",
            recordingState = 3,
            bufferSizeInFrames = 4096,
            routedDeviceType = 25,
        )
        val encoded = ShellCaptureProtocol.encodeResponse(
            ok = true,
            muteHandling = "ISOLATED_APP_LOOPBACK",
            status = "started",
            diag = diag,
        )
        val parsed = ShellCaptureProtocol.parseResponse(encoded)!!
        assertTrue(parsed.ok)
        assertEquals(diag, parsed.diag)
        val summary = parsed.diag!!.toLogSummary()
        assertTrue(summary.contains("helperUid=2000"))
        assertTrue(summary.contains("helperPkg=com.android.shell"))
        assertTrue(summary.contains("routeFlags=0x2"))
        assertTrue(summary.contains("path=fallback_sink"))
        assertTrue(summary.contains("explicitErr=SecurityException: invalid attr"))
        assertTrue(summary.contains("regAddr=present(len=4,sha8=a1b2c3d4)"))
        assertTrue(summary.contains("recState=3"))
        assertTrue(summary.contains("bufFrames=4096"))
        assertTrue(summary.contains("routedDevType=25"))

        // Legacy response without diag field must parse cleanly with diag == null
        val legacy = ShellCaptureProtocol.parseResponse(
            """{"ok":true,"mute_handling":"SYSTEM_ROUTE_LOOPBACK","status":"ok"}""",
        )!!
        assertTrue(legacy.ok)
        assertNull(legacy.diag)

        // Malformed or null diag field must not break response parsing
        val nullDiag = ShellCaptureProtocol.parseResponse("""{"ok":true,"diag":null}""")!!
        assertTrue(nullDiag.ok)
        assertNull(nullDiag.diag)

        val nonObjDiag = ShellCaptureProtocol.parseResponse("""{"ok":true,"diag":"legacy_text"}""")!!
        assertTrue(nonObjDiag.ok)
        assertNull(nonObjDiag.diag)

        // Partial diag payload must fill defaults for omitted fields
        val partial = ShellCaptureProtocol.parseResponse(
            """{"ok":true,"diag":{"record_path":"explicit","recording_state":3}}""",
        )!!
        assertNotNull(partial.diag)
        assertEquals("explicit", partial.diag!!.recordPath)
        assertEquals(3, partial.diag!!.recordingState)
        assertEquals(-1, partial.diag!!.routeFlags)
        assertEquals("", partial.diag!!.explicitError)
    }

    @Test
    fun redactRegAddrProducesDeterministicPrivacySafeSummary() {
        assertEquals("null", AudioPolicyReflector.redactRegAddr(null))
        assertEquals("empty", AudioPolicyReflector.redactRegAddr(""))
        assertEquals("empty", AudioPolicyReflector.redactRegAddr("   "))

        val rawA = "mix0-private-token-12345"
        val rawB = "mix1-private-token-67890"
        val summaryA = AudioPolicyReflector.redactRegAddr(rawA)
        val summaryA2 = AudioPolicyReflector.redactRegAddr(rawA)
        val summaryB = AudioPolicyReflector.redactRegAddr(rawB)

        assertEquals(summaryA, summaryA2)
        assertTrue("Expected present(len=24,sha8=...) format, got $summaryA", summaryA.matches(Regex("""present\(len=24,sha8=[0-9a-f]{8}\)""")))
        assertFalse("Raw address must not leak in redacted summary", summaryA.contains("private"))
        assertFalse("Raw address must not leak in redacted summary", summaryA.contains("12345"))
        assertFalse("Different inputs should produce distinct hashes", summaryA == summaryB)
    }

    @Test
    fun launchCommandQuotesApkPathSafely() {
        val cmd = ShellCaptureProtocol.buildAppProcessLaunchCommand(
            apkPath = "/data/app/it's/base.apk",
            ctlPort = 41234,
            pcmPort = 41235,
            tokenHex = "a".repeat(64),
        )
        assertTrue(cmd.startsWith("(CLASSPATH='/data/app/it'\\''s/base.apk' setsid /system/bin/app_process"))
        assertTrue(cmd.contains("com.cozyting.app.capture.shell.ShellAudioHelperMain"))
        assertTrue(cmd.contains("--ctl-port 41234"))
        assertTrue(cmd.contains("--pcm-port 41235"))
        assertTrue(cmd.endsWith("</dev/null >/dev/null 2>&1 &); sleep 1"))
    }

    @Test
    fun watchdogThresholdsAllowBriefBackgroundStalls() {
        assertTrue(ShellCaptureProtocol.HEARTBEAT_TIMEOUT_MS >= 5_000L)
        assertTrue(ShellCaptureProtocol.WRITE_STALL_TIMEOUT_MS >= 4_000L)
        assertTrue(ShellCaptureProtocol.HEARTBEAT_TIMEOUT_MS > ShellCaptureProtocol.HEARTBEAT_INTERVAL_MS * 6)
        assertTrue(ShellCaptureProtocol.HEARTBEAT_MAX_CONSECUTIVE_TIMEOUTS >= 2)
        assertTrue(ShellCaptureProtocol.AUTO_RESPAWN_MAX_ATTEMPTS >= 1)
    }
}
