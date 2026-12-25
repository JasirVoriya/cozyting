package com.cozyting.app.compat

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.cozyting.app.CastService
import com.cozyting.app.MainActivity
import com.cozyting.app.R
import com.cozyting.app.SettingsActivity
import com.cozyting.app.cast.CastProtocol
import com.cozyting.app.cast.CastRouteSelection
import com.cozyting.app.cast.NowPlayingInfo
import com.cozyting.app.compat.OemKeepAliveHelper.LaunchTargetKind
import com.cozyting.app.compat.OemKeepAliveHelper.OemRomFamily
import com.cozyting.app.compat.OemKeepAliveHelper.OemRomInfo
import com.cozyting.app.ui.AppLanguage
import com.cozyting.app.ui.AppLocaleManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
class OemKeepAliveHelperTest {

    @After
    fun tearDown() {
        OemKeepAliveHelper.clearCacheForTest()
        CastService.running.set(false)
        CastService.clearActiveReceiverIps()
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
        AppLocaleManager.saveSelectedLanguage(RuntimeEnvironment.getApplication(), AppLanguage.SYSTEM)
    }

    @Test
    fun detectRomCoversAllMajorOemFamiliesAndPropertyCombinations() {
        // vivo OriginOS & FuntouchOS & iQOO
        val origin = OemKeepAliveHelper.detectRom(
            manufacturer = "vivo",
            brand = "vivo",
            propReader = props("ro.vivo.os.build.display.id" to "OriginOS 7"),
        )
        assertEquals(OemRomFamily.ORIGIN_OS, origin.family)
        assertEquals("OriginOS", origin.romBrandName)

        val iqoo = OemKeepAliveHelper.detectRom(manufacturer = "vivo", brand = "iQOO")
        assertEquals(OemRomFamily.ORIGIN_OS, iqoo.family)
        assertEquals("OriginOS", iqoo.romBrandName)

        val funtouch = OemKeepAliveHelper.detectRom(
            manufacturer = "vivo",
            brand = "vivo",
            propReader = props("ro.vivo.os.name" to "Funtouch OS 14"),
        )
        assertEquals(OemRomFamily.ORIGIN_OS, funtouch.family)
        assertEquals("FuntouchOS", funtouch.romBrandName)

        // OPPO / OnePlus / realme -> ColorOS / OxygenOS / realme UI
        val colorOnePlus = OemKeepAliveHelper.detectRom(
            manufacturer = "OnePlus",
            brand = "OnePlus",
            propReader = props("ro.build.version.oplusrom" to "V17.0.0"),
        )
        assertEquals(OemRomFamily.COLOR_OS, colorOnePlus.family)
        assertEquals("ColorOS", colorOnePlus.romBrandName)

        val colorRealme = OemKeepAliveHelper.detectRom(
            manufacturer = "realme",
            brand = "realme",
            propReader = props("ro.build.version.realmeui" to "V6.0"),
        )
        assertEquals(OemRomFamily.COLOR_OS, colorRealme.family)
        assertEquals("realme UI", colorRealme.romBrandName)

        val oxygenOnePlus = OemKeepAliveHelper.detectRom(
            manufacturer = "OnePlus",
            brand = "OnePlus",
            propReader = props("ro.oxygen.version" to "15.0"),
        )
        assertEquals(OemRomFamily.COLOR_OS, oxygenOnePlus.family)
        assertEquals("OxygenOS", oxygenOnePlus.romBrandName)

        val oppoFallback = OemKeepAliveHelper.detectRom(manufacturer = "OPPO", brand = "OPPO")
        assertEquals(OemRomFamily.COLOR_OS, oppoFallback.family)
        assertEquals("ColorOS", oppoFallback.romBrandName)

        // Xiaomi / Redmi / POCO -> HyperOS / MIUI
        val hyper = OemKeepAliveHelper.detectRom(
            manufacturer = "Xiaomi",
            brand = "Redmi",
            propReader = props(
                "ro.mi.os.version.name" to "OS2.0",
                "ro.miui.ui.version.name" to "V816",
            ),
        )
        assertEquals(OemRomFamily.HYPER_OS, hyper.family)
        assertEquals("HyperOS", hyper.romBrandName)

        val miui = OemKeepAliveHelper.detectRom(
            manufacturer = "Xiaomi",
            brand = "POCO",
            propReader = props("ro.miui.ui.version.name" to "V14"),
        )
        assertEquals(OemRomFamily.HYPER_OS, miui.family)
        assertEquals("MIUI", miui.romBrandName)

        // HONOR MagicOS (even when compatibility ro.build.version.emui prop is present)
        val magicWithCompatEmui = OemKeepAliveHelper.detectRom(
            manufacturer = "HONOR",
            brand = "HONOR",
            propReader = props(
                "ro.build.version.magic" to "MagicOS 9.0",
                "ro.build.version.emui" to "EmotionUI_13.0",
            ),
        )
        assertEquals(OemRomFamily.MAGIC_OS, magicWithCompatEmui.family)
        assertEquals("MagicOS", magicWithCompatEmui.romBrandName)

        val honorOnly = OemKeepAliveHelper.detectRom(manufacturer = "HONOR", brand = "HONOR")
        assertEquals(OemRomFamily.MAGIC_OS, honorOnly.family)

        // HUAWEI HarmonyOS / EMUI (including pre-split Honor running Huawei EMUI)
        val harmony = OemKeepAliveHelper.detectRom(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            propReader = props(
                "hw_sc.build.platform.version" to "4.2.0",
                "ro.build.version.emui" to "EmotionUI_14.2.0",
            ),
        )
        assertEquals(OemRomFamily.EMUI_HARMONY, harmony.family)
        assertEquals("HarmonyOS", harmony.romBrandName)

        val emui = OemKeepAliveHelper.detectRom(
            manufacturer = "HUAWEI",
            brand = "HONOR",
            propReader = props("ro.build.version.emui" to "EmotionUI_10.1.0"),
        )
        assertEquals(OemRomFamily.EMUI_HARMONY, emui.family)
        assertEquals("EMUI / HarmonyOS", emui.romBrandName)

        // MEIZU Flyme
        val flyme = OemKeepAliveHelper.detectRom(
            manufacturer = "Meizu",
            brand = "meizu",
            display = "Flyme 10.5.0.0A",
            propReader = props("ro.flyme.version.id" to "Flyme 10.5"),
        )
        assertEquals(OemRomFamily.FLYME, flyme.family)
        assertEquals("Flyme", flyme.romBrandName)

        // Generic Android (Pixel / Samsung / unknown)
        val pixel = OemKeepAliveHelper.detectRom(manufacturer = "Google", brand = "google")
        assertEquals(OemRomFamily.GENERIC, pixel.family)
        assertEquals("", pixel.romBrandName)

        val samsung = OemKeepAliveHelper.detectRom(manufacturer = "samsung", brand = "samsung")
        assertEquals(OemRomFamily.GENERIC, samsung.family)

        // Throwing propReader never crashes
        val safe = OemKeepAliveHelper.detectRom(
            manufacturer = "vivo",
            brand = "vivo",
            propReader = { throw SecurityException("denied") },
        )
        assertEquals(OemRomFamily.ORIGIN_OS, safe.family)
    }

    @Test
    fun buildCandidatesIncludesPrioritizedOemIntentsAndSafeFallbacks() {
        for (family in OemRomFamily.entries) {
            val candidates = OemKeepAliveHelper.buildCandidates(
                family = family,
                packageName = "com.cozyting.app",
                appLabel = "CozyTing",
                batteryOptimizationIgnored = false,
                addNewTaskFlag = true,
            )
            assertTrue("Candidates should never be empty for $family", candidates.isNotEmpty())
            if (family == OemRomFamily.GENERIC) {
                assertTrue(candidates.none { it.kind == LaunchTargetKind.OEM_SETTINGS })
            } else {
                assertTrue("Expected OEM targets first for $family", candidates.first().kind == LaunchTargetKind.OEM_SETTINGS)
            }
            assertTrue(
                "Must include battery optimization fallback for $family",
                candidates.any { it.intent.action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS },
            )
            assertTrue(
                "Must include App Details fallback for $family",
                candidates.any { it.intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS },
            )
            assertTrue(
                "All intents should carry FLAG_ACTIVITY_NEW_TASK when requested",
                candidates.all { (it.intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0 },
            )
        }

        // When battery optimization is ALREADY ignored, fallback prefers App Details over no-op request dialog
        val alreadyExemptFallbacks = OemKeepAliveHelper.buildCandidates(
            family = OemRomFamily.GENERIC,
            packageName = "com.cozyting.app",
            batteryOptimizationIgnored = true,
        )
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, alreadyExemptFallbacks.first().intent.action)

        // When NOT yet exempt, fallback prefers standard battery exemption request first
        val notExemptFallbacks = OemKeepAliveHelper.buildCandidates(
            family = OemRomFamily.GENERIC,
            packageName = "com.cozyting.app",
            batteryOptimizationIgnored = false,
        )
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, notExemptFallbacks.first().intent.action)
    }

    @Test
    fun launchFirstAvailableFallsBackGracefullyAcrossUnresolvableAndThrowingIntents() {
        val candidates = OemKeepAliveHelper.buildCandidates(
            family = OemRomFamily.ORIGIN_OS,
            packageName = "com.cozyting.app",
            batteryOptimizationIgnored = false,
        )

        // 1. First OEM candidate throws SecurityException, second throws ActivityNotFoundException, third succeeds
        val attempted = mutableListOf<String>()
        val oemOutcome = OemKeepAliveHelper.launchFirstAvailable(
            candidates = candidates,
            canResolve = { true },
            startIntent = { intent ->
                val cls = intent.component?.className ?: intent.action.orEmpty()
                attempted += cls
                when (attempted.size) {
                    1 -> throw SecurityException("non-exported OEM activity")
                    2 -> throw ActivityNotFoundException("missing activity")
                    else -> Unit
                }
            },
        )
        assertTrue(oemOutcome.launched)
        assertEquals(LaunchTargetKind.OEM_SETTINGS, oemOutcome.targetKind)
        assertEquals(3, attempted.size)

        // 2. All OEM intents unresolvable -> falls back to standard battery optimization
        val batteryOutcome = OemKeepAliveHelper.launchFirstAvailable(
            candidates = candidates,
            canResolve = { intent -> intent.component == null },
            startIntent = { Unit },
        )
        assertTrue(batteryOutcome.launched)
        assertEquals(LaunchTargetKind.BATTERY_OPTIMIZATION, batteryOutcome.targetKind)

        // 3. All OEM + battery intents throw -> falls back cleanly to App Details
        val appDetailsOutcome = OemKeepAliveHelper.launchFirstAvailable(
            candidates = candidates,
            canResolve = { true },
            startIntent = { intent ->
                if (intent.action != Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                    throw SecurityException("blocked")
                }
            },
        )
        assertTrue(appDetailsOutcome.launched)
        assertEquals(LaunchTargetKind.APP_DETAILS, appDetailsOutcome.targetKind)

        // 4. Everything fails / resolver throws -> never crashes, returns launched=false
        val failedOutcome = OemKeepAliveHelper.launchFirstAvailable(
            candidates = candidates,
            canResolve = { throw RuntimeException("pm crash") },
            startIntent = { throw AssertionError("should not be called") },
        )
        assertFalse(failedOutcome.launched)
        assertNull(failedOutcome.targetKind)
        assertNull(failedOutcome.candidateLabel)
    }

    @Test
    fun disconnectErrorAndStatsDetectionTargetBackgroundDropsWithoutFalsePositives() {
        assertTrue(OemKeepAliveHelper.isBackgroundDisconnectError("Software caused connection abort (os error 103)"))
        assertTrue(OemKeepAliveHelper.isBackgroundDisconnectError("write failed: Broken pipe (os error 32)"))
        assertTrue(OemKeepAliveHelper.isBackgroundDisconnectError("Connection reset by peer (os error 104)"))
        assertTrue(OemKeepAliveHelper.isBackgroundDisconnectError("捕获授权已撤销或被系统终止"))
        assertTrue(OemKeepAliveHelper.isBackgroundDisconnectError("Capture permission revoked or terminated by the system"))
        assertTrue(OemKeepAliveHelper.isBackgroundDisconnectError("キャプチャ権限が取り消されたか、システムによって終了されました"))

        assertFalse(OemKeepAliveHelper.isBackgroundDisconnectError(null))
        assertFalse(OemKeepAliveHelper.isBackgroundDisconnectError(""))
        assertFalse(OemKeepAliveHelper.isBackgroundDisconnectError("未发现支持小米妙播的音箱"))
        assertFalse(OemKeepAliveHelper.isBackgroundDisconnectError("未授予 RECORD_AUDIO：无法进行播放捕获"))

        // Streaming healthy stats -> null
        val streamingStats = JSONObject().put(
            "receivers",
            JSONArray().put(
                JSONObject()
                    .put("ip", "192.0.2.10")
                    .put("ui_state", "streaming")
                    .put("reconnects", 0)
                    .put("error", JSONObject.NULL),
            ),
        )
        assertNull(OemKeepAliveHelper.detectBackgroundDisconnectInStats(streamingStats))

        // Reconnecting with os error 103 -> non-circuit-broken disconnect signal
        val reconnectingStats = JSONObject().put(
            "receivers",
            JSONArray().put(
                JSONObject()
                    .put("ip", "192.0.2.10")
                    .put("ui_state", "reconnecting")
                    .put("reconnects", 1)
                    .put("error", "Software caused connection abort (os error 103)"),
            ),
        )
        val reconSignal = OemKeepAliveHelper.detectBackgroundDisconnectInStats(reconnectingStats)
        assertNotNull(reconSignal)
        assertFalse(reconSignal!!.isCircuitBroken)
        assertTrue(reconSignal.detail.contains("103"))

        // Circuit-broken error -> circuit-broken signal
        val errorStats = JSONObject().put(
            "receivers",
            JSONArray().put(
                JSONObject()
                    .put("ip", "192.0.2.10")
                    .put("ui_state", "error")
                    .put("reconnects", 3)
                    .put("error", "Software caused connection abort (os error 103)"),
            ),
        )
        val errSignal = OemKeepAliveHelper.detectBackgroundDisconnectInStats(errorStats)
        assertNotNull(errSignal)
        assertTrue(errSignal!!.isCircuitBroken)
    }

    @Test
    fun allOemKeepAliveStringsAreCompleteAndDistinctAcrossZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val plainKeys = listOf(
            R.string.oem_keepalive_rom_generic,
            R.string.oem_keepalive_settings_title,
            R.string.oem_keepalive_settings_sub,
            R.string.oem_keepalive_open_btn_generic,
            R.string.oem_keepalive_fallback_note,
            R.string.oem_keepalive_toast_fallback_app_details,
            R.string.oem_keepalive_toast_fallback_battery,
            R.string.oem_keepalive_toast_open_failed,
            R.string.oem_keepalive_banner_action,
        ) + OemRomFamily.entries.flatMap { OemKeepAliveHelper.stepStringResources(it) }

        for (key in plainKeys) {
            val localized = langs.map { lang ->
                AppLocaleManager.saveSelectedLanguage(app, lang)
                AppLocaleManager.localizedContext(app).getString(key)
            }
            assertTrue("Expected non-blank strings for key=$key", localized.all { it.isNotBlank() })
            assertEquals("Expected 3 distinct zh/en/ja strings for key=$key", 3, localized.toSet().size)
        }

        val formattedKeys = listOf(
            R.string.oem_keepalive_open_btn,
            R.string.oem_keepalive_disconnect_hint,
            R.string.oem_keepalive_dialog_title,
        )
        for (key in formattedKeys) {
            val localized = langs.map { lang ->
                AppLocaleManager.saveSelectedLanguage(app, lang)
                AppLocaleManager.localizedContext(app).getString(key, "OriginOS")
            }
            assertTrue("Expected formatted ROM label for key=$key", localized.all { it.contains("OriginOS") })
            assertEquals("Expected 3 distinct formatted strings for key=$key", 3, localized.toSet().size)
        }
    }

    @Test
    fun settingsActivityDisplaysDetectedRomKeepAliveGuideAndLaunchesSafely() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        OemKeepAliveHelper.romOverrideForTest = OemRomInfo(OemRomFamily.ORIGIN_OS, "OriginOS")

        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val section = activity.window.decorView.findViewWithTag<View>(SettingsActivity.TAG_OEM_KEEPALIVE_SECTION)
        assertNotNull("SettingsActivity should render OEM Keep-Alive section", section)
        val texts = collectTexts(section!!)
        assertTrue(texts.contains(activity.getString(R.string.oem_keepalive_settings_title)))
        assertTrue(texts.contains("OriginOS"))
        assertTrue(texts.contains(activity.getString(R.string.oem_keepalive_origin_step_1)))
        assertTrue(texts.contains(activity.getString(R.string.oem_keepalive_origin_step_2)))
        assertTrue(texts.contains(activity.getString(R.string.oem_keepalive_origin_step_3)))
        assertTrue(texts.contains(activity.getString(R.string.oem_keepalive_fallback_note)))

        val openBtn = section.findViewWithTag<View>(SettingsActivity.TAG_OEM_KEEPALIVE_OPEN_BTN)
        assertNotNull("Expected one-tap OEM settings button", openBtn)
        // Clicking the button must never crash even in a bare Robolectric environment with no OEM activities
        openBtn!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        controller.pause().stop().destroy()
    }

    @Test
    fun mainActivitySurfacesNonIntrusiveKeepAliveActionOnlyOnBackgroundDisconnects() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        OemKeepAliveHelper.romOverrideForTest = OemRomInfo(OemRomFamily.COLOR_OS, "ColorOS")

        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent().putExtra("ui_preview", true),
        ).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        // 1. Unrelated alert (no speakers found) -> keep-alive link stays hidden
        activity.showDiscoveryEmptyAlertForTest()
        assertFalse(activity.isStatusKeepAliveLinkVisibleForTest())
        assertTrue(activity.isStatusHelpLinkVisibleForTest())

        // 2. Disconnect error alert (os error 103) -> keep-alive link appears
        activity.showDisconnectAlertForTest("Software caused connection abort (os error 103)")
        assertTrue(activity.isStatusKeepAliveLinkVisibleForTest())
        assertTrue(activity.isStatusHelpLinkVisibleForTest())

        // 3. Tapping keep-alive link opens Style B guide dialog with ROM-specific steps
        val linkView = findTextViewByText(
            activity.window.decorView,
            activity.getString(R.string.oem_keepalive_banner_action),
        )
        assertNotNull(linkView)
        linkView!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected OEM Keep-Alive Style B dialog", dialog)
        val dialogTexts = collectTexts(dialog!!.window!!.decorView)
        assertTrue(dialogTexts.contains(activity.getString(R.string.oem_keepalive_dialog_title, "ColorOS")))
        assertTrue(dialogTexts.any { it.contains("允许完全后台行为") })
        assertTrue(dialogTexts.contains(activity.getString(R.string.oem_keepalive_open_btn, "ColorOS")))
        dialog.dismiss()

        // 4. Active casting with reconnecting os error 103 stats -> surfaces KEEPALIVE_HINT, then clears on recovery
        val reconnectingStats = JSONObject().put(
            "receivers",
            JSONArray().put(
                JSONObject()
                    .put("ip", "192.0.2.10")
                    .put("ui_state", "reconnecting")
                    .put("reconnects", 1)
                    .put("error", "Software caused connection abort (os error 103)"),
            ),
        )
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable("idle"),
            previewDevices = listOf(
                CastRouteSelection.Device("this", "本机播放", CastRouteSelection.Kind.THIS_DEVICE, true),
                CastRouteSelection.Device(
                    "192.0.2.10",
                    "小爱音箱-0001",
                    CastRouteSelection.Kind.SPEAKER,
                    true,
                    protocol = CastProtocol.MIPLAY,
                ),
            ),
            previewSelectedSpeakerIds = setOf("192.0.2.10"),
            previewCasting = true,
            previewStats = reconnectingStats,
        )
        val (kindDuringDrop, textDuringDrop) = activity.currentStatusBannerForTest()
        assertEquals("KEEPALIVE_HINT", kindDuringDrop)
        assertTrue(textDuringDrop.contains("ColorOS"))
        assertTrue(activity.isStatusKeepAliveLinkVisibleForTest())

        // Recover to streaming -> hint clears automatically
        val healthyStats = JSONObject().put(
            "receivers",
            JSONArray().put(
                JSONObject()
                    .put("ip", "192.0.2.10")
                    .put("ui_state", "streaming")
                    .put("display_latency_ms", 420)
                    .put("reconnects", 1)
                    .put("error", JSONObject.NULL),
            ),
        )
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable("idle"),
            previewDevices = listOf(
                CastRouteSelection.Device("this", "本机播放", CastRouteSelection.Kind.THIS_DEVICE, true),
                CastRouteSelection.Device(
                    "192.0.2.10",
                    "小爱音箱-0001",
                    CastRouteSelection.Kind.SPEAKER,
                    true,
                    protocol = CastProtocol.MIPLAY,
                ),
            ),
            previewSelectedSpeakerIds = setOf("192.0.2.10"),
            previewCasting = true,
            previewStats = healthyStats,
        )
        val (kindRecovered, _) = activity.currentStatusBannerForTest()
        assertEquals("HIDDEN", kindRecovered)

        controller.pause().stop().destroy()
    }

    private fun props(vararg pairs: Pair<String, String>): (String) -> String {
        val map = pairs.toMap()
        return { key -> map[key].orEmpty() }
    }

    private fun collectTexts(root: View): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v is TextView) {
                val t = v.text?.toString().orEmpty()
                if (t.isNotBlank()) out += t
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    private fun findTextViewByText(root: View, text: String): TextView? {
        if (root is TextView && root.text?.toString() == text) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findTextViewByText(root.getChildAt(i), text)
                if (found != null) return found
            }
        }
        return null
    }
}
