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
}
