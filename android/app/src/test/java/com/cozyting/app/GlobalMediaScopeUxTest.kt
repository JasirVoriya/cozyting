package com.cozyting.app

import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.FavoriteAudioSource
import com.cozyting.app.capture.LaunchableApp
import com.cozyting.app.capture.PackageIdentity
import com.cozyting.app.capture.PackageIdentityLookup
import com.cozyting.app.capture.TargetAppSelection
import com.cozyting.app.cast.NowPlayingInfo
import com.cozyting.app.ui.AppLanguage
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.PrefsCastSettingsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class GlobalMediaScopeUxTest {

    private val ctx get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        CastService.running.set(false)
        CastService.source = "silent"
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = ""
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
    }

    @After
    fun tearDown() {
        CastService.running.set(false)
        CastService.source = "silent"
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = ""
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
        AppLocaleManager.saveSelectedLanguage(ctx, AppLanguage.SYSTEM)
    }

    @Test
    fun policyDecidesScopeDisplayAndPickOutcomesCorrectly() {
        assertTrue(
            GlobalMediaScopeUxPolicy.isDisplayingGlobalMedia(
                configuredEngine = CaptureEngineMode.WIRELESS_DEBUG,
                configuredScope = CaptureScopeMode.GLOBAL_MEDIA,
                serviceRunning = false,
                activeServiceSource = "silent",
                activeServiceScope = CaptureScopeMode.SINGLE_APP,
            ),
        )
        assertTrue(
            GlobalMediaScopeUxPolicy.isDisplayingGlobalMedia(
                configuredEngine = CaptureEngineMode.WIRELESS_DEBUG,
                configuredScope = CaptureScopeMode.SINGLE_APP,
                serviceRunning = true,
                activeServiceSource = "app",
                activeServiceScope = CaptureScopeMode.GLOBAL_MEDIA,
            ),
        )
        assertFalse(
            GlobalMediaScopeUxPolicy.isDisplayingGlobalMedia(
                configuredEngine = CaptureEngineMode.STANDARD,
                configuredScope = CaptureScopeMode.GLOBAL_MEDIA,
                serviceRunning = false,
                activeServiceSource = "silent",
                activeServiceScope = CaptureScopeMode.SINGLE_APP,
            ),
        )

        assertEquals(
            GlobalMediaScopeUxPolicy.PickOutcome.AUTO_SWITCH_TO_SINGLE_APP,
            GlobalMediaScopeUxPolicy.decideManualAppPick(
                configuredEngine = CaptureEngineMode.WIRELESS_DEBUG,
                configuredScope = CaptureScopeMode.GLOBAL_MEDIA,
                supportsShellSingleAppPolicy = true,
                serviceRunning = false,
                activeServiceSource = "silent",
                activeServiceScope = CaptureScopeMode.SINGLE_APP,
            ),
        )
        assertEquals(
            GlobalMediaScopeUxPolicy.PickOutcome.SWITCH_TO_SINGLE_APP_ON_NEXT_CAST,
            GlobalMediaScopeUxPolicy.decideManualAppPick(
                configuredEngine = CaptureEngineMode.WIRELESS_DEBUG,
                configuredScope = CaptureScopeMode.GLOBAL_MEDIA,
                supportsShellSingleAppPolicy = true,
                serviceRunning = true,
                activeServiceSource = "app",
                activeServiceScope = CaptureScopeMode.GLOBAL_MEDIA,
            ),
        )
        assertEquals(
            GlobalMediaScopeUxPolicy.PickOutcome.KEEP_GLOBAL_MEDIA_API30_ONLY,
            GlobalMediaScopeUxPolicy.decideManualAppPick(
                configuredEngine = CaptureEngineMode.WIRELESS_DEBUG,
                configuredScope = CaptureScopeMode.GLOBAL_MEDIA,
                supportsShellSingleAppPolicy = false,
                serviceRunning = false,
                activeServiceSource = "silent",
                activeServiceScope = CaptureScopeMode.SINGLE_APP,
            ),
        )
        assertEquals(
            GlobalMediaScopeUxPolicy.PickOutcome.NORMAL_SINGLE_APP_FLOW,
            GlobalMediaScopeUxPolicy.decideManualAppPick(
                configuredEngine = CaptureEngineMode.WIRELESS_DEBUG,
                configuredScope = CaptureScopeMode.SINGLE_APP,
                supportsShellSingleAppPolicy = true,
                serviceRunning = false,
                activeServiceSource = "silent",
                activeServiceScope = CaptureScopeMode.SINGLE_APP,
            ),
        )
    }

    @Test
    fun mainActivityInGlobalMedia_doesNotHighlightChips_andAutoSwitchesBackToSingleAppOnApi34() {
        val settings = PrefsCastSettingsStore(ctx)
        settings.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settings.captureScopeMode = CaptureScopeMode.GLOBAL_MEDIA
        settings.sourceMode = "app"

        val pkgA = "com.example.music.a"
        val pkgB = "com.example.music.b"

        val activity = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent().putExtra("ui_preview", true),
        ).setup().get()
        activity.packageIdentityLookupForTest = object : PackageIdentityLookup {
            override fun lookup(packageName: String): PackageIdentity? = when (packageName) {
                pkgA -> PackageIdentity(pkgA, uid = 10204, null, listOf(pkgA), sameUser = true, signingCertSha256 = "cert-a")
                pkgB -> PackageIdentity(pkgB, uid = 10205, null, listOf(pkgB), sameUser = true, signingCertSha256 = "cert-b")
                else -> null
            }
        }
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable(""),
            previewDevices = emptyList(),
            previewLaunchableApps = listOf(
                LaunchableApp(pkgA, "Music A", hasMainLauncher = true),
                LaunchableApp(pkgB, "Music B", hasMainLauncher = true),
            ),
            previewFavoriteSources = listOf(
                FavoriteAudioSource(pkgA, autoDetectEnabled = true),
                FavoriteAudioSource(pkgB, autoDetectEnabled = true),
            ),
            previewSelectedPackage = pkgA,
            previewSelectedLabel = "Music A",
        )
        shadowOf(Looper.getMainLooper()).idle()

        val (titleBefore, subBefore, subMaxLinesBefore) = activity.currentTargetDisplayForTest()
        assertEquals(activity.getString(R.string.main_source_global_title), titleBefore)
        assertEquals(activity.getString(R.string.main_source_global_sub), subBefore)
        assertTrue("全局媒体主卡副标题应支持多行完整显示 ($subMaxLinesBefore)", subMaxLinesBefore >= 2)

        val chipsBefore = activity.currentQuickChipStatesForTest()
        assertEquals(2, chipsBefore.size)
        assertTrue("全局媒体模式下不应高亮历史单 App 快捷胶囊", chipsBefore.none { it.second })

        // 点击此前曾选过的同一 App 快捷胶囊：在全局媒体模式下不得被 early-return 吞掉，必须切回单 App 隔离
        val chipA = findQuickChipByLabel(activity.window.decorView, "Music A")
        assertNotNull("应能找到 Music A 快捷胶囊", chipA)
        chipA!!.performClick()
        waitForMainLooperCondition {
            settings.captureScopeMode == CaptureScopeMode.SINGLE_APP
        }

        assertEquals(CaptureScopeMode.SINGLE_APP, settings.captureScopeMode)
        val (titleAfter, subAfter, _) = activity.currentTargetDisplayForTest()
        assertEquals(activity.getString(R.string.main_source_selected, "Music A"), titleAfter)
        assertEquals(pkgA, subAfter)

        val chipsAfter = activity.currentQuickChipStatesForTest()
        assertTrue("切回单 App 隔离后应高亮当前选中的 Music A 胶囊", chipsAfter.any { it.first == "Music A" && it.second })

        val (bannerKind, bannerText) = activity.currentStatusBannerForTest()
        assertEquals("TRANSIENT_INFO", bannerKind)
        assertEquals(activity.getString(R.string.main_status_switched_single_app, "Music A"), bannerText)
    }

    @Test
    fun mainActivityWhileCastingInGlobalMedia_keepsHonestGlobalDisplayAndWarnsNextCast() {
        val settings = PrefsCastSettingsStore(ctx)
        settings.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settings.captureScopeMode = CaptureScopeMode.GLOBAL_MEDIA
        settings.sourceMode = "app"

        val pkgA = "com.example.music.a"
        val pkgB = "com.example.music.b"
        val activity = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent().putExtra("ui_preview", true),
        ).setup().get()
        activity.applyUiPreviewStateForTest(
            isDark = false,
            previewNowPlaying = NowPlayingInfo.unavailable(""),
            previewDevices = emptyList(),
            previewLaunchableApps = listOf(
                LaunchableApp(pkgA, "Music A", hasMainLauncher = true),
                LaunchableApp(pkgB, "Music B", hasMainLauncher = true),
            ),
            previewFavoriteSources = listOf(
                FavoriteAudioSource(pkgA, autoDetectEnabled = true),
                FavoriteAudioSource(pkgB, autoDetectEnabled = true),
            ),
            previewSelectedPackage = pkgA,
            previewSelectedLabel = "Music A",
            previewCasting = true,
        )
        CastService.source = "app"
        CastService.activeScopeMode = CaptureScopeMode.GLOBAL_MEDIA
        CastService.targetPackage = ""

        activity.applyManualTargetSelectionForTest(
            TargetAppSelection(pkgB, "Music B", "cert-b"),
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(CaptureScopeMode.SINGLE_APP, settings.captureScopeMode)
        val (titleDuringCast, _, _) = activity.currentTargetDisplayForTest()
        assertEquals(
            "仍在全局媒体投送中时主卡应如实保留全局媒体提示",
            activity.getString(R.string.main_source_global_title),
            titleDuringCast,
        )
        assertTrue("仍在全局媒体投送中时胶囊不应伪高亮", activity.currentQuickChipStatesForTest().none { it.second })

        val (bannerKind, bannerText) = activity.currentStatusBannerForTest()
        assertEquals("ACTION_ALERT", bannerKind)
        assertEquals(activity.getString(R.string.main_alert_switched_single_app_next_cast, "Music B"), bannerText)
    }

    @Test
    @Config(sdk = [31])
    fun mainActivityInGlobalMediaOnApi31_keepsGlobalScopeAndShowsClearGuidance() {
        val settings = PrefsCastSettingsStore(ctx)
        settings.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settings.captureScopeMode = CaptureScopeMode.GLOBAL_MEDIA
        settings.sourceMode = "app"

        val pkgA = "com.example.music.a"
        val activity = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent().putExtra("ui_preview", true),
        ).setup().get()
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable(""),
            previewDevices = emptyList(),
            previewLaunchableApps = listOf(LaunchableApp(pkgA, "Music A", hasMainLauncher = true)),
            previewFavoriteSources = listOf(FavoriteAudioSource(pkgA, autoDetectEnabled = true)),
            previewSelectedPackage = pkgA,
            previewSelectedLabel = "Music A",
        )

        val (titleBefore, subBefore, subMaxLinesBefore) = activity.currentTargetDisplayForTest()
        assertEquals(activity.getString(R.string.main_source_global_title), titleBefore)
        assertEquals(activity.getString(R.string.main_source_global_sub_api30), subBefore)
        assertTrue(subMaxLinesBefore >= 2)

        activity.applyManualTargetSelectionForTest(
            TargetAppSelection(pkgA, "Music A", "cert-a"),
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(CaptureScopeMode.GLOBAL_MEDIA, settings.captureScopeMode)
        assertTrue(activity.currentQuickChipStatesForTest().none { it.second })
        val (bannerKind, bannerText) = activity.currentStatusBannerForTest()
        assertEquals("ACTION_ALERT", bannerKind)
        assertEquals(activity.getString(R.string.main_alert_global_only_api30, "Music A"), bannerText)
    }

    @Test
    fun newGlobalScopeStringsAreLocalizedAcrossZhEnJa() {
        val keys = listOf(
            R.string.settings_scope_global_media_hint to emptyArray<Any>(),
            R.string.main_source_global_sub to emptyArray<Any>(),
            R.string.main_source_global_sub_api30 to emptyArray<Any>(),
            R.string.main_status_switched_single_app to arrayOf("Music"),
            R.string.main_alert_switched_single_app_next_cast to arrayOf("Music"),
            R.string.main_alert_global_only_api30 to arrayOf("Music"),
        )
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        for ((resId, args) in keys) {
            val localized = langs.map { lang ->
                AppLocaleManager.saveSelectedLanguage(ctx, lang)
                val locCtx = AppLocaleManager.localizedContext(ctx)
                if (args.isEmpty()) locCtx.getString(resId) else locCtx.getString(resId, *args)
            }
            assertTrue("All localized strings must be non-blank", localized.all { it.isNotBlank() })
            assertEquals("Expected distinct zh/en/ja copy for resId=$resId", 3, localized.toSet().size)
        }
    }

    private fun waitForMainLooperCondition(timeoutMs: Long = 2000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out waiting for async UI action", predicate())
    }

    private fun findQuickChipByLabel(root: View, label: String): View? {
        if (root is ViewGroup && root.isClickable) {
            val hasLabel = (0 until root.childCount).any { idx ->
                val child = root.getChildAt(idx)
                child is TextView && child.text?.toString() == label
            }
            if (hasLabel) return root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findQuickChipByLabel(root.getChildAt(i), label)
                if (found != null) return found
            }
        }
        return null
    }
}
