package com.cozyting.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureEngineModeTest {
    @Test
    fun defaultEngineSelectsWirelessDebugOnApi33PlusAndStandardOnApi29To32() {
        assertEquals(CaptureEngineMode.STANDARD, CaptureEngineMode.defaultForSdkInt(29))
        assertEquals(CaptureEngineMode.STANDARD, CaptureEngineMode.defaultForSdkInt(30))
        assertEquals(CaptureEngineMode.STANDARD, CaptureEngineMode.defaultForSdkInt(32))
        assertEquals(CaptureEngineMode.WIRELESS_DEBUG, CaptureEngineMode.defaultForSdkInt(33))
        assertEquals(CaptureEngineMode.WIRELESS_DEBUG, CaptureEngineMode.defaultForSdkInt(34))
        assertEquals(CaptureEngineMode.WIRELESS_DEBUG, CaptureEngineMode.defaultForSdkInt(36))
    }

    @Test
    fun api29RejectsWirelessDebugAndAllowsStandard() {
        val caps = CaptureEngineCapabilities.forSdkInt(29)
        assertFalse(caps.supportsWirelessDebugEngine)
        assertFalse(caps.supportsShellSingleAppPolicy)
        assertFalse(caps.supportsTrueSingleAppLocalMute)

        val std = caps.validate(
            requestedEngine = CaptureEngineMode.STANDARD,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = false,
            keepLocalOutput = false,
        )
        assertTrue(std is CaptureEngineCapabilities.ValidationResult.Allowed)

        val wireless = caps.validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = true,
            keepLocalOutput = false,
        )
        assertTrue(wireless is CaptureEngineCapabilities.ValidationResult.Rejected)
    }

    @Test
    fun api30To32FailClosedRefusesSingleAppAndAllowsExplicitGlobalMedia() {
        val caps = CaptureEngineCapabilities.forSdkInt(31)
        assertTrue(caps.supportsWirelessDebugEngine)
        assertFalse(caps.supportsShellSingleAppPolicy)
        assertTrue(caps.supportsShellGlobalSubmix)

        val singleApp = caps.validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = true,
            keepLocalOutput = false,
        )
        assertTrue(singleApp is CaptureEngineCapabilities.ValidationResult.Rejected)
        assertTrue((singleApp as CaptureEngineCapabilities.ValidationResult.Rejected).messageZh.contains("Fail-Closed"))

        val globalMedia = caps.validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.GLOBAL_MEDIA,
            hasPairedCertificate = true,
            keepLocalOutput = false,
        )
        assertTrue(globalMedia is CaptureEngineCapabilities.ValidationResult.Allowed)
        val allowed = globalMedia as CaptureEngineCapabilities.ValidationResult.Allowed
        assertEquals(CaptureScopeMode.GLOBAL_MEDIA, allowed.effectiveScope)
        assertFalse(allowed.usesTrueSingleAppMute)
    }

    @Test
    fun api33RequiresPairingAndEnablesTrueSingleAppMute() {
        val caps = CaptureEngineCapabilities.forSdkInt(34)
        assertTrue(caps.supportsShellSingleAppPolicy)
        assertTrue(caps.supportsTrueSingleAppLocalMute)

        val unpaired = caps.validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = false,
            keepLocalOutput = false,
        )
        assertTrue(unpaired is CaptureEngineCapabilities.ValidationResult.Rejected)

        val pairedMuted = caps.validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = true,
            keepLocalOutput = false,
        ) as CaptureEngineCapabilities.ValidationResult.Allowed
        assertTrue(pairedMuted.usesTrueSingleAppMute)

        val pairedKeepLocal = caps.validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = true,
            keepLocalOutput = true,
        ) as CaptureEngineCapabilities.ValidationResult.Allowed
        assertFalse(pairedKeepLocal.usesTrueSingleAppMute)
    }

    @Test
    fun shellAuthMethodFromIdDefaultsToWirelessDebug() {
        assertEquals(ShellAuthMethod.WIRELESS_DEBUG, ShellAuthMethod.fromId(null))
        assertEquals(ShellAuthMethod.WIRELESS_DEBUG, ShellAuthMethod.fromId(""))
        assertEquals(ShellAuthMethod.WIRELESS_DEBUG, ShellAuthMethod.fromId("unknown"))
        assertEquals(ShellAuthMethod.SHIZUKU, ShellAuthMethod.fromId("shizuku"))
        assertEquals(ShellAuthMethod.SHIZUKU, ShellAuthMethod.fromId("SHIZUKU"))
        assertEquals(ShellAuthMethod.ROOT, ShellAuthMethod.fromId("root"))
    }

    @Test
    fun shizukuAuthValidatesBinderAndPermissionWithoutRequiringWirelessPairing() {
        val caps = CaptureEngineCapabilities.forSdkInt(34)

        val noBinder = caps.validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shellAuthMethod = ShellAuthMethod.SHIZUKU,
            shizukuBinderReady = false,
            shizukuPermissionGranted = false,
        ) as CaptureEngineCapabilities.ValidationResult.Rejected
        assertEquals(CaptureEngineCapabilities.RejectionCode.SHIZUKU_UNAVAILABLE, noBinder.code)

        val noPerm = caps.validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shellAuthMethod = ShellAuthMethod.SHIZUKU,
            shizukuBinderReady = true,
            shizukuPermissionGranted = false,
        ) as CaptureEngineCapabilities.ValidationResult.Rejected
        assertEquals(CaptureEngineCapabilities.RejectionCode.SHIZUKU_PERMISSION_REQUIRED, noPerm.code)

        val granted = caps.validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shellAuthMethod = ShellAuthMethod.SHIZUKU,
            shizukuBinderReady = true,
            shizukuPermissionGranted = true,
        ) as CaptureEngineCapabilities.ValidationResult.Allowed
        assertEquals(ShellAuthMethod.SHIZUKU, granted.effectiveAuthMethod)
        assertTrue(granted.usesTrueSingleAppMute)
    }

    @Test
    fun rootAuthAllowsLaunchWithoutWirelessPairingAndKeepsApiAndScopeFailClosed() {
        val api29 = CaptureEngineCapabilities.forSdkInt(29).validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shellAuthMethod = ShellAuthMethod.ROOT,
        ) as CaptureEngineCapabilities.ValidationResult.Rejected
        assertEquals(CaptureEngineCapabilities.RejectionCode.API29_UNSUPPORTED, api29.code)

        val api31Single = CaptureEngineCapabilities.forSdkInt(31).validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shellAuthMethod = ShellAuthMethod.ROOT,
        ) as CaptureEngineCapabilities.ValidationResult.Rejected
        assertEquals(CaptureEngineCapabilities.RejectionCode.SINGLE_APP_API30_UNSUPPORTED, api31Single.code)

        val api31Global = CaptureEngineCapabilities.forSdkInt(31).validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.GLOBAL_MEDIA,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shellAuthMethod = ShellAuthMethod.ROOT,
        ) as CaptureEngineCapabilities.ValidationResult.Allowed
        assertEquals(ShellAuthMethod.ROOT, api31Global.effectiveAuthMethod)
        assertFalse(api31Global.usesTrueSingleAppMute)

        val api34Single = CaptureEngineCapabilities.forSdkInt(34).validate(
            requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
            requestedScope = CaptureScopeMode.SINGLE_APP,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shellAuthMethod = ShellAuthMethod.ROOT,
        ) as CaptureEngineCapabilities.ValidationResult.Allowed
        assertEquals(ShellAuthMethod.ROOT, api34Single.effectiveAuthMethod)
        assertTrue(api34Single.usesTrueSingleAppMute)
    }
}
