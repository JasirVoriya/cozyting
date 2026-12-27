package com.cozyting.app.ui

import android.content.Intent
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.cozyting.app.CastService
import com.cozyting.app.MainActivity
import com.cozyting.app.QuickCastPanelActivity
import com.cozyting.app.R
import com.cozyting.app.cast.CastProtocol
import com.cozyting.app.cast.CastRouteSelection
import com.cozyting.app.cast.CastRouteSelection.Kind
import com.cozyting.app.cast.NowPlayingInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class MasterVolumeMuteControllerTest {

    @Before
    fun setUp() {
        CastService.running.set(false)
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
        SharedMasterVolumeMuteState.resetForTest()
    }

    @After
    fun tearDown() {
        CastService.running.set(false)
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
        SharedMasterVolumeMuteState.resetForTest()
    }

    @Test
    fun pureStateMachineCapturesMultiSpeakerSnapshotAndRestoresIndependently() {
        val controller = MasterVolumeMuteController()
        val policy = VolumeSafetyGuard.Policy(enabled = true, safeLimit = 60)
        val speakers = setOf("192.0.2.10", "192.0.2.11")
        val initialSpeakers = mapOf("192.0.2.10" to 42, "192.0.2.11" to 55)

        val muteAction = controller.toggle(
            currentMasterVolume = 48,
            selectedSpeakerIds = speakers,
            currentSpeakerVolumes = initialSpeakers,
            policy = policy,
        )
        assertTrue(muteAction is MasterVolumeMuteController.ToggleAction.ApplyMute)
        val applyMute = muteAction as MasterVolumeMuteController.ToggleAction.ApplyMute
        assertEquals(0, applyMute.targetMasterVolume)
        assertEquals(mapOf("192.0.2.10" to 0, "192.0.2.11" to 0), applyMute.targetSpeakerVolumes)
        assertEquals(48, applyMute.snapshot.masterVolume)
        assertEquals(initialSpeakers, applyMute.snapshot.speakerVolumes)
        assertTrue(controller.state.muted)

        // 取消静音时精准恢复两台音箱的各自独立音量
        val unmuteAction = controller.toggle(
            currentMasterVolume = 0,
            selectedSpeakerIds = speakers,
            currentSpeakerVolumes = mapOf("192.0.2.10" to 0, "192.0.2.11" to 0),
            policy = policy,
        )
        assertTrue(unmuteAction is MasterVolumeMuteController.ToggleAction.ApplyUnmute)
        val applyUnmute = unmuteAction as MasterVolumeMuteController.ToggleAction.ApplyUnmute
        assertEquals(48, applyUnmute.targetMasterVolume)
        assertEquals(initialSpeakers, applyUnmute.targetSpeakerVolumes)
        assertFalse(applyUnmute.confirmedHighVolume)
        assertFalse(controller.state.muted)
        assertNull(controller.state.snapshot)
    }

    @Test
    fun pureStateMachineZeroVolumeEdgeCaseRestoresSafeDefault20Percent() {
        val controller = MasterVolumeMuteController()
        val policy = VolumeSafetyGuard.Policy(enabled = true, safeLimit = 60)
        val speakers = setOf("192.0.2.10")

        assertTrue(
            controller.isEffectivelyMuted(
                currentMasterVolume = 0,
                selectedSpeakerIds = speakers,
                currentSpeakerVolumes = mapOf("192.0.2.10" to 0),
            ),
        )

        val action = controller.toggle(
            currentMasterVolume = 0,
            selectedSpeakerIds = speakers,
            currentSpeakerVolumes = mapOf("192.0.2.10" to 0),
            policy = policy,
        )
        assertTrue(action is MasterVolumeMuteController.ToggleAction.ApplyUnmute)
        val unmute = action as MasterVolumeMuteController.ToggleAction.ApplyUnmute
        assertEquals(MasterVolumeMuteController.DEFAULT_SAFE_UNMUTE_VOLUME, unmute.targetMasterVolume)
        assertEquals(mapOf("192.0.2.10" to 20), unmute.targetSpeakerVolumes)
    }

    @Test
    fun pureStateMachineSliderOrKeyAboveZeroExitsMutedState() {
        val controller = MasterVolumeMuteController()
        val policy = VolumeSafetyGuard.Policy(enabled = true, safeLimit = 60)
        controller.toggle(
            currentMasterVolume = 45,
            selectedSpeakerIds = setOf("192.0.2.10"),
            currentSpeakerVolumes = mapOf("192.0.2.10" to 45),
            policy = policy,
        )
        assertTrue(controller.state.muted)

        controller.onVolumeAdjusted(15)
        assertFalse(controller.state.muted)
        assertNull(controller.state.snapshot)
    }

    @Test
    fun standbyMuteClearsWhenStartingCastToAudibleSpeakerAndPreservesZeroSpeakerMute() {
        val controller = MasterVolumeMuteController()
        val policy = VolumeSafetyGuard.Policy(enabled = true, safeLimit = 60)

        // Mute in standby (no speakers selected) -> master becomes 0, snapshot holds 45
        controller.toggle(
            currentMasterVolume = 45,
            selectedSpeakerIds = emptySet(),
            currentSpeakerVolumes = mapOf("192.0.2.10" to 52, "192.0.2.11" to 0),
            policy = policy,
        )
        assertTrue(controller.state.muted)

        // Activating a speaker whose saved volume is 0 keeps muted state intact
        assertFalse(
            controller.onCastSpeakersActivated(
                speakerIds = setOf("192.0.2.11"),
                currentMasterVolume = 0,
                currentSpeakerVolumes = mapOf("192.0.2.11" to 0),
            ),
        )
        assertTrue(controller.state.muted)

        // Activating a speaker whose saved volume is > 0 clears stale standby mute & snapshot
        assertTrue(
            controller.onCastSpeakersActivated(
                speakerIds = setOf("192.0.2.10"),
                currentMasterVolume = 0,
                currentSpeakerVolumes = mapOf("192.0.2.10" to 52),
            ),
        )
        assertFalse(controller.state.muted)
        assertNull(controller.state.snapshot)

        // Next tap must mute the audible speaker to 0% instead of restoring the old standby snapshot
        val nextAction = controller.toggle(
            currentMasterVolume = 0,
            selectedSpeakerIds = setOf("192.0.2.10"),
            currentSpeakerVolumes = mapOf("192.0.2.10" to 52),
            policy = policy,
        )
        assertTrue(nextAction is MasterVolumeMuteController.ToggleAction.ApplyMute)
        val applyMute = nextAction as MasterVolumeMuteController.ToggleAction.ApplyMute
        assertEquals(mapOf("192.0.2.10" to 0), applyMute.targetSpeakerVolumes)
        assertEquals(52, applyMute.snapshot.masterVolume)
    }

    @Test
    fun pureStateMachineUnmuteCrossingSafeLimitRequiresConfirmation() {
        val controller = MasterVolumeMuteController()
        val policy = VolumeSafetyGuard.Policy(enabled = true, safeLimit = 60)
        val speakers = setOf("192.0.2.10", "192.0.2.11")
        // 总音量 50（安全区内），但音箱 A 独立音量为 78（> 60）
        val preMute = mapOf("192.0.2.10" to 78, "192.0.2.11" to 35)

        controller.toggle(
            currentMasterVolume = 50,
            selectedSpeakerIds = speakers,
            currentSpeakerVolumes = preMute,
            policy = policy,
        )
        assertTrue(controller.state.muted)

        val unmuteAttempt = controller.toggle(
            currentMasterVolume = 0,
            selectedSpeakerIds = speakers,
            currentSpeakerVolumes = mapOf("192.0.2.10" to 0, "192.0.2.11" to 0),
            policy = policy,
        )
        assertTrue(unmuteAttempt is MasterVolumeMuteController.ToggleAction.RequireConfirmUnmute)
        val req = unmuteAttempt as MasterVolumeMuteController.ToggleAction.RequireConfirmUnmute
        assertEquals(0, req.currentMasterVolume)
        assertEquals(78, req.confirmDisplayTargetVolume)
        assertEquals(50, req.targetMasterVolume)
        assertEquals(preMute, req.targetSpeakerVolumes)
        assertEquals(60, req.safeLimit)
        // 未确认前保持静音态且快照不丢失
        assertTrue(controller.state.muted)

        val confirmed = controller.confirmUnmute(req)
        assertFalse(controller.state.muted)
        assertTrue(confirmed.confirmedHighVolume)
        assertEquals(50, confirmed.targetMasterVolume)
        assertEquals(preMute, confirmed.targetSpeakerVolumes)
    }

    @Test
    fun mainAndQuickPanelShareMuteStateTouchTargetsAndHighVolumeGuard() {
        val ctx = RuntimeEnvironment.getApplication()
        val settings = PrefsCastSettingsStore(ctx)
        settings.volumeGuardEnabled = true
        settings.volumeGuardSafeLimit = 60

        val mainController = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(ctx, MainActivity::class.java).putExtra("ui_preview", true),
        ).setup()
        val mainAct = mainController.get()
        val devices = listOf(
            CastRouteSelection.Device("this", "本机播放", Kind.THIS_DEVICE, true),
            CastRouteSelection.Device("192.0.2.10", "客厅音箱", Kind.SPEAKER, true, protocol = CastProtocol.MIPLAY),
            CastRouteSelection.Device("192.0.2.11", "卧室音箱", Kind.SPEAKER, true, protocol = CastProtocol.MIPLAY),
        )
        mainAct.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable("preview"),
            previewDevices = devices,
            previewSelectedSpeakerIds = setOf("192.0.2.10", "192.0.2.11"),
            previewMasterVolume = 48,
            previewSpeakerVolumes = mapOf("192.0.2.10" to 40, "192.0.2.11" to 55),
            previewCasting = true,
        )

        val mainMuteBtn = mainAct.window.decorView.findViewWithTag<View>(MainActivity.TAG_MASTER_MUTE_BTN)
        assertNotNull("MainActivity must render clickable mute button", mainMuteBtn)
        val density = mainAct.resources.displayMetrics.density
        assertTrue(
            "MainActivity mute button touch target must be >= 32dp",
            mainMuteBtn.layoutParams.width >= (32 * density).toInt() &&
                mainMuteBtn.layoutParams.height >= (32 * density).toInt(),
        )
        assertEquals(mainAct.getString(R.string.volume_mute_cd), mainMuteBtn.contentDescription)

        val shadowApp = shadowOf(ctx)
        shadowApp.clearStartedServices()

        // 1. 在 MainActivity 点击一键静音
        mainMuteBtn.performClick()
        assertEquals(0, mainAct.currentMasterVolumeForTest())
        assertEquals(0, mainAct.currentSpeakerVolumeForTest("192.0.2.10"))
        assertEquals(0, mainAct.currentSpeakerVolumeForTest("192.0.2.11"))
        assertTrue(mainAct.isMasterMutedVisualForTest())
        assertEquals(mainAct.getString(R.string.volume_unmute_cd), mainMuteBtn.contentDescription)
        val muteIntents = drainVolumeIntents(shadowApp)
        assertTrue(muteIntents.any { it.getIntExtra(CastService.EXTRA_VOLUME, -1) == 0 })

        // 2. 打开 QuickCastPanelActivity：必须共享静音态（0% + 取消静音描述）并具备 >= 32dp 热区
        val quickController = Robolectric.buildActivity(
            QuickCastPanelActivity::class.java,
            Intent(ctx, QuickCastPanelActivity::class.java).putExtra("ui_preview", true),
        ).setup()
        val quickAct = quickController.get()
        quickAct.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable("preview"),
            previewDevices = devices,
            previewSelectedSpeakerIds = setOf("192.0.2.10", "192.0.2.11"),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Music",
            previewMasterVolume = 0,
            previewSpeakerVolumes = mapOf("192.0.2.10" to 0, "192.0.2.11" to 0),
            previewCasting = true,
            previewStats = null,
        )
        val quickMuteBtn = quickAct.window.decorView.findViewWithTag<View>(QuickCastPanelActivity.TAG_MASTER_MUTE_BTN)
        assertNotNull("QuickCastPanelActivity must render clickable mute button", quickMuteBtn)
        assertTrue(
            "QuickCastPanelActivity mute button touch target must be >= 32dp",
            quickMuteBtn.layoutParams.width >= (32 * density).toInt() &&
                quickMuteBtn.layoutParams.height >= (32 * density).toInt(),
        )
        assertTrue(quickAct.isMasterMutedVisualForTest())
        assertEquals(quickAct.getString(R.string.volume_unmute_cd), quickMuteBtn.contentDescription)

        // 3. 在 QuickCastPanelActivity 点击取消静音：精准恢复各自独立音量 (40 / 55) 并下发分箱音量
        shadowApp.clearStartedServices()
        quickMuteBtn.performClick()
        assertEquals(48, quickAct.currentMasterVolumeForTest())
        assertEquals(40, quickAct.currentSpeakerVolumeForTest("192.0.2.10"))
        assertEquals(55, quickAct.currentSpeakerVolumeForTest("192.0.2.11"))
        assertFalse(quickAct.isMasterMutedVisualForTest())
        assertEquals(quickAct.getString(R.string.volume_mute_cd), quickMuteBtn.contentDescription)

        val restoreIntents = drainVolumeIntents(shadowApp)
        val restoredMap = restoreIntents.associate {
            it.getStringExtra(CastService.EXTRA_IP).orEmpty() to it.getIntExtra(CastService.EXTRA_VOLUME, -1)
        }
        assertEquals(40, restoredMap["192.0.2.10"])
        assertEquals(55, restoredMap["192.0.2.11"])

        // 4. 切回 MainActivity（onResume）：自动同步恢复后的总音量与各音箱音量
        mainController.pause().resume()
        assertEquals(48, mainAct.currentMasterVolumeForTest())
        assertEquals(40, mainAct.currentSpeakerVolumeForTest("192.0.2.10"))
        assertEquals(55, mainAct.currentSpeakerVolumeForTest("192.0.2.11"))
        assertFalse(mainAct.isMasterMutedVisualForTest())

        // 5. 高音量场景静音后再取消静音：触发 VolumeSafetyGuard 二次确认框，取消保持 0%，确认后带 confirmed=true 恢复
        mainAct.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable("preview"),
            previewDevices = devices,
            previewSelectedSpeakerIds = setOf("192.0.2.10"),
            previewMasterVolume = 78,
            previewSpeakerVolumes = mapOf("192.0.2.10" to 78),
            previewCasting = true,
        )
        SharedMasterVolumeMuteState.resetForTest()
        assertNull(mainAct.triggerMasterMuteToggleForTest())
        assertEquals(0, mainAct.currentMasterVolumeForTest())
        assertTrue(mainAct.isMasterMutedVisualForTest())

        shadowApp.clearStartedServices()
        val confirmDialog = mainAct.triggerMasterMuteToggleForTest()
        assertNotNull("Unmuting back to 78% (> 60% safe limit) must show confirm dialog", confirmDialog)
        assertEquals(0, mainAct.currentMasterVolumeForTest())
        assertTrue(drainVolumeIntents(shadowApp).isEmpty())

        findTextView(confirmDialog!!.window!!.decorView, mainAct.getString(R.string.volume_guard_confirm, 78))!!
            .performClick()
        assertEquals(78, mainAct.currentMasterVolumeForTest())
        assertEquals(78, mainAct.currentSpeakerVolumeForTest("192.0.2.10"))
        assertFalse(mainAct.isMasterMutedVisualForTest())
        val confirmedIntents = drainVolumeIntents(shadowApp)
        assertEquals(1, confirmedIntents.size)
        assertEquals(78, confirmedIntents.first().getIntExtra(CastService.EXTRA_VOLUME, -1))
        assertTrue(confirmedIntents.first().getBooleanExtra(CastService.EXTRA_VOLUME_CONFIRMED, false))

        // 6. 静音后按物理音量加键调至 > 0%，自动退出静音态
        assertNull(mainAct.triggerMasterMuteToggleForTest())
        assertTrue(mainAct.isMasterMutedVisualForTest())
        assertTrue(mainAct.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)))
        assertTrue(mainAct.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP)))
        assertEquals(5, mainAct.currentMasterVolumeForTest())
        assertFalse(mainAct.isMasterMutedVisualForTest())

        quickController.pause().stop().destroy()
        mainController.pause().stop().destroy()
    }

    private fun drainVolumeIntents(shadowApp: org.robolectric.shadows.ShadowApplication): List<Intent> {
        val out = mutableListOf<Intent>()
        while (true) {
            val next = shadowApp.nextStartedService ?: break
            if (next.action == CastService.ACTION_VOLUME) out += next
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
