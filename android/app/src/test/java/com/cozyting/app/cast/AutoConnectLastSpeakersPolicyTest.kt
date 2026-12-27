package com.cozyting.app.cast

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.cozyting.app.CastService
import com.cozyting.app.MainActivity
import com.cozyting.app.QuickCastPanelActivity
import com.cozyting.app.R
import com.cozyting.app.SettingsActivity
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.PrefsTargetAppStore
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.capture.TargetAppSelection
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
class AutoConnectLastSpeakersPolicyTest {

    @Before
    fun setUp() {
        CastService.running.set(false)
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
        AutoConnectSessionGuard.resetForTest()
    }

    @After
    fun tearDown() {
        CastService.running.set(false)
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
        AutoConnectSessionGuard.resetForTest()
    }

    @Test
    fun captureReadinessSkipsCompatibleModeAndUnreadyWirelessButAllowsSeamlessReady() {
        // 兼容模式需要系统 MediaProjection 弹窗 -> 必须跳过
        val compat = AutoConnectLastSpeakersPolicy.evaluateCaptureReadiness(
            sdkInt = 34,
            sourceMode = "app",
            captureEngineMode = CaptureEngineMode.STANDARD,
            captureScopeMode = CaptureScopeMode.SINGLE_APP,
            shellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG,
            hasPairedCertificate = true,
            keepLocalOutput = false,
            shizukuBinderReady = false,
            shizukuPermissionGranted = false,
            selectedPackage = "com.example.music",
        )
        assertTrue(compat.requiresSystemPromptOrSetup)

        // 无感模式未配对 -> 需要引导弹窗 -> 必须跳过
        val unpaired = AutoConnectLastSpeakersPolicy.evaluateCaptureReadiness(
            sdkInt = 34,
            sourceMode = "app",
            captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG,
            captureScopeMode = CaptureScopeMode.SINGLE_APP,
            shellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shizukuBinderReady = false,
            shizukuPermissionGranted = false,
            selectedPackage = "com.example.music",
        )
        assertTrue(unpaired.requiresSystemPromptOrSetup)

        // Shizuku 未授权 -> 必须跳过
        val shizukuNoPerm = AutoConnectLastSpeakersPolicy.evaluateCaptureReadiness(
            sdkInt = 34,
            sourceMode = "app",
            captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG,
            captureScopeMode = CaptureScopeMode.SINGLE_APP,
            shellAuthMethod = ShellAuthMethod.SHIZUKU,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shizukuBinderReady = true,
            shizukuPermissionGranted = false,
            selectedPackage = "com.example.music",
        )
        assertTrue(shizukuNoPerm.requiresSystemPromptOrSetup)

        // 无感模式已配对 + 有效音源 -> 放行免弹窗
        val wirelessReady = AutoConnectLastSpeakersPolicy.evaluateCaptureReadiness(
            sdkInt = 34,
            sourceMode = "app",
            captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG,
            captureScopeMode = CaptureScopeMode.SINGLE_APP,
            shellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG,
            hasPairedCertificate = true,
            keepLocalOutput = false,
            shizukuBinderReady = false,
            shizukuPermissionGranted = false,
            selectedPackage = "com.example.music",
        )
        assertFalse(wirelessReady.requiresSystemPromptOrSetup)
        assertTrue(wirelessReady.hasValidAudioSource)

        // 无感模式已配对但未选音源 -> 缺音源
        val missingSource = AutoConnectLastSpeakersPolicy.evaluateCaptureReadiness(
            sdkInt = 34,
            sourceMode = "app",
            captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG,
            captureScopeMode = CaptureScopeMode.SINGLE_APP,
            shellAuthMethod = ShellAuthMethod.WIRELESS_DEBUG,
            hasPairedCertificate = true,
            keepLocalOutput = false,
            shizukuBinderReady = false,
            shizukuPermissionGranted = false,
            selectedPackage = "",
        )
        assertFalse(missingSource.requiresSystemPromptOrSetup)
        assertFalse(missingSource.hasValidAudioSource)

        // 无感全局媒体无需单 App 包名也视为有效音源
        val globalMedia = AutoConnectLastSpeakersPolicy.evaluateCaptureReadiness(
            sdkInt = 34,
            sourceMode = "app",
            captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG,
            captureScopeMode = CaptureScopeMode.GLOBAL_MEDIA,
            shellAuthMethod = ShellAuthMethod.ROOT,
            hasPairedCertificate = false,
            keepLocalOutput = false,
            shizukuBinderReady = false,
            shizukuPermissionGranted = false,
            selectedPackage = "",
        )
        assertFalse(globalMedia.requiresSystemPromptOrSetup)
        assertTrue(globalMedia.hasValidAudioSource)
    }

    @Test
    fun sessionControllerEnforcesAllGuardsAntiMisreconnectAndNoRetryLoop() {
        val controller = AutoConnectLastSpeakersPolicy.SessionController()
        fun readyInput(
            settingEnabled: Boolean = true,
            isCastingOrConnecting: Boolean = false,
            restorable: List<String> = listOf("192.0.2.10", "192.0.2.11"),
            hasCached: Boolean = true,
            hasLast: Boolean = true,
            hasSource: Boolean = true,
            requiresPrompt: Boolean = false,
        ) = AutoConnectLastSpeakersPolicy.EvaluationInput(
            settingEnabled = settingEnabled,
            isCastingOrConnecting = isCastingOrConnecting,
            restorableSpeakerIds = restorable,
            hasAnyCachedCastableDevices = hasCached,
            hasLastSelectedSpeakerIds = hasLast,
            hasValidAudioSource = hasSource,
            requiresSystemPromptOrSetup = requiresPrompt,
        )

        // 1. 默认关闭 -> 跳过
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.Skip(AutoConnectLastSpeakersPolicy.SkipReason.SETTING_DISABLED),
            controller.evaluateOnSessionEntry(readyInput(settingEnabled = false)),
        )

        // 2. 投送中/连接中 -> 跳过
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.Skip(AutoConnectLastSpeakersPolicy.SkipReason.NOT_STANDBY),
            controller.evaluateOnSessionEntry(readyInput(isCastingOrConnecting = true)),
        )

        // 3. 兼容模式需要系统弹窗 -> 跳过
        controller.beginFreshStandbySession()
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.Skip(AutoConnectLastSpeakersPolicy.SkipReason.SYSTEM_PROMPT_REQUIRED),
            controller.evaluateOnSessionEntry(readyInput(requiresPrompt = true)),
        )

        // 4. 缺少音源 -> 跳过
        controller.beginFreshStandbySession()
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.Skip(AutoConnectLastSpeakersPolicy.SkipReason.MISSING_AUDIO_SOURCE),
            controller.evaluateOnSessionEntry(readyInput(hasSource = false)),
        )

        // 5. 内部子页面返回（设置/音源选择/关于等）-> 跳过
        controller.beginFreshStandbySession()
        controller.onInternalSubPageLaunched()
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.Skip(AutoConnectLastSpeakersPolicy.SkipReason.SUPPRESSED_INTERNAL_RETURN),
            controller.evaluateOnSessionEntry(readyInput()),
        )

        // 6. 冷启动缓存为空 -> 延后至首次扫描触发一次，且后续扫描绝不循环重试
        controller.beginFreshStandbySession()
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.DeferUntilFirstDiscovery,
            controller.evaluateOnSessionEntry(readyInput(restorable = emptyList(), hasCached = false, hasLast = true)),
        )
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.AutoConnect(listOf("192.0.2.10", "192.0.2.11")),
            controller.evaluateAfterFirstDiscovery(readyInput()),
        )
        // 同会话再次发现或失败返回待机：绝不重试循环
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.Skip(AutoConnectLastSpeakersPolicy.SkipReason.ALREADY_ATTEMPTED_IN_SESSION),
            controller.evaluateAfterFirstDiscovery(readyInput()),
        )
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.Skip(AutoConnectLastSpeakersPolicy.SkipReason.ALREADY_ATTEMPTED_IN_SESSION),
            controller.evaluateOnSessionEntry(readyInput()),
        )

        // 7. 用户主动点「本机播放」停投后：即使重新进入新待机会话也不得误重连
        controller.onManualLocalPlaybackStop()
        controller.beginFreshStandbySession()
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.Skip(
                AutoConnectLastSpeakersPolicy.SkipReason.SUPPRESSED_AFTER_MANUAL_LOCAL_PLAYBACK,
            ),
            controller.evaluateOnSessionEntry(readyInput()),
        )

        // 8. 用户后续再次手动起投 -> 解除抑制，下一次新待机会话恢复自动连接能力
        controller.onUserStartedCast()
        controller.beginFreshStandbySession()
        assertEquals(
            AutoConnectLastSpeakersPolicy.Decision.AutoConnect(listOf("192.0.2.10", "192.0.2.11")),
            controller.evaluateOnSessionEntry(readyInput()),
        )
    }

    @Test
    fun settingsStoreDefaultsOffAndSettingsActivityTogglesPreference() {
        val ctx = RuntimeEnvironment.getApplication()
        val store = PrefsCastSettingsStore(ctx)
        assertFalse("autoConnectLastSpeakers must default to false", store.autoConnectLastSpeakers)

        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        val titleView = findTextView(
            activity.window.decorView,
            activity.getString(R.string.settings_auto_connect_last_title),
        )
        assertNotNull("SettingsActivity must display auto-connect switch", titleView)

        // 点击整行 switchRow 切换为 true
        var row: View? = titleView
        while (row != null && !row.isClickable) {
            row = row.parent as? View
        }
        assertNotNull(row)
        row!!.performClick()
        assertTrue(store.autoConnectLastSpeakers)

        row.performClick()
        assertFalse(store.autoConnectLastSpeakers)
        controller.pause().stop().destroy()
    }

    @Test
    fun quickPanelAutoConnectRespectsDefaultOffCompatSkipAndManualLocalStop() {
        val ctx = RuntimeEnvironment.getApplication()
        val settings = PrefsCastSettingsStore(ctx)
        val deviceStore = PrefsDiscoveredDeviceStore(ctx)
        val targetStore = PrefsTargetAppStore(ctx)

        deviceStore.saveDevices(
            listOf(
                CastRouteSelection.Device(
                    id = "192.0.2.10",
                    name = "小爱音箱-0001",
                    kind = CastRouteSelection.Kind.SPEAKER,
                    castable = true,
                    protocol = CastProtocol.MIPLAY,
                ),
            ),
        )
        deviceStore.saveLastSelectedSpeakerIds(listOf("192.0.2.10"))
        targetStore.saveSelection(TargetAppSelection("com.example.music", "Music", "cert"))
        settings.sourceMode = "app"
        settings.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settings.captureScopeMode = CaptureScopeMode.SINGLE_APP
        settings.shellAuthMethod = ShellAuthMethod.ROOT

        val shadowApp = shadowOf(ctx)
        shadowApp.clearStartedServices()

        // 1. 默认关闭 -> 打开悬浮卡绝不自动开投
        settings.autoConnectLastSpeakers = false
        val offController = Robolectric.buildActivity(QuickCastPanelActivity::class.java).setup()
        assertTrue("Must not start CastService when switch is OFF", drainStartCastIntents(shadowApp).isEmpty())
        offController.pause().stop().destroy()

        // 2. 开启开关但切到兼容模式 -> 必须跳过，不弹 MediaProjection 也不开投
        AutoConnectSessionGuard.resetForTest()
        settings.autoConnectLastSpeakers = true
        settings.captureEngineMode = CaptureEngineMode.STANDARD
        shadowApp.clearStartedServices()
        val compatController = Robolectric.buildActivity(QuickCastPanelActivity::class.java).setup()
        assertTrue("Must not start CastService in Compatible mode", drainStartCastIntents(shadowApp).isEmpty())
        assertEquals(null, shadowOf(compatController.get()).nextStartedActivity)
        compatController.pause().stop().destroy()

        // 3. 开启开关 + 无感 Root 就绪 + 有效音源 + 缓存含上次音箱 -> 仅自动触发一次 ACTION_START
        AutoConnectSessionGuard.resetForTest()
        settings.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settings.shellAuthMethod = ShellAuthMethod.ROOT
        shadowApp.clearStartedServices()
        val onController = Robolectric.buildActivity(QuickCastPanelActivity::class.java).setup()
        val started = drainStartCastIntents(shadowApp)
        assertEquals(1, started.size)
        assertEquals("192.0.2.10", started.first().getStringExtra(CastService.EXTRA_IPS))
        onController.pause().stop().destroy()

        // 4. 模拟用户点击「本机播放」停投后再次打开悬浮卡 -> 不得自动重连
        AutoConnectSessionGuard.onManualLocalPlaybackStop()
        shadowApp.clearStartedServices()
        val afterManualStopController = Robolectric.buildActivity(QuickCastPanelActivity::class.java).setup()
        assertTrue(
            "Must not auto-reconnect after manual switch to This device",
            drainStartCastIntents(shadowApp).isEmpty(),
        )
        afterManualStopController.pause().stop().destroy()
    }

    @Test
    fun mainActivityInternalReturnDoesNotTriggerAutoConnect() {
        val ctx = RuntimeEnvironment.getApplication()
        val settings = PrefsCastSettingsStore(ctx)
        val deviceStore = PrefsDiscoveredDeviceStore(ctx)
        val targetStore = PrefsTargetAppStore(ctx)

        deviceStore.saveDevices(
            listOf(
                CastRouteSelection.Device(
                    id = "192.0.2.10",
                    name = "小爱音箱-0001",
                    kind = CastRouteSelection.Kind.SPEAKER,
                    castable = true,
                    protocol = CastProtocol.MIPLAY,
                ),
            ),
        )
        deviceStore.saveLastSelectedSpeakerIds(listOf("192.0.2.10"))
        targetStore.saveSelection(TargetAppSelection("com.example.music", "Music", "cert"))
        settings.autoConnectLastSpeakers = true
        settings.sourceMode = "app"
        settings.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settings.captureScopeMode = CaptureScopeMode.SINGLE_APP
        settings.shellAuthMethod = ShellAuthMethod.ROOT

        val shadowApp = shadowOf(ctx)
        shadowApp.clearStartedServices()
        AutoConnectSessionGuard.onInternalSubPageLaunched()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertTrue(
            "Returning from internal sub-page must not trigger auto-connect",
            drainStartCastIntents(shadowApp).isEmpty(),
        )
        controller.pause().stop().destroy()
    }

    private fun drainStartCastIntents(shadowApp: org.robolectric.shadows.ShadowApplication): List<Intent> {
        val out = mutableListOf<Intent>()
        while (true) {
            val next = shadowApp.nextStartedService ?: break
            if (next.action == CastService.ACTION_START) out += next
        }
        return out
    }

    private fun findTextView(root: View, exactText: String): TextView? {
        if (root is TextView && root.text?.toString() == exactText) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findTextView(root.getChildAt(i), exactText)
                if (found != null) return found
            }
        }
        return null
    }
}
