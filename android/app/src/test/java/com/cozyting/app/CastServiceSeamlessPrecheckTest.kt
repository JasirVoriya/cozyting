package com.cozyting.app

import android.content.Intent
import android.os.Looper
import com.cozyting.app.capture.CaptureEngineCapabilities
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.capture.shell.ShizukuAuthClient
import com.cozyting.app.ui.AppLanguage
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.PrefsCastSettingsStore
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CastServiceSeamlessPrecheckTest {

    @Before
    fun setUp() {
        resetState()
    }

    @After
    fun tearDown() {
        resetState()
    }

    private fun resetState() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
        PrefsCastSettingsStore(app).shellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG
        CastService.running.set(false)
        CastService.handle = 0L
        CastService.paused = false
        CastService.source = "silent"
        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.activeShellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG
        CastService.targetPackage = ""
        CastService.targetLabel = ""
        CastService.lastStats = ""
        CastService.lastEvent = "空闲"
        CastService.lastFailMessage = ""
        CastService.silenceHintMessage = ""
        CastService.targetChangeListener = null
        CastService.clearActiveReceiverIps()
        CastService.clearRecentEventsForTest()
    }

    private fun buildSeamlessStartIntent(
        service: CastService,
        scope: CaptureScopeMode,
        authMethod: ShellAuthMethod? = null,
    ): Intent = Intent(service, CastService::class.java)
        .setAction(CastService.ACTION_START)
        .putExtra(CastService.EXTRA_SOURCE, "app")
        .putExtra(CastService.EXTRA_CAPTURE_ENGINE, CaptureEngineMode.WIRELESS_DEBUG.id)
        .putExtra(CastService.EXTRA_CAPTURE_SCOPE, scope.id)
        .putExtra(CastService.EXTRA_IPS, "192.0.2.10")
        .apply {
            if (authMethod != null) {
                putExtra(CastService.EXTRA_SHELL_AUTH_METHOD, authMethod.id)
            }
        }

    @Test
    fun shizukuGrantedWithoutWirelessPairing_allowsApi30To32GlobalAndApi33PlusScopes() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        try {
            var shizukuQueries = 0
            service.wirelessPairedOverrideForTest = { false }
            service.shizukuStatusOverrideForTest = {
                shizukuQueries++
                ShizukuAuthClient.StatusSnapshot(
                    status = ShizukuAuthClient.Status.GRANTED,
                    uid = 2000,
                    serverVersion = 13,
                )
            }

            // Issue #180 scenario: API 30 (Android 11) + Shizuku granted + Global Media + unpaired wireless debug
            val api30Global = service.validateSeamlessCapturePrecheck(
                sdkInt = 30,
                requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
                requestedScope = CaptureScopeMode.GLOBAL_MEDIA,
                shellAuthMethod = ShellAuthMethod.SHIZUKU,
                keepLocalOutput = false,
            ) as CaptureEngineCapabilities.ValidationResult.Allowed
            assertEquals(ShellAuthMethod.SHIZUKU, api30Global.effectiveAuthMethod)
            assertEquals(CaptureScopeMode.GLOBAL_MEDIA, api30Global.effectiveScope)
            assertFalse(api30Global.usesTrueSingleAppMute)

            val api32Global = service.validateSeamlessCapturePrecheck(
                sdkInt = 32,
                requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
                requestedScope = CaptureScopeMode.GLOBAL_MEDIA,
                shellAuthMethod = ShellAuthMethod.SHIZUKU,
                keepLocalOutput = false,
            ) as CaptureEngineCapabilities.ValidationResult.Allowed
            assertEquals(ShellAuthMethod.SHIZUKU, api32Global.effectiveAuthMethod)
            assertEquals(CaptureScopeMode.GLOBAL_MEDIA, api32Global.effectiveScope)

            val api33Single = service.validateSeamlessCapturePrecheck(
                sdkInt = 33,
                requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
                requestedScope = CaptureScopeMode.SINGLE_APP,
                shellAuthMethod = ShellAuthMethod.SHIZUKU,
                keepLocalOutput = false,
            ) as CaptureEngineCapabilities.ValidationResult.Allowed
            assertEquals(ShellAuthMethod.SHIZUKU, api33Single.effectiveAuthMethod)
            assertEquals(CaptureScopeMode.SINGLE_APP, api33Single.effectiveScope)
            assertTrue(api33Single.usesTrueSingleAppMute)

            val api34Global = service.validateSeamlessCapturePrecheck(
                sdkInt = 34,
                requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
                requestedScope = CaptureScopeMode.GLOBAL_MEDIA,
                shellAuthMethod = ShellAuthMethod.SHIZUKU,
                keepLocalOutput = false,
            ) as CaptureEngineCapabilities.ValidationResult.Allowed
            assertEquals(ShellAuthMethod.SHIZUKU, api34Global.effectiveAuthMethod)
            assertEquals(CaptureScopeMode.GLOBAL_MEDIA, api34Global.effectiveScope)
            assertFalse(api34Global.usesTrueSingleAppMute)
            assertEquals(4, shizukuQueries)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun rootWithoutWirelessPairing_allowsApi30To32GlobalAndApi33PlusScopes_withoutQueryingShizuku() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        try {
            var shizukuQueries = 0
            service.wirelessPairedOverrideForTest = { false }
            service.shizukuStatusOverrideForTest = {
                shizukuQueries++
                ShizukuAuthClient.StatusSnapshot(status = ShizukuAuthClient.Status.NOT_INSTALLED)
            }

            val api30Global = service.validateSeamlessCapturePrecheck(
                sdkInt = 30,
                requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
                requestedScope = CaptureScopeMode.GLOBAL_MEDIA,
                shellAuthMethod = ShellAuthMethod.ROOT,
                keepLocalOutput = false,
            ) as CaptureEngineCapabilities.ValidationResult.Allowed
            assertEquals(ShellAuthMethod.ROOT, api30Global.effectiveAuthMethod)
            assertEquals(CaptureScopeMode.GLOBAL_MEDIA, api30Global.effectiveScope)

            val api33Single = service.validateSeamlessCapturePrecheck(
                sdkInt = 33,
                requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
                requestedScope = CaptureScopeMode.SINGLE_APP,
                shellAuthMethod = ShellAuthMethod.ROOT,
                keepLocalOutput = false,
            ) as CaptureEngineCapabilities.ValidationResult.Allowed
            assertEquals(ShellAuthMethod.ROOT, api33Single.effectiveAuthMethod)
            assertEquals(CaptureScopeMode.SINGLE_APP, api33Single.effectiveScope)
            assertTrue(api33Single.usesTrueSingleAppMute)

            val api34Global = service.validateSeamlessCapturePrecheck(
                sdkInt = 34,
                requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
                requestedScope = CaptureScopeMode.GLOBAL_MEDIA,
                shellAuthMethod = ShellAuthMethod.ROOT,
                keepLocalOutput = false,
            ) as CaptureEngineCapabilities.ValidationResult.Allowed
            assertEquals(ShellAuthMethod.ROOT, api34Global.effectiveAuthMethod)
            assertEquals(CaptureScopeMode.GLOBAL_MEDIA, api34Global.effectiveScope)

            assertEquals("ROOT precheck should not query Shizuku", 0, shizukuQueries)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun onStartCommand_shizukuGrantedAndRootWithoutWirelessPairing_passSeamlessPrecheckAndReachTargetResolution() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        try {
            service.wirelessPairedOverrideForTest = { false }
            service.shizukuStatusOverrideForTest = {
                ShizukuAuthClient.StatusSnapshot(
                    status = ShizukuAuthClient.Status.GRANTED,
                    uid = 2000,
                    serverVersion = 13,
                )
            }

            // 1) Explicit EXTRA_SHELL_AUTH_METHOD = shizuku on API 34 SINGLE_APP with no target package:
            //    Must pass seamless precheck (no false "内置无线调试尚未完成首次配对") and abort at target resolution.
            service.onStartCommand(
                buildSeamlessStartIntent(service, CaptureScopeMode.SINGLE_APP, ShellAuthMethod.SHIZUKU),
                0,
                1,
            )
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(ShellAuthMethod.SHIZUKU, CastService.activeShellAuthMethod)
            assertFalse(CastService.running.get())
            assertFalse(
                "Shizuku granted must not fail with unpaired wireless debug copy: ${CastService.lastFailMessage}",
                CastService.lastFailMessage.contains("内置无线调试尚未完成首次配对"),
            )
            assertFalse(
                "Seamless precheck should not reject Shizuku granted",
                CastService.recentEventsSnapshot().any { it.contains("无感采集前置校验拒绝") },
            )
            assertTrue(
                "Expected execution to advance past seamless precheck into target resolution",
                CastService.recentEventsSnapshot().any { it.contains("目标解析失败") },
            )

            // 2) Fallback to settingsStore.shellAuthMethod when EXTRA_SHELL_AUTH_METHOD is absent
            CastService.clearRecentEventsForTest()
            PrefsCastSettingsStore(service).shellAuthMethod = ShellAuthMethod.SHIZUKU
            service.onStartCommand(
                buildSeamlessStartIntent(service, CaptureScopeMode.SINGLE_APP, authMethod = null),
                0,
                2,
            )
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(ShellAuthMethod.SHIZUKU, CastService.activeShellAuthMethod)
            assertFalse(
                CastService.recentEventsSnapshot().any { it.contains("无感采集前置校验拒绝") },
            )
            assertTrue(
                CastService.recentEventsSnapshot().any { it.contains("目标解析失败") },
            )

            // 3) Explicit EXTRA_SHELL_AUTH_METHOD = root with unpaired wireless debug
            CastService.clearRecentEventsForTest()
            service.onStartCommand(
                buildSeamlessStartIntent(service, CaptureScopeMode.SINGLE_APP, ShellAuthMethod.ROOT),
                0,
                3,
            )
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(ShellAuthMethod.ROOT, CastService.activeShellAuthMethod)
            assertFalse(CastService.lastFailMessage.contains("内置无线调试尚未完成首次配对"))
            assertFalse(
                CastService.recentEventsSnapshot().any { it.contains("无感采集前置校验拒绝") },
            )
            assertTrue(
                CastService.recentEventsSnapshot().any { it.contains("目标解析失败") },
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun onStartCommand_shizukuNotRunningOrPermissionDenied_rejectsFailClosedAndMatchesRecoveryClassification() {
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val denyStatuses = listOf(
            ShizukuAuthClient.Status.NOT_INSTALLED,
            ShizukuAuthClient.Status.SERVICE_NOT_RUNNING,
            ShizukuAuthClient.Status.PERMISSION_REQUIRED,
        )

        for (lang in langs) {
            AppLocaleManager.saveSelectedLanguage(RuntimeEnvironment.getApplication(), lang)
            for (status in denyStatuses) {
                val controller = Robolectric.buildService(CastService::class.java).create()
                val service = controller.get()
                try {
                    CastService.clearRecentEventsForTest()
                    service.wirelessPairedOverrideForTest = { false }
                    service.shizukuStatusOverrideForTest = {
                        ShizukuAuthClient.StatusSnapshot(status = status)
                    }

                    service.onStartCommand(
                        buildSeamlessStartIntent(service, CaptureScopeMode.GLOBAL_MEDIA, ShellAuthMethod.SHIZUKU),
                        0,
                        1,
                    )
                    shadowOf(Looper.getMainLooper()).idle()

                    assertFalse("Service must abort on $status ($lang)", CastService.running.get())
                    assertTrue("Service must stopSelf on $status ($lang)", shadowOf(service).isStoppedBySelf)
                    assertTrue(
                        "Expected Shizuku rejection copy for $status ($lang), got: ${CastService.lastFailMessage}",
                        CastService.lastFailMessage.contains("Shizuku", ignoreCase = true),
                    )
                    assertFalse(
                        "Must not blame unpaired wireless debug for $status ($lang)",
                        CastService.lastFailMessage.contains("内置无线调试尚未完成首次配对"),
                    )
                    assertEquals(
                        "MainActivity.classifyWirelessRecovery must classify $status ($lang) as SHIZUKU_RECOVERY",
                        MainActivity.WirelessRecoveryKind.SHIZUKU_RECOVERY,
                        MainActivity.classifyWirelessRecovery(
                            CastService.lastFailMessage,
                            ShellAuthMethod.SHIZUKU,
                        ),
                    )
                } finally {
                    controller.destroy()
                }
            }
        }
    }

    @Test
    fun onStartCommand_wirelessDebugUnpaired_rejectsFailClosedAndMatchesWirelessRecoveryClassification() {
        for (lang in listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)) {
            AppLocaleManager.saveSelectedLanguage(RuntimeEnvironment.getApplication(), lang)
            val controller = Robolectric.buildService(CastService::class.java).create()
            val service = controller.get()
            try {
                var shizukuQueries = 0
                service.wirelessPairedOverrideForTest = { false }
                service.shizukuStatusOverrideForTest = {
                    shizukuQueries++
                    ShizukuAuthClient.StatusSnapshot(status = ShizukuAuthClient.Status.GRANTED)
                }

                service.onStartCommand(
                    buildSeamlessStartIntent(service, CaptureScopeMode.GLOBAL_MEDIA, ShellAuthMethod.WIRELESS_DEBUG),
                    0,
                    1,
                )
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals("WIRELESS_DEBUG precheck should not query Shizuku", 0, shizukuQueries)
                assertFalse(CastService.running.get())
                assertTrue(shadowOf(service).isStoppedBySelf)
                if (lang == AppLanguage.ZH_CN) {
                    assertTrue(
                        "Expected unpaired wireless copy in zh-CN, got: ${CastService.lastFailMessage}",
                        CastService.lastFailMessage.contains("内置无线调试尚未完成首次配对"),
                    )
                }
                assertEquals(
                    "MainActivity.classifyWirelessRecovery must classify unpaired wireless ($lang) as REENABLE_WIRELESS_DEBUG",
                    MainActivity.WirelessRecoveryKind.REENABLE_WIRELESS_DEBUG,
                    MainActivity.classifyWirelessRecovery(
                        CastService.lastFailMessage,
                        ShellAuthMethod.WIRELESS_DEBUG,
                    ),
                )
            } finally {
                controller.destroy()
            }
        }
    }

    @Test
    fun onStartCommand_api30To32SingleApp_rejectsFailClosedForAllShellAuthMethods() {
        val methods = listOf(
            ShellAuthMethod.WIRELESS_DEBUG,
            ShellAuthMethod.SHIZUKU,
            ShellAuthMethod.ROOT,
        )
        for (lang in listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)) {
            AppLocaleManager.saveSelectedLanguage(RuntimeEnvironment.getApplication(), lang)
            for (method in methods) {
                val controller = Robolectric.buildService(CastService::class.java).create()
                val service = controller.get()
                try {
                    service.seamlessPrecheckSdkIntOverrideForTest = 30
                    service.wirelessPairedOverrideForTest = { true }
                    service.shizukuStatusOverrideForTest = {
                        ShizukuAuthClient.StatusSnapshot(
                            status = ShizukuAuthClient.Status.GRANTED,
                            uid = 2000,
                            serverVersion = 13,
                        )
                    }

                    service.onStartCommand(
                        buildSeamlessStartIntent(service, CaptureScopeMode.SINGLE_APP, method),
                        0,
                        1,
                    )
                    shadowOf(Looper.getMainLooper()).idle()

                    assertFalse("API 30 SINGLE_APP must fail-closed for $method ($lang)", CastService.running.get())
                    assertTrue(shadowOf(service).isStoppedBySelf)
                    assertTrue(
                        "Expected Fail-Closed copy for API 30 SINGLE_APP ($method, $lang), got: ${CastService.lastFailMessage}",
                        CastService.lastFailMessage.contains("Fail-Closed"),
                    )
                    assertEquals(
                        "API 30 SINGLE_APP rejection must not trigger wireless/Shizuku/Root recovery dialog ($method, $lang)",
                        MainActivity.WirelessRecoveryKind.NONE,
                        MainActivity.classifyWirelessRecovery(CastService.lastFailMessage, method),
                    )
                } finally {
                    controller.destroy()
                }
            }
        }
    }

    @Test
    fun validateSeamlessCapturePrecheck_wirelessPairedAllowed_andApi29RejectedForAllAuthMethods() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        try {
            service.wirelessPairedOverrideForTest = { true }
            service.shizukuStatusOverrideForTest = {
                ShizukuAuthClient.StatusSnapshot(
                    status = ShizukuAuthClient.Status.GRANTED,
                    uid = 2000,
                    serverVersion = 13,
                )
            }

            val pairedApi30Global = service.validateSeamlessCapturePrecheck(
                sdkInt = 30,
                requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
                requestedScope = CaptureScopeMode.GLOBAL_MEDIA,
                shellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG,
                keepLocalOutput = false,
            ) as CaptureEngineCapabilities.ValidationResult.Allowed
            assertEquals(ShellAuthMethod.WIRELESS_DEBUG, pairedApi30Global.effectiveAuthMethod)

            for (method in listOf(ShellAuthMethod.WIRELESS_DEBUG, ShellAuthMethod.SHIZUKU, ShellAuthMethod.ROOT)) {
                val api29 = service.validateSeamlessCapturePrecheck(
                    sdkInt = 29,
                    requestedEngine = CaptureEngineMode.WIRELESS_DEBUG,
                    requestedScope = CaptureScopeMode.GLOBAL_MEDIA,
                    shellAuthMethod = method,
                    keepLocalOutput = false,
                ) as CaptureEngineCapabilities.ValidationResult.Rejected
                assertEquals(CaptureEngineCapabilities.RejectionCode.API29_UNSUPPORTED, api29.code)
            }
        } finally {
            controller.destroy()
        }
    }
}
