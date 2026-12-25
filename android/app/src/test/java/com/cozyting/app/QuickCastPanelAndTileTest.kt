package com.cozyting.app

import android.content.Intent
import android.os.Looper
import android.service.quicksettings.TileService
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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

    @Test
    fun computeViewportBudget_adaptsBetweenPortraitLandscapeAndSplitScreen() {
        val portrait = QuickCastPanelActivity.computeViewportBudget(
            availableWidthPx = 1236, // 412dp @ 3x
            availableHeightPx = 2745, // 915dp @ 3x
            density = 3f,
        )
        assertFalse(portrait.useWholeCardScroll)
        assertEquals(1080, portrait.cardWidthPx) // 360dp
        assertEquals(2673, portrait.maxCardHeightPx) // 915dp - 24dp

        val landscapeRedMagic = QuickCastPanelActivity.computeViewportBudget(
            availableWidthPx = 2480, // ~902dp @ 2.75x
            availableHeightPx = 1116, // ~406dp @ 2.75x
            density = 2.75f,
        )
        assertTrue(landscapeRedMagic.useWholeCardScroll)
        assertEquals((360 * 2.75f).toInt(), landscapeRedMagic.cardWidthPx)
        assertTrue(landscapeRedMagic.maxCardHeightPx < 1116)

        val splitScreenNarrow = QuickCastPanelActivity.computeViewportBudget(
            availableWidthPx = 780, // 260dp @ 3x
            availableHeightPx = 1080, // 360dp @ 3x
            density = 3f,
        )
        assertTrue(splitScreenNarrow.useWholeCardScroll)
        assertTrue(splitScreenNarrow.cardWidthPx < 780)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xxhdpi")
    fun quickCastPanelActivity_landscapeViewportFitsWithinBoundsAndScrollsToAllSpeakers() {
        val app = RuntimeEnvironment.getApplication()
        val intent = QuickCastPanelActivity.createLaunchIntent(app).putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent).setup()
        val activity = controller.get()

        val devices = listOf(
            CastRouteSelection.Device("this", "This device", CastRouteSelection.Kind.THIS_DEVICE, true, selected = false),
            CastRouteSelection.Device("192.0.2.10", "Speaker-0001", CastRouteSelection.Kind.SPEAKER, castable = true, selected = true),
            CastRouteSelection.Device("192.0.2.11", "Speaker-0002", CastRouteSelection.Kind.SPEAKER, castable = true, selected = true),
            CastRouteSelection.Device("192.0.2.12", "Speaker-0003", CastRouteSelection.Kind.SPEAKER, castable = true, selected = false),
            CastRouteSelection.Device("192.0.2.13", "Speaker-0004", CastRouteSelection.Kind.SPEAKER, castable = true, selected = false),
        )
        val apps = listOf(
            LaunchableApp("com.example.music", "Mock Music", hasMainLauncher = true),
            LaunchableApp("com.example.podcast", "Mock Podcast", hasMainLauncher = true),
            LaunchableApp("com.example.hifi", "Mock HiFi", hasMainLauncher = true),
        )
        val favs = listOf(
            FavoriteAudioSource("com.example.music", autoDetectEnabled = true),
            FavoriteAudioSource("com.example.podcast", autoDetectEnabled = false),
            FavoriteAudioSource("com.example.hifi", autoDetectEnabled = true),
        )
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo(
                title = "Night Voyager",
                artist = "Starlight Ensemble",
                durationMs = 240_000L,
                positionMs = 60_000L,
                isPlaying = true,
                artwork = null,
                sourcePackage = "com.example.music",
                available = true,
                placeholderReasonZh = "",
            ),
            previewDevices = devices,
            previewSelectedSpeakerIds = setOf("192.0.2.10", "192.0.2.11"),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Mock Music",
            previewMasterVolume = 45,
            previewSpeakerVolumes = mapOf("192.0.2.10" to 45, "192.0.2.11" to 40),
            previewCasting = true,
            previewStats = null,
            previewLaunchableApps = apps,
            previewFavoriteSources = favs,
            previewAutoDetected = true,
        )

        val dm = activity.resources.displayMetrics
        val content = activity.findViewById<View>(android.R.id.content)
        content.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY),
        )
        content.layout(0, 0, dm.widthPixels, dm.heightPixels)

        val card = content.findViewWithTag<View>(QuickCastPanelActivity.TAG_PANEL_CARD)
        val cardScroll = content.findViewWithTag<ScrollView>(QuickCastPanelActivity.TAG_CARD_SCROLL)
        val nestedListScroll = content.findViewWithTag<ScrollView>(QuickCastPanelActivity.TAG_DEVICE_LIST_SCROLL)
        val lastRow = content.findViewWithTag<View>(QuickCastPanelActivity.TAG_DEVICE_ROW_PREFIX + "192.0.2.13")

        assertNotNull(card)
        assertNotNull("Expected whole-card ScrollView in tight landscape viewport", cardScroll)
        assertEquals("Should not nest vertical device list ScrollView inside card ScrollView", null, nestedListScroll)
        assertNotNull(lastRow)

        val expectedMargin = (12 * dm.density).toInt()
        assertTrue(
            "Card height (${card.height}) must fit inside landscape viewport (${dm.heightPixels - expectedMargin * 2})",
            card.height <= dm.heightPixels - expectedMargin * 2,
        )
        assertTrue("Card top (${card.top}) must respect vertical margin", card.top >= expectedMargin)
        assertTrue("Card bottom (${card.bottom}) must not clip off-screen", card.bottom <= dm.heightPixels - expectedMargin)

        val scrollContent = cardScroll.getChildAt(0)
        assertTrue(
            "Whole-card content (${scrollContent.height}) should overflow scroll viewport (${cardScroll.height})",
            scrollContent.height > cardScroll.height,
        )
        assertTrue("Card scroll container must be vertically scrollable downward", cardScroll.canScrollVertically(1))

        val maxScrollY = scrollContent.height - cardScroll.height
        cardScroll.scrollTo(0, maxScrollY)
        assertTrue("Scrolled card should be able to scroll back up", cardScroll.canScrollVertically(-1))

        // Verify the bottom-most speaker row is brought fully into the scroll viewport when scrolled to bottom
        var rowTopInContent = 0
        var cursor: View? = lastRow
        while (cursor != null && cursor !== scrollContent) {
            rowTopInContent += cursor.top
            cursor = cursor.parent as? View
        }
        val visibleTop = rowTopInContent - cardScroll.scrollY
        val visibleBottom = visibleTop + lastRow.height
        assertTrue("Last speaker row top ($visibleTop) should be >= 0 after scrolling", visibleTop >= 0)
        assertTrue(
            "Last speaker row bottom ($visibleBottom) should fit inside scroll viewport (${cardScroll.height})",
            visibleBottom <= cardScroll.height,
        )
        assertTrue("Last speaker row should remain clickable", lastRow.isClickable)

        controller.pause().stop().destroy()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w902dp-h406dp-land-440dpi")
    fun quickCastPanelActivity_landscapeWithSystemInsetsAndCutoutFitsAndScrolls() {
        val app = RuntimeEnvironment.getApplication()
        val intent = QuickCastPanelActivity.createLaunchIntent(app).putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent).setup()
        val activity = controller.get()

        val devices = listOf(
            CastRouteSelection.Device("this", "This device", CastRouteSelection.Kind.THIS_DEVICE, true, selected = false),
            CastRouteSelection.Device("192.0.2.10", "Speaker-0001", CastRouteSelection.Kind.SPEAKER, castable = true, selected = true),
            CastRouteSelection.Device("192.0.2.11", "Speaker-0002", CastRouteSelection.Kind.SPEAKER, castable = true, selected = false),
            CastRouteSelection.Device("192.0.2.12", "Speaker-0003", CastRouteSelection.Kind.SPEAKER, castable = true, selected = false),
        )
        val apps = listOf(
            LaunchableApp("com.example.music", "Mock Music", hasMainLauncher = true),
            LaunchableApp("com.example.podcast", "Mock Podcast", hasMainLauncher = true),
        )
        activity.applyUiPreviewStateForTest(
            isDark = false,
            previewNowPlaying = NowPlayingInfo(
                title = "Night Voyager",
                artist = "Starlight Ensemble",
                durationMs = 240_000L,
                positionMs = 30_000L,
                isPlaying = true,
                artwork = null,
                sourcePackage = "com.example.music",
                available = true,
                placeholderReasonZh = "",
            ),
            previewDevices = devices,
            previewSelectedSpeakerIds = setOf("192.0.2.10"),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Mock Music",
            previewMasterVolume = 35,
            previewSpeakerVolumes = mapOf("192.0.2.10" to 35),
            previewCasting = true,
            previewStats = null,
            previewLaunchableApps = apps,
            previewFavoriteSources = listOf(
                FavoriteAudioSource("com.example.music", autoDetectEnabled = true),
                FavoriteAudioSource("com.example.podcast", autoDetectEnabled = false),
            ),
        )

        val dm = activity.resources.displayMetrics
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val scrim = content.getChildAt(0)
        val topInset = (28 * dm.density).toInt()
        val bottomInset = (16 * dm.density).toInt()
        val leftCutout = (36 * dm.density).toInt()
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, topInset, 0, bottomInset))
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(leftCutout, 0, 0, 0))
            .build()
        ViewCompat.dispatchApplyWindowInsets(scrim, insets)

        content.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY),
        )
        content.layout(0, 0, dm.widthPixels, dm.heightPixels)

        val card = content.findViewWithTag<View>(QuickCastPanelActivity.TAG_PANEL_CARD)
        val cardScroll = content.findViewWithTag<ScrollView>(QuickCastPanelActivity.TAG_CARD_SCROLL)
        val expectedMargin = (12 * dm.density).toInt()
        val maxUsableCardHeight = dm.heightPixels - topInset - bottomInset - expectedMargin * 2

        assertNotNull(card)
        assertNotNull(cardScroll)
        assertEquals(leftCutout, scrim.paddingLeft)
        assertEquals(topInset, scrim.paddingTop)
        assertEquals(bottomInset, scrim.paddingBottom)
        assertTrue(
            "Card height (${card.height}) must fit usable viewport minus insets ($maxUsableCardHeight)",
            card.height <= maxUsableCardHeight,
        )
        assertTrue("Card top (${card.top}) must clear top inset + margin", card.top >= topInset + expectedMargin)
        assertTrue(
            "Card bottom (${card.bottom}) must clear bottom inset + margin",
            card.bottom <= dm.heightPixels - bottomInset - expectedMargin,
        )
        assertTrue("Card scroll container must be vertically scrollable with 3 speakers", cardScroll.canScrollVertically(1))

        controller.pause().stop().destroy()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
    fun quickCastPanelActivity_portraitKeepsPinnedHeaderAndConstrainedDeviceListScroll() {
        val app = RuntimeEnvironment.getApplication()
        val intent = QuickCastPanelActivity.createLaunchIntent(app).putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent).setup()
        val activity = controller.get()

        val devices = buildList {
            add(CastRouteSelection.Device("this", "This device", CastRouteSelection.Kind.THIS_DEVICE, true, selected = false))
            for (i in 1..8) {
                add(
                    CastRouteSelection.Device(
                        id = "192.0.2.${10 + i}",
                        name = "Speaker-000$i",
                        kind = CastRouteSelection.Kind.SPEAKER,
                        castable = true,
                        selected = i == 1,
                    ),
                )
            }
        }
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo(
                title = "Night Voyager",
                artist = "Starlight Ensemble",
                durationMs = 240_000L,
                positionMs = 60_000L,
                isPlaying = true,
                artwork = null,
                sourcePackage = "com.example.music",
                available = true,
                placeholderReasonZh = "",
            ),
            previewDevices = devices,
            previewSelectedSpeakerIds = setOf("192.0.2.11"),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Mock Music",
            previewMasterVolume = 40,
            previewSpeakerVolumes = mapOf("192.0.2.11" to 40),
            previewCasting = true,
            previewStats = null,
            previewLaunchableApps = listOf(LaunchableApp("com.example.music", "Mock Music", hasMainLauncher = true)),
            previewFavoriteSources = listOf(FavoriteAudioSource("com.example.music", autoDetectEnabled = true)),
        )

        val dm = activity.resources.displayMetrics
        val content = activity.findViewById<View>(android.R.id.content)
        content.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY),
        )
        content.layout(0, 0, dm.widthPixels, dm.heightPixels)

        val card = content.findViewWithTag<View>(QuickCastPanelActivity.TAG_PANEL_CARD)
        val listScroll = content.findViewWithTag<ScrollView>(QuickCastPanelActivity.TAG_DEVICE_LIST_SCROLL)
        val wholeCardScroll = content.findViewWithTag<ScrollView>(QuickCastPanelActivity.TAG_CARD_SCROLL)

        assertNotNull(card)
        assertNotNull("Portrait should keep dedicated device-list ScrollView", listScroll)
        assertEquals("Portrait should not wrap entire card in outer ScrollView", null, wholeCardScroll)
        assertTrue("Portrait device list should scroll vertically with 8 speakers", listScroll.canScrollVertically(1))
        assertTrue("Portrait card height must stay within viewport", card.height <= dm.heightPixels - (24 * dm.density).toInt())
        assertTrue(
            "Device list scroll must stay within card padded height",
            listScroll.bottom <= card.height - card.paddingBottom,
        )

        controller.pause().stop().destroy()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h560dp-xxhdpi")
    fun quickCastPanelActivity_compactPortraitCapsListScrollToRemainingHeight() {
        val app = RuntimeEnvironment.getApplication()
        val intent = QuickCastPanelActivity.createLaunchIntent(app).putExtra("ui_preview", true)
        val controller = Robolectric.buildActivity(QuickCastPanelActivity::class.java, intent).setup()
        val activity = controller.get()

        val devices = buildList {
            add(CastRouteSelection.Device("this", "This device", CastRouteSelection.Kind.THIS_DEVICE, true, selected = false))
            for (i in 1..6) {
                add(
                    CastRouteSelection.Device(
                        id = "192.0.2.${20 + i}",
                        name = "Speaker-000$i",
                        kind = CastRouteSelection.Kind.SPEAKER,
                        castable = true,
                        selected = i == 1,
                    ),
                )
            }
        }
        activity.applyUiPreviewStateForTest(
            isDark = false,
            previewNowPlaying = NowPlayingInfo(
                title = "Night Voyager",
                artist = "Starlight Ensemble",
                durationMs = 240_000L,
                positionMs = 60_000L,
                isPlaying = true,
                artwork = null,
                sourcePackage = "com.example.music",
                available = true,
                placeholderReasonZh = "",
            ),
            previewDevices = devices,
            previewSelectedSpeakerIds = setOf("192.0.2.21"),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Mock Music",
            previewMasterVolume = 40,
            previewSpeakerVolumes = mapOf("192.0.2.21" to 40),
            previewCasting = true,
            previewStats = null,
            previewLaunchableApps = listOf(LaunchableApp("com.example.music", "Mock Music", hasMainLauncher = true)),
            previewFavoriteSources = listOf(FavoriteAudioSource("com.example.music", autoDetectEnabled = true)),
        )

        val dm = activity.resources.displayMetrics
        val content = activity.findViewById<View>(android.R.id.content)
        content.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY),
        )
        content.layout(0, 0, dm.widthPixels, dm.heightPixels)

        val card = content.findViewWithTag<View>(QuickCastPanelActivity.TAG_PANEL_CARD)
        val listScroll = content.findViewWithTag<ScrollView>(QuickCastPanelActivity.TAG_DEVICE_LIST_SCROLL)
        val expectedMargin = (12 * dm.density).toInt()

        assertNotNull(card)
        assertNotNull("Compact 560dp portrait should stay in pinned-header list-scroll mode", listScroll)
        assertTrue(
            "Compact portrait card height (${card.height}) must fit viewport (${dm.heightPixels - expectedMargin * 2})",
            card.height <= dm.heightPixels - expectedMargin * 2,
        )
        assertTrue("Compact portrait list must scroll vertically", listScroll.canScrollVertically(1))
        assertTrue(
            "Device list scroll (${listScroll.bottom}) must stay within card padded bounds (${card.height - card.paddingBottom})",
            listScroll.bottom <= card.height - card.paddingBottom,
        )

        controller.pause().stop().destroy()
    }
}
