package com.cozyting.app

import android.content.Intent
import android.os.Looper
import android.service.quicksettings.TileService
import android.view.View
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.FavoriteAudioSource
import com.cozyting.app.capture.LaunchableApp
import com.cozyting.app.capture.PackageIdentity
import com.cozyting.app.capture.PackageIdentityLookup
import com.cozyting.app.capture.PrefsTargetAppStore
import com.cozyting.app.capture.TargetAppSelection
import com.cozyting.app.cast.CastRouteSelection
import com.cozyting.app.cast.NowPlayingInfo
import com.cozyting.app.compat.QuickSettingsTileCompat
import com.cozyting.app.ui.AppLanguage
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.PrefsCastSettingsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QuickCastPanelAndTileTest {

    @After
    fun resetServiceState() {
        CastService.running.set(false)
        CastService.source = "app"
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = ""
        CastService.targetLabel = ""
        CastService.targetAutoDetected = false
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
    }

    @Test
    fun quickSettingsTileCompat_gatesRequestAddTileToApi33Plus() {
        assertFalse(QuickSettingsTileCompat.canRequestAddTile(29))
        assertFalse(QuickSettingsTileCompat.canRequestAddTile(32))
        assertTrue(QuickSettingsTileCompat.canRequestAddTile(33))
        assertTrue(QuickSettingsTileCompat.canRequestAddTile(36))
    }

    @Test
    fun quickSettingsTileCompat_gatesWindowBlurToApi31Plus() {
        assertFalse(QuickSettingsTileCompat.supportsWindowBlurBehind(29))
        assertFalse(QuickSettingsTileCompat.supportsWindowBlurBehind(30))
        assertTrue(QuickSettingsTileCompat.supportsWindowBlurBehind(31))
        assertTrue(QuickSettingsTileCompat.supportsWindowBlurBehind(36))
    }

    @Test
    fun quickTileAndPanelStringsLocalizedInZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val labels = mutableSetOf<String>()
        val actions = mutableSetOf<String>()
        val settingsTitles = mutableSetOf<String>()

        for (lang in listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)) {
            AppLocaleManager.saveSelectedLanguage(app, lang)
            val ctx = AppLocaleManager.localizedContext(app)
            assertTrue(ctx.getString(R.string.qs_tile_label).isNotBlank())
            assertTrue(ctx.getString(R.string.qs_tile_sub_idle).isNotBlank())
            assertTrue(ctx.getString(R.string.qs_tile_sub_casting_fmt, 2, 40).contains("40%"))
            assertTrue(ctx.getString(R.string.qs_tile_sub_paused_fmt, 2).contains("2"))
            assertTrue(ctx.getString(R.string.quick_panel_open_app).isNotBlank())
            assertTrue(ctx.getString(R.string.quick_panel_done).isNotBlank())
            assertTrue(ctx.getString(R.string.quick_panel_source_title).isNotBlank())
            assertTrue(ctx.getString(R.string.quick_panel_source_choose).isNotBlank())
            assertTrue(ctx.getString(R.string.quick_panel_source_global_badge).isNotBlank())
            assertTrue(ctx.getString(R.string.settings_qs_tile_guide_msg).isNotBlank())
            assertTrue(ctx.getString(R.string.settings_qs_tile_added_badge).isNotBlank())
            assertTrue(ctx.getString(R.string.main_qs_tile_tip_title).isNotBlank())
            assertTrue(ctx.getString(R.string.main_qs_tile_tip_sub).isNotBlank())
            assertTrue(ctx.getString(R.string.main_qs_tile_tip_dismiss_cd).isNotBlank())

            labels += ctx.getString(R.string.qs_tile_label)
            actions += ctx.getString(R.string.cast_action_devices_volume)
            settingsTitles += ctx.getString(R.string.settings_qs_tile_title)
        }
        assertEquals(3, actions.size)
        assertEquals(3, settingsTitles.size)
        assertTrue(labels.contains("窝爱听"))
        assertTrue(labels.contains("CozyTing"))
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.SYSTEM)
    }

    @Test
    fun quickCastPanelActivity_rendersWithoutCrashInPreviewMode() {
        val intent = QuickCastPanelActivity.createLaunchIntent(RuntimeEnvironment.getApplication())
            .putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent)
            .setup()
        val activity = controller.get()
        assertNotNull(activity.window.decorView)
        val openAppMatches = ArrayList<android.view.View>()
        activity.window.decorView.findViewsWithText(
            openAppMatches,
            activity.getString(R.string.quick_panel_open_app),
            android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION,
        )
        assertEquals(1, openAppMatches.size)
        controller.pause().stop().destroy()
    }

    @Test
    fun settingsActivity_rendersQuickTileEntryWithoutCrash() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        assertNotNull(activity.window.decorView)
        controller.pause().stop().destroy()
    }

    @Test
    fun qsTilePreferencesIntent_resolvesToMainActivity() {
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(TileService.ACTION_QS_TILE_PREFERENCES).setPackage(app.packageName)
        val resolved = app.packageManager.queryIntentActivities(intent, 0)
        assertTrue(
            "Expected MainActivity to handle ACTION_QS_TILE_PREFERENCES",
            resolved.any { it.activityInfo.name == MainActivity::class.java.name },
        )
    }

    @Test
    fun qsTileOnboardingFlags_persistAndControlVisibility() {
        val app = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(app)
        assertFalse(store.qsTileAdded)
        assertFalse(store.qsTileTipDismissed)

        store.qsTileAdded = true
        assertTrue(PrefsCastSettingsStore(app).qsTileAdded)

        store.qsTileAdded = false
        store.qsTileTipDismissed = true
        assertFalse(PrefsCastSettingsStore(app).qsTileAdded)
        assertTrue(PrefsCastSettingsStore(app).qsTileTipDismissed)

        // Reset clean state
        store.qsTileTipDismissed = false
    }

    @Test
    fun quickCastPanelActivity_rendersAudioSourceChipsAndAutoBadge() {
        val intent = QuickCastPanelActivity.createLaunchIntent(RuntimeEnvironment.getApplication())
            .putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent).setup()
        val activity = controller.get()

        val apps = listOf(
            LaunchableApp("com.example.music", "Mock Music", hasMainLauncher = true),
            LaunchableApp("com.example.podcast", "Mock Podcast", hasMainLauncher = true),
        )
        val favs = listOf(
            FavoriteAudioSource("com.example.music", autoDetectEnabled = true),
            FavoriteAudioSource("com.example.podcast", autoDetectEnabled = false),
        )
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable(""),
            previewDevices = listOf(
                CastRouteSelection.Device("this", "This device", CastRouteSelection.Kind.THIS_DEVICE, true, selected = true),
            ),
            previewSelectedSpeakerIds = emptySet(),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Mock Music",
            previewMasterVolume = 35,
            previewSpeakerVolumes = emptyMap(),
            previewCasting = false,
            previewStats = null,
            previewLaunchableApps = apps,
            previewFavoriteSources = favs,
            previewAutoDetected = true,
        )

        val root = activity.window.decorView
        assertNotNull(root.findViewWithTag<View>(QuickCastPanelActivity.TAG_SOURCE_CHIP_PREFIX + "com.example.music"))
        assertNotNull(root.findViewWithTag<View>(QuickCastPanelActivity.TAG_SOURCE_CHIP_PREFIX + "com.example.podcast"))
        val autoMatches = ArrayList<View>()
        root.findViewsWithText(autoMatches, activity.getString(R.string.main_source_auto_badge), View.FIND_VIEWS_WITH_TEXT)
        assertTrue(autoMatches.any { it.visibility == View.VISIBLE })
        controller.pause().stop().destroy()
    }

    @Test
    fun quickCastPanelActivity_clickingSourceChipWhileIdlePersistsSelection() {
        val app = RuntimeEnvironment.getApplication()
        val targetStore = PrefsTargetAppStore(app)
        targetStore.saveSelection(TargetAppSelection("com.example.music", "Mock Music", "CERT_MUSIC"))

        val intent = QuickCastPanelActivity.createLaunchIntent(app).putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent).setup()
        val activity = controller.get()
        activity.resolveExecutorForTest = { it.run() }
        activity.packageIdentityLookupForTest = object : PackageIdentityLookup {
            override fun lookup(packageName: String): PackageIdentity? = when (packageName) {
                "com.example.podcast" -> PackageIdentity(
                    packageName = packageName,
                    uid = 10_202,
                    signingCertSha256 = "CERT_PODCAST",
                    sameUser = true,
                    sharedUserId = null,
                    packagesSharingUid = listOf(packageName),
                )
                else -> null
            }
        }

        val apps = listOf(
            LaunchableApp("com.example.music", "Mock Music", hasMainLauncher = true),
            LaunchableApp("com.example.podcast", "Mock Podcast", hasMainLauncher = true),
        )
        val favs = listOf(
            FavoriteAudioSource("com.example.music", autoDetectEnabled = true),
            FavoriteAudioSource("com.example.podcast", autoDetectEnabled = true),
        )
        activity.applyUiPreviewStateForTest(
            isDark = false,
            previewNowPlaying = NowPlayingInfo.unavailable(""),
            previewDevices = listOf(
                CastRouteSelection.Device("this", "This device", CastRouteSelection.Kind.THIS_DEVICE, true, selected = true),
            ),
            previewSelectedSpeakerIds = emptySet(),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Mock Music",
            previewMasterVolume = 35,
            previewSpeakerVolumes = emptyMap(),
            previewCasting = false,
            previewStats = null,
            previewLaunchableApps = apps,
            previewFavoriteSources = favs,
        )

        val podcastChip = activity.window.decorView.findViewWithTag<View>(
            QuickCastPanelActivity.TAG_SOURCE_CHIP_PREFIX + "com.example.podcast",
        )
        assertNotNull(podcastChip)
        podcastChip.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val saved = targetStore.loadSelection()
        assertEquals("com.example.podcast", saved?.packageName)
        assertEquals("Mock Podcast", saved?.label)
        assertEquals("CERT_PODCAST", saved?.signingCertSha256)
        controller.pause().stop().destroy()
    }

    @Test
    fun quickCastPanelActivity_clickingSourceChipWhileCastingSendsHotSwitchIntent() {
        val app = RuntimeEnvironment.getApplication()
        val targetStore = PrefsTargetAppStore(app)
        targetStore.saveSelection(TargetAppSelection("com.example.music", "Mock Music", "CERT_MUSIC"))

        CastService.running.set(true)
        CastService.source = "app"
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.music"
        CastService.targetLabel = "Mock Music"

        val intent = QuickCastPanelActivity.createLaunchIntent(app).putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent).setup()
        val activity = controller.get()
        activity.resolveExecutorForTest = { it.run() }
        activity.packageIdentityLookupForTest = object : PackageIdentityLookup {
            override fun lookup(packageName: String): PackageIdentity? = when (packageName) {
                "com.example.podcast" -> PackageIdentity(
                    packageName = packageName,
                    uid = 10_203,
                    signingCertSha256 = "CERT_PODCAST",
                    sameUser = true,
                    sharedUserId = null,
                    packagesSharingUid = listOf(packageName),
                )
                else -> null
            }
        }

        val apps = listOf(
            LaunchableApp("com.example.music", "Mock Music", hasMainLauncher = true),
            LaunchableApp("com.example.podcast", "Mock Podcast", hasMainLauncher = true),
        )
        val favs = listOf(
            FavoriteAudioSource("com.example.music", autoDetectEnabled = true),
            FavoriteAudioSource("com.example.podcast", autoDetectEnabled = true),
        )
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable(""),
            previewDevices = listOf(
                CastRouteSelection.Device("this", "This device", CastRouteSelection.Kind.THIS_DEVICE, true, selected = false),
                CastRouteSelection.Device("192.0.2.10", "Speaker-0001", CastRouteSelection.Kind.SPEAKER, castable = true, selected = true),
            ),
            previewSelectedSpeakerIds = setOf("192.0.2.10"),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Mock Music",
            previewMasterVolume = 40,
            previewSpeakerVolumes = mapOf("192.0.2.10" to 40),
            previewCasting = true,
            previewStats = null,
            previewLaunchableApps = apps,
            previewFavoriteSources = favs,
        )

        val podcastChip = activity.window.decorView.findViewWithTag<View>(
            QuickCastPanelActivity.TAG_SOURCE_CHIP_PREFIX + "com.example.podcast",
        )
        assertNotNull(podcastChip)
        podcastChip.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val startedService = shadowOf(activity).nextStartedService
        assertNotNull(startedService)
        assertEquals(CastService.ACTION_SWITCH_SOURCE, startedService.action)
        assertEquals("com.example.podcast", startedService.getStringExtra(CastService.EXTRA_TARGET_PACKAGE))
        assertEquals("Mock Podcast", startedService.getStringExtra(CastService.EXTRA_TARGET_LABEL))
        // 投送中热切换不提前覆盖持久化选中项，待 CastService 热切成功后统一落盘
        assertEquals("com.example.music", targetStore.loadSelection()?.packageName)
        controller.pause().stop().destroy()
    }

    @Test
    fun quickCastPanelActivity_clickingManageLaunchesAppPicker() {
        val app = RuntimeEnvironment.getApplication()
        val intent = QuickCastPanelActivity.createLaunchIntent(app).putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent).setup()
        val activity = controller.get()

        val manageMatches = ArrayList<View>()
        activity.window.decorView.findViewsWithText(
            manageMatches,
            activity.getString(R.string.main_source_manage),
            View.FIND_VIEWS_WITH_TEXT,
        )
        assertEquals(1, manageMatches.size)
        (manageMatches.first().parent as View).performClick()

        val started = shadowOf(activity).nextStartedActivityForResult
        assertNotNull(started)
        assertEquals(AppPickerActivity::class.java.name, started.intent.component?.className)
        controller.pause().stop().destroy()
    }

    @Test
    fun quickCastPanelActivity_globalMediaModeShowsBadgeAndRestoresSingleAppOnPick() {
        val app = RuntimeEnvironment.getApplication()
        val settings = PrefsCastSettingsStore(app)
        settings.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settings.captureScopeMode = CaptureScopeMode.GLOBAL_MEDIA

        val intent = QuickCastPanelActivity.createLaunchIntent(app).putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent).setup()
        val activity = controller.get()
        activity.resolveExecutorForTest = { it.run() }
        activity.packageIdentityLookupForTest = object : PackageIdentityLookup {
            override fun lookup(packageName: String): PackageIdentity? = PackageIdentity(
                packageName = packageName,
                uid = 10_204,
                signingCertSha256 = "CERT_MUSIC",
                sameUser = true,
                sharedUserId = null,
                packagesSharingUid = listOf(packageName),
            )
        }

        val apps = listOf(
            LaunchableApp("com.example.music", "Mock Music", hasMainLauncher = true),
        )
        val favs = listOf(
            FavoriteAudioSource("com.example.music", autoDetectEnabled = true),
        )
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable(""),
            previewDevices = listOf(
                CastRouteSelection.Device("this", "This device", CastRouteSelection.Kind.THIS_DEVICE, true, selected = true),
            ),
            previewSelectedSpeakerIds = emptySet(),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Mock Music",
            previewMasterVolume = 35,
            previewSpeakerVolumes = emptyMap(),
            previewCasting = false,
            previewStats = null,
            previewLaunchableApps = apps,
            previewFavoriteSources = favs,
        )

        val globalBadgeMatches = ArrayList<View>()
        activity.window.decorView.findViewsWithText(
            globalBadgeMatches,
            activity.getString(R.string.quick_panel_source_global_badge),
            View.FIND_VIEWS_WITH_TEXT,
        )
        assertTrue(globalBadgeMatches.any { it.visibility == View.VISIBLE })

        val musicChip = activity.window.decorView.findViewWithTag<View>(
            QuickCastPanelActivity.TAG_SOURCE_CHIP_PREFIX + "com.example.music",
        )
        assertNotNull(musicChip)
        musicChip.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(CaptureScopeMode.SINGLE_APP, settings.captureScopeMode)
        controller.pause().stop().destroy()
    }
}
