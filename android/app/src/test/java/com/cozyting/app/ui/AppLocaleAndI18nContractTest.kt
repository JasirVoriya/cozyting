package com.cozyting.app.ui

import com.cozyting.app.R
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.shell.WirelessDebugOnboardingState
import com.cozyting.app.cast.CastNotificationFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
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
    fun wirelessDebuggingWifiSwitchCopyAndCompatibilityLabelAlignAcrossZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val keysToCheck = listOf(
            R.string.settings_capture_engine_sub,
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
