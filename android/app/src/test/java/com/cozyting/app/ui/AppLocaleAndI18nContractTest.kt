package com.cozyting.app.ui

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.cozyting.app.AppPickerActivity
import com.cozyting.app.MainActivity
import com.cozyting.app.R
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.LaunchableApp
import com.cozyting.app.capture.shell.ShellCaptureBackend
import com.cozyting.app.capture.shell.WirelessAdbShellClient
import com.cozyting.app.capture.shell.WirelessDebugOnboardingState
import com.cozyting.app.cast.CastNotificationFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppLocaleAndI18nContractTest {

    @Test
    fun appLanguageRoundTripsAndWrapsContextForZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromId(null))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromId("zh-CN"))
        assertEquals(AppLanguage.EN, AppLanguage.fromId("en"))
        assertEquals(AppLanguage.JA, AppLanguage.fromId("ja"))

        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        val zhCtx = AppLocaleManager.wrapContext(app)
        assertEquals("窝爱听", zhCtx.getString(R.string.app_brand_name))
        assertEquals("设置", zhCtx.getString(R.string.title_settings))

        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.EN)
        val enCtx = AppLocaleManager.wrapContext(app)
        assertEquals("CozyTing", enCtx.getString(R.string.app_brand_name))
        assertEquals("Settings", enCtx.getString(R.string.title_settings))

        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.JA)
        val jaCtx = AppLocaleManager.wrapContext(app)
        assertEquals("CozyTing", jaCtx.getString(R.string.app_brand_name))
        assertEquals("設定", jaCtx.getString(R.string.title_settings))

        // 恢复默认避免影响后续单测
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
    }

    @Test
    fun notificationFormatterAndOnboardingStateLocalizeAcrossAllThreeLanguages() {
        val app = RuntimeEnvironment.getApplication()
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val titles = mutableSetOf<String>()
        val headlines = mutableSetOf<String>()
        for (lang in langs) {
            AppLocaleManager.saveSelectedLanguage(app, lang)
            val ctx = AppLocaleManager.localizedContext(app)
            val copy = CastNotificationFormatter.format(
                source = "app",
                scopeMode = CaptureScopeMode.SINGLE_APP,
                targetLabel = "Music",
                targetPackage = "com.example.music",
                paused = false,
                statsJson = """{"receivers":[{"ip":"192.0.2.10","ui_state":"streaming"},{"ip":"192.0.2.11","ui_state":"streaming"}]}""",
                deviceNamesByIp = mapOf("192.0.2.10" to "Speaker A", "192.0.2.11" to "Speaker B"),
                strings = CastNotificationFormatter.Strings.fromContext(ctx),
            )
            assertTrue(copy.title.contains("Music"))
            titles += copy.title

            val onboard = WirelessDebugOnboardingState.evaluate(
                sdkInt = 34,
                notificationsGranted = true,
                developerOptionsEnabled = true,
                paired = false,
                connectionVerified = false,
                strings = WirelessDebugOnboardingState.Strings.fromContext(ctx),
            )
            assertEquals(5, onboard.steps.size)
            headlines += onboard.headlineZh
        }
        assertEquals("Expected distinct localized titles for zh/en/ja", 3, titles.size)
        assertEquals("Expected distinct localized onboarding headlines for zh/en/ja", 3, headlines.size)
        assertNotEquals(AppLanguage.ZH_CN.nativeLabel, AppLanguage.JA.nativeLabel)
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
    }

    @Test
    fun pickerInfoAndCompatContainerStringsAreDistinctAcrossZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val infoMessages = mutableMapOf<AppLanguage, String>()
        val noticeTitles = mutableMapOf<AppLanguage, String>()
        val noticeBodies = mutableMapOf<AppLanguage, String>()

        try {
            for (lang in langs) {
                AppLocaleManager.saveSelectedLanguage(app, lang)
                val ctx = AppLocaleManager.localizedContext(app)
                val info = ctx.getString(R.string.picker_info_message)
                val title = ctx.getString(R.string.picker_compat_container_title)
                val body = ctx.getString(R.string.picker_compat_container_body)

                assertTrue("picker_info_message should not be blank for $lang", info.isNotBlank())
                assertTrue("picker_compat_container_title should not be blank for $lang", title.isNotBlank())
                assertTrue("picker_compat_container_body should not be blank for $lang", body.isNotBlank())

                infoMessages[lang] = info
                noticeTitles[lang] = title
                noticeBodies[lang] = body
            }

            assertEquals("Expected distinct picker_info_message across zh/en/ja", 3, infoMessages.values.toSet().size)
            assertEquals("Expected distinct picker_compat_container_title across zh/en/ja", 3, noticeTitles.values.toSet().size)
            assertEquals("Expected distinct picker_compat_container_body across zh/en/ja", 3, noticeBodies.values.toSet().size)

            assertTrue(infoMessages.getValue(AppLanguage.ZH_CN).contains("兼容容器"))
            assertTrue(infoMessages.getValue(AppLanguage.ZH_CN).contains("鸿蒙"))
            assertTrue(infoMessages.getValue(AppLanguage.EN).contains("HarmonyOS"))
            assertTrue(infoMessages.getValue(AppLanguage.EN).contains("container"))
            assertTrue(infoMessages.getValue(AppLanguage.JA).contains("HarmonyOS"))
            assertTrue(infoMessages.getValue(AppLanguage.JA).contains("コンテナ"))

            assertTrue(noticeBodies.getValue(AppLanguage.ZH_CN).contains("Android 版音乐软件"))
            assertTrue(noticeBodies.getValue(AppLanguage.EN).contains("Android music apps"))
            assertTrue(noticeBodies.getValue(AppLanguage.JA).contains("Android 版の音楽アプリ"))
        } finally {
            AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
        }
    }

    @Test
    fun noSpeakersFoundHintClarifiesWifiAndMiPlaySupportAcrossAllThreeLanguages() {
        val app = RuntimeEnvironment.getApplication()
        try {
            AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
            val zh = AppLocaleManager.wrapContext(app).getString(R.string.main_err_no_speakers_found)
            assertTrue(zh.contains("Wi-Fi"))
            assertTrue(zh.contains("小米妙播"))
            assertTrue(zh.contains("Play") && zh.contains("mini"))
            assertTrue(zh.contains("刷新") && zh.contains("IP"))
            assertTrue("zh banner hint should stay concise: $zh", zh.length <= 80)

            AppLocaleManager.saveSelectedLanguage(app, AppLanguage.EN)
            val en = AppLocaleManager.wrapContext(app).getString(R.string.main_err_no_speakers_found)
            assertTrue(en.contains("Wi-Fi"))
            assertTrue(en.contains("MiPlay"))
            assertTrue(en.contains("Play") && en.contains("mini"))
            assertTrue(en.contains("refresh", ignoreCase = true) && en.contains("IP"))
            assertTrue("en banner hint should stay concise: $en", en.length <= 150)

            AppLocaleManager.saveSelectedLanguage(app, AppLanguage.JA)
            val ja = AppLocaleManager.wrapContext(app).getString(R.string.main_err_no_speakers_found)
            assertTrue(ja.contains("Wi-Fi"))
            assertTrue(ja.contains("MiPlay"))
            assertTrue(ja.contains("Play") && ja.contains("mini"))
            assertTrue(ja.contains("更新") && ja.contains("IP"))
            assertTrue("ja banner hint should stay concise: $ja", ja.length <= 90)

            assertEquals("Expected distinct zh/en/ja empty-speaker hints", 3, setOf(zh, en, ja).size)
        } finally {
            AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
        }
    }

    @Test
    fun compatContainerDetectionHandlesPositiveAndNegativeCases() {
        assertFalse(AppPickerActivity.isAndroidCompatContainerEnvironment(emptyList()))

        val normalApps = listOf(
            LaunchableApp("com.example.music", "Music", hasMainLauncher = true),
            LaunchableApp("com.example.podcast", "Podcast", hasMainLauncher = true),
            LaunchableApp("com.zhuoyi.unrelated", "Unrelated", hasMainLauncher = true),
        )
        assertFalse(AppPickerActivity.isAndroidCompatContainerEnvironment(normalApps))

        val withAppStore = normalApps + LaunchableApp("com.zhuoyi.appstore.lite", "Zhuoyi", hasMainLauncher = true)
        assertTrue(AppPickerActivity.isAndroidCompatContainerEnvironment(withAppStore))

        val withBrowser = listOf(
            LaunchableApp("COM.ZHUOYI.BROWSER ", "Search Apps", hasMainLauncher = true),
        )
        assertTrue(AppPickerActivity.isAndroidCompatContainerEnvironment(withBrowser))
    }

    @Test
    fun appPickerRendersCompatContainerNoticeCardOnlyInContainerEnvironment() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        try {
            val containerController = Robolectric.buildActivity(
                AppPickerActivity::class.java,
                Intent().putExtra("ui_preview", true),
            ).setup()
            val containerActivity = containerController.get()
            containerActivity.applyUiPreviewStateForTest(
                isDark = true,
                previewApps = listOf(
                    LaunchableApp("com.zhuoyi.appstore.lite", "卓易通", hasMainLauncher = true),
                    LaunchableApp("com.example.tool", "示例工具", hasMainLauncher = true),
                ),
                previewFavorites = emptyList(),
            )
            val containerRoot = containerActivity.window.decorView
            val noticeCard = containerRoot.findViewWithTag<View>(AppPickerActivity.TAG_COMPAT_CONTAINER_CARD)
            assertNotNull("Expected compat container notice card to be rendered", noticeCard)
            val noticeTexts = collectTexts(noticeCard!!)
            assertTrue(noticeTexts.any { it.contains("兼容容器") })
            assertTrue(collectTexts(containerRoot).any { it == "示例工具" })
            containerController.pause().stop().destroy()

            val normalController = Robolectric.buildActivity(
                AppPickerActivity::class.java,
                Intent().putExtra("ui_preview", true),
            ).setup()
            val normalActivity = normalController.get()
            normalActivity.applyUiPreviewStateForTest(
                isDark = false,
                previewApps = listOf(
                    LaunchableApp("com.example.music", "音乐", hasMainLauncher = true),
                ),
                previewFavorites = emptyList(),
            )
            val normalCard = normalActivity.window.decorView
                .findViewWithTag<View>(AppPickerActivity.TAG_COMPAT_CONTAINER_CARD)
            assertNull("Expected no compat container notice card for normal Android environment", normalCard)
            normalController.pause().stop().destroy()
        } finally {
            AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
        }
    }

    @Test
    fun wirelessAdbErrorsAndCertRecoveryDialogLocalizeAndClassifyAcrossZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val certMessages = mutableMapOf<AppLanguage, String>()
        val handshakeMessages = mutableMapOf<AppLanguage, String>()
        val connectMessages = mutableMapOf<AppLanguage, String>()
        val certDialogTitles = mutableMapOf<AppLanguage, String>()
        val certDialogFootnotes = mutableMapOf<AppLanguage, String>()

        val certErr = WirelessAdbShellClient.ShellResult.Error(
            messageZh = "fallback",
            kind = WirelessAdbShellClient.ErrorKind.CERT_UNTRUSTED,
            detail = "SSLV3_ALERT_CERTIFICATE_UNKNOWN",
        )
        val handshakeErr = WirelessAdbShellClient.ShellResult.Error(
            messageZh = "fallback",
            kind = WirelessAdbShellClient.ErrorKind.HANDSHAKE_INCOMPLETE,
        )
        val connectErr = WirelessAdbShellClient.ShellResult.Error(
            messageZh = "fallback",
            kind = WirelessAdbShellClient.ErrorKind.CONNECTION_FAILED,
            detail = "Connection refused",
        )

        val settingsStore = PrefsCastSettingsStore(app)
        val prevMode = settingsStore.captureEngineMode
        try {
            settingsStore.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
            for (lang in langs) {
                AppLocaleManager.saveSelectedLanguage(app, lang)
                val ctx = AppLocaleManager.localizedContext(app)

                val certMsg = ShellCaptureBackend.formatShellError(ctx, certErr)
                val handshakeMsg = ShellCaptureBackend.formatShellError(ctx, handshakeErr)
                val connectMsg = ShellCaptureBackend.formatShellError(ctx, connectErr)

                assertFalse("Cert message should not leak raw BoringSSL token for $lang", certMsg.contains("SSLV3_ALERT_CERTIFICATE_UNKNOWN"))
                assertTrue("Connect message should preserve detail for $lang", connectMsg.contains("Connection refused"))

                assertEquals(
                    MainActivity.WirelessRecoveryKind.REPAIR_CERT_UNTRUSTED,
                    MainActivity.classifyWirelessRecovery(certMsg),
                )
                assertEquals(
                    MainActivity.WirelessRecoveryKind.REENABLE_WIRELESS_DEBUG,
                    MainActivity.classifyWirelessRecovery(handshakeMsg),
                )
                assertEquals(
                    MainActivity.WirelessRecoveryKind.REENABLE_WIRELESS_DEBUG,
                    MainActivity.classifyWirelessRecovery(connectMsg),
                )

                certMessages[lang] = certMsg
                handshakeMessages[lang] = handshakeMsg
                connectMessages[lang] = connectMsg

                val controller = Robolectric.buildActivity(
                    MainActivity::class.java,
                    Intent().putExtra("ui_preview", true),
                ).setup()
                val activity = controller.get()
                try {
                    val certDialog = activity.openWirelessRecoveryDialogForTest(certMsg)
                    assertNotNull("Expected dedicated cert recovery dialog for $lang", certDialog)
                    val certTexts = collectTexts(certDialog!!.window!!.decorView)
                    val expectedTitle = ctx.getString(R.string.wireless_dialog_cert_recovery_title)
                    val expectedFootnote = ctx.getString(R.string.wireless_dialog_cert_recovery_footnote)
                    val expectedPrimary = ctx.getString(R.string.wireless_dialog_repair_in_guide)
                    assertTrue("Expected cert recovery title for $lang", certTexts.any { it == expectedTitle })
                    assertTrue("Expected cert recovery footnote for $lang", certTexts.any { it == expectedFootnote })
                    assertTrue("Expected re-pair button for $lang", certTexts.any { it == expectedPrimary })
                    certDialogTitles[lang] = expectedTitle
                    certDialogFootnotes[lang] = expectedFootnote
                    certDialog.dismiss()

                    val connDialog = activity.openWirelessRecoveryDialogForTest(connectMsg)
                    assertNotNull("Expected standard wireless recovery dialog for $lang", connDialog)
                    val connTexts = collectTexts(connDialog!!.window!!.decorView)
                    assertTrue(
                        "Expected standard wireless recovery title for $lang",
                        connTexts.any { it == ctx.getString(R.string.wireless_dialog_recovery_title) },
                    )
                    connDialog.dismiss()

                    assertNull(
                        "Expected no wireless recovery dialog for non-wireless error ($lang)",
                        activity.openWirelessRecoveryDialogForTest("Speaker 192.0.2.10 unreachable"),
                    )
                } finally {
                    controller.pause().stop().destroy()
                }
            }

            assertEquals("Expected 3 distinct cert messages", 3, certMessages.values.toSet().size)
            assertEquals("Expected 3 distinct handshake messages", 3, handshakeMessages.values.toSet().size)
            assertEquals("Expected 3 distinct connect messages", 3, connectMessages.values.toSet().size)
            assertEquals("Expected 3 distinct cert dialog titles", 3, certDialogTitles.values.toSet().size)
            assertEquals("Expected 3 distinct cert dialog footnotes", 3, certDialogFootnotes.values.toSet().size)

            assertTrue(certDialogFootnotes.getValue(AppLanguage.ZH_CN).contains("停用 adb 授权超时功能"))
            assertTrue(certDialogFootnotes.getValue(AppLanguage.EN).contains("Disable adb authorization timeout"))
            assertTrue(certDialogFootnotes.getValue(AppLanguage.JA).contains("adb 認証のタイムアウトを無効にする"))
        } finally {
            settingsStore.captureEngineMode = prevMode
            AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
        }
    }

    private fun collectTexts(root: View): List<String> {
        val out = mutableListOf<String>()
        if (root is TextView) {
            out += root.text?.toString().orEmpty()
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                out += collectTexts(root.getChildAt(i))
            }
        }
        return out
    }

    @Test
    fun wirelessDebuggingWifiSwitchCopyAndCompatibilityLabelAlignAcrossZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val keysToCheck = listOf(
            R.string.settings_capture_engine_sub,
            R.string.settings_shell_auth_title,
            R.string.settings_shell_auth_hint_wireless,
            R.string.settings_shell_auth_hint_shizuku,
            R.string.settings_shell_auth_hint_root,
            R.string.settings_shizuku_title,
            R.string.settings_root_title,
            R.string.wireless_dialog_need_pair_footnote,
            R.string.wireless_dialog_recovery_footnote,
            R.string.guide_tip_3,
            R.string.onboard_step4_detail_done,
            R.string.wireless_dialog_switch_standard,
        )

        for (key in keysToCheck) {
            val localized = langs.map { lang ->
                AppLocaleManager.saveSelectedLanguage(app, lang)
                AppLocaleManager.localizedContext(app).getString(key)
            }.toSet()
            assertEquals("Expected 3 distinct translations for key=$key", 3, localized.size)
        }

        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        val zhCtx = AppLocaleManager.localizedContext(app)
        assertEquals(
            WirelessDebugOnboardingState.Strings.DEFAULT_ZH.step4DetailDone,
            WirelessDebugOnboardingState.Strings.fromContext(zhCtx).step4DetailDone,
        )
        assertTrue(zhCtx.getString(R.string.wireless_dialog_switch_standard).contains(zhCtx.getString(R.string.engine_standard)))
        assertTrue(zhCtx.getString(R.string.settings_capture_engine_sub).contains("Wi-Fi"))
        assertTrue(zhCtx.getString(R.string.wireless_dialog_recovery_footnote).contains("Wi-Fi"))
        assertTrue(zhCtx.getString(R.string.guide_tip_3).contains("Wi-Fi"))

        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.EN)
        val enCtx = AppLocaleManager.localizedContext(app)
        assertTrue(enCtx.getString(R.string.wireless_dialog_switch_standard).contains(enCtx.getString(R.string.engine_standard)))
        assertTrue(enCtx.getString(R.string.settings_capture_engine_sub).contains("Wi-Fi"))
        assertTrue(enCtx.getString(R.string.wireless_dialog_recovery_footnote).contains("Wi-Fi"))
        assertTrue(enCtx.getString(R.string.guide_tip_3).contains("Wi-Fi"))
        assertTrue(enCtx.getString(R.string.onboard_step4_detail_done).contains("Wi-Fi"))

        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.JA)
        val jaCtx = AppLocaleManager.localizedContext(app)
        assertTrue(jaCtx.getString(R.string.wireless_dialog_switch_standard).contains(jaCtx.getString(R.string.engine_standard)))
        assertTrue(jaCtx.getString(R.string.settings_capture_engine_sub).contains("Wi-Fi"))
        assertTrue(jaCtx.getString(R.string.wireless_dialog_recovery_footnote).contains("Wi-Fi"))
        assertTrue(jaCtx.getString(R.string.guide_tip_3).contains("Wi-Fi"))
        assertTrue(jaCtx.getString(R.string.onboard_step4_detail_done).contains("Wi-Fi"))

        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
    }
}
