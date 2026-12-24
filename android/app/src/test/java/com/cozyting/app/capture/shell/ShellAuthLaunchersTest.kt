package com.cozyting.app.capture.shell

import android.os.Process
import com.cozyting.app.MainActivity
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.compat.ShellCaptureCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellAuthLaunchersTest {
    @Test
    fun privilegedPackageNameMatchesUidForRootAndShell() {
        assertEquals("root", ShellCaptureCompat.privilegedPackageNameForUid(Process.ROOT_UID))
        assertEquals("com.android.shell", ShellCaptureCompat.privilegedPackageNameForUid(Process.SHELL_UID))
        assertEquals("com.android.shell", ShellCaptureCompat.privilegedPackageNameForUid(2000))
    }

    @Test
    fun rootProbeClassifierHandlesGrantedDeniedNotFoundTimeoutAndError() {
        val ok = RootAuthClient.classifyProbeOutcome(
            exitCode = 0,
            stdout = "uid=0(root) gid=0(root) context=u:r:magisk:s0",
            stderr = "",
            ioErrorMessage = null,
        )
        assertEquals(RootAuthClient.ResultKind.GRANTED, ok.kind)

        val denied = RootAuthClient.classifyProbeOutcome(
            exitCode = 13,
            stdout = "",
            stderr = "Permission denied",
            ioErrorMessage = null,
        )
        assertEquals(RootAuthClient.ResultKind.DENIED, denied.kind)

        val notFound = RootAuthClient.classifyProbeOutcome(
            exitCode = -1,
            stdout = "",
            stderr = "",
            ioErrorMessage = "Cannot run program \"su\": error=2, No such file or directory",
        )
        assertEquals(RootAuthClient.ResultKind.NOT_FOUND, notFound.kind)

        val timeout = RootAuthClient.classifyProbeOutcome(
            exitCode = -1,
            stdout = "",
            stderr = "",
            ioErrorMessage = null,
            timedOut = true,
        )
        assertEquals(RootAuthClient.ResultKind.TIMEOUT, timeout.kind)

        val other = RootAuthClient.classifyProbeOutcome(
            exitCode = 2,
            stdout = "",
            stderr = "unexpected failure",
            ioErrorMessage = null,
        )
        assertEquals(RootAuthClient.ResultKind.ERROR, other.kind)
    }

    @Test
    fun rootLaunchClassifierTreatsZeroExitAsGranted() {
        val ok = RootAuthClient.classifyLaunchOutcome(
            exitCode = 0,
            stdout = "",
            stderr = "",
            ioErrorMessage = null,
        )
        assertEquals(RootAuthClient.ResultKind.GRANTED, ok.kind)

        val denied = RootAuthClient.classifyLaunchOutcome(
            exitCode = 1,
            stdout = "",
            stderr = "su: denied",
            ioErrorMessage = null,
        )
        assertEquals(RootAuthClient.ResultKind.DENIED, denied.kind)
    }

    @Test
    fun shizukuSnapshotEvaluatorCoversAllStatesAndModes() {
        val notInstalled = ShizukuAuthClient.evaluateSnapshot(
            binderReady = false,
            isPreV11 = false,
            permissionGranted = false,
            shizukuInstalled = false,
            uid = -1,
            serverVersion = -1,
        )
        assertEquals(ShizukuAuthClient.Status.NOT_INSTALLED, notInstalled.status)
        assertFalse(notInstalled.binderReady)

        val notRunning = ShizukuAuthClient.evaluateSnapshot(
            binderReady = false,
            isPreV11 = false,
            permissionGranted = false,
            shizukuInstalled = true,
            uid = -1,
            serverVersion = -1,
        )
        assertEquals(ShizukuAuthClient.Status.SERVICE_NOT_RUNNING, notRunning.status)

        val needPerm = ShizukuAuthClient.evaluateSnapshot(
            binderReady = true,
            isPreV11 = false,
            permissionGranted = false,
            shizukuInstalled = true,
            uid = 2000,
            serverVersion = 13,
        )
        assertEquals(ShizukuAuthClient.Status.PERMISSION_REQUIRED, needPerm.status)
        assertTrue(needPerm.binderReady)
        assertFalse(needPerm.permissionGranted)

        val grantedRoot = ShizukuAuthClient.evaluateSnapshot(
            binderReady = true,
            isPreV11 = false,
            permissionGranted = true,
            shizukuInstalled = true,
            uid = 0,
            serverVersion = 13,
        )
        assertEquals(ShizukuAuthClient.Status.GRANTED, grantedRoot.status)
        assertTrue(grantedRoot.permissionGranted)
        assertTrue(grantedRoot.isRootMode)

        val grantedAdb = ShizukuAuthClient.evaluateSnapshot(
            binderReady = true,
            isPreV11 = false,
            permissionGranted = true,
            shizukuInstalled = true,
            uid = 2000,
            serverVersion = 13,
        )
        assertEquals(ShizukuAuthClient.Status.GRANTED, grantedAdb.status)
        assertFalse(grantedAdb.isRootMode)
    }

    @Test
    fun recoveryClassifierRoutesShizukuRootAndWirelessSeparately() {
        assertEquals(
            MainActivity.WirelessRecoveryKind.SHIZUKU_RECOVERY,
            MainActivity.classifyWirelessRecovery(
                "Shizuku 服务未运行，请先打开 Shizuku 启动服务后再试",
                ShellAuthMethod.SHIZUKU,
            ),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.SHIZUKU_RECOVERY,
            MainActivity.classifyWirelessRecovery(
                "等待无感采集 Helper 回连超时",
                ShellAuthMethod.SHIZUKU,
            ),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.ROOT_RECOVERY,
            MainActivity.classifyWirelessRecovery(
                "Root（su）授权被拒绝，请在 Root 管理器中允许窝爱听使用超级用户权限",
                ShellAuthMethod.ROOT,
            ),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.ROOT_RECOVERY,
            MainActivity.classifyWirelessRecovery(
                "Silent Capture Helper handshake failed",
                ShellAuthMethod.ROOT,
            ),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.REPAIR_CERT_UNTRUSTED,
            MainActivity.classifyWirelessRecovery(
                "无线调试配对证书已失效或未被系统信任，请前往配置向导重新配对",
                ShellAuthMethod.WIRELESS_DEBUG,
            ),
        )
        assertEquals(
            MainActivity.WirelessRecoveryKind.REENABLE_WIRELESS_DEBUG,
            MainActivity.classifyWirelessRecovery(
                "未检测到本机无线调试服务，请确认系统「开发者选项 → 无线调试」已开启",
                ShellAuthMethod.WIRELESS_DEBUG,
            ),
        )
    }
}
