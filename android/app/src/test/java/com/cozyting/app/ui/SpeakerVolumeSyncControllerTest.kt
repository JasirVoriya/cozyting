package com.cozyting.app.ui

import android.content.Intent
import com.cozyting.app.CastService
import com.cozyting.app.MainActivity
import com.cozyting.app.QuickCastPanelActivity
import com.cozyting.app.cast.CastProtocol
import com.cozyting.app.cast.CastRouteSelection
import com.cozyting.app.cast.CastRouteSelection.Kind
import com.cozyting.app.cast.NowPlayingInfo
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class SpeakerVolumeSyncControllerTest {

    @Before
    fun setUp() {
        CastService.running.set(false)
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
        SharedMasterVolumeMuteState.resetForTest()
        SharedSpeakerVolumeSyncState.resetForTest()
    }

    @After
    fun tearDown() {
        CastService.running.set(false)
        CastService.lastFailMessage = ""
        CastService.lastStats = ""
        SharedMasterVolumeMuteState.resetForTest()
        SharedSpeakerVolumeSyncState.resetForTest()
    }

    @Test
    fun pureStateMachineSyncsSingleAndMultiSpeakerExternalVolumeAndRecalculatesGroupAverage() {
        val controller = SpeakerVolumeSyncController(graceWindowMs = 2_500L)
        val speakers = listOf("192.0.2.10", "192.0.2.11")

        // 音箱 A 通过语音调至 54%，音箱 B 保持 30% -> 组平均 (54 + 30) / 2 = 42%
        val res = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = speakers,
            samples = listOf(
                SpeakerVolumeSyncController.ReceiverVolumeSample("192.0.2.10", "streaming", 54),
                SpeakerVolumeSyncController.ReceiverVolumeSample("192.0.2.11", "streaming", 30),
            ),
            currentMasterVolume = 30,
            currentSpeakerVolumes = mapOf("192.0.2.10" to 30, "192.0.2.11" to 30),
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = 10_000L,
        )
        assertTrue(res.hasChanges)
        assertEquals(mapOf("192.0.2.10" to 54), res.updatedSpeakerVolumes)
        assertEquals(42, res.newMasterVolume)

        // 相同数值再次上报 -> 幂等无变更
        val noop = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = speakers,
            samples = listOf(
                SpeakerVolumeSyncController.ReceiverVolumeSample("192.0.2.10", "streaming", 54),
                SpeakerVolumeSyncController.ReceiverVolumeSample("192.0.2.11", "streaming", 30),
            ),
            currentMasterVolume = 42,
            currentSpeakerVolumes = mapOf("192.0.2.10" to 54, "192.0.2.11" to 30),
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = 11_000L,
        )
        assertFalse(noop.hasChanges)
    }

    @Test
    fun pureStateMachineSuppressesSyncDuringActiveDragAndConfirmDialog() {
        val controller = SpeakerVolumeSyncController()
        val speakers = listOf("192.0.2.10", "192.0.2.11")
        val samples = listOf(
            SpeakerVolumeSyncController.ReceiverVolumeSample("192.0.2.10", "streaming", 62),
            SpeakerVolumeSyncController.ReceiverVolumeSample("192.0.2.11", "streaming", 48),
        )

        // 拖动总音量条期间 -> 整组跳过
        val duringMasterDrag = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = speakers,
            samples = samples,
            currentMasterVolume = 30,
            currentSpeakerVolumes = mapOf("192.0.2.10" to 30, "192.0.2.11" to 30),
            isDraggingMaster = true,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = 10_000L,
        )
        assertFalse(duringMasterDrag.hasChanges)

        // 高音量确认框展示期间 -> 整组跳过
        val duringConfirm = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = speakers,
            samples = samples,
            currentMasterVolume = 30,
            currentSpeakerVolumes = mapOf("192.0.2.10" to 30, "192.0.2.11" to 30),
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = true,
            nowMs = 10_000L,
        )
        assertFalse(duringConfirm.hasChanges)

        // 仅拖动音箱 A 时 -> 跳过音箱 A、仍同步音箱 B，且暂不重算总音量以免干扰拖动
        val duringSpeakerDrag = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = speakers,
            samples = samples,
            currentMasterVolume = 30,
            currentSpeakerVolumes = mapOf("192.0.2.10" to 30, "192.0.2.11" to 30),
            isDraggingMaster = false,
            draggingSpeakerIds = setOf("192.0.2.10"),
            isVolumeConfirmPending = false,
            nowMs = 10_000L,
        )
        assertEquals(mapOf("192.0.2.11" to 48), duringSpeakerDrag.updatedSpeakerVolumes)
        assertNull(duringSpeakerDrag.newMasterVolume)
    }

    @Test
    fun pureStateMachinePreventsSnapBackInGraceWindowAndReleasesOnTargetEcho() {
        val controller = SpeakerVolumeSyncController(graceWindowMs = 2_500L)
        val ip = "192.0.2.10"

        // 用户在 t=10000ms 将音箱音量从 30 调到 50
        controller.recordLocalCommand(ip, 50, nowMs = 10_000L)

        // t=11000ms 收到在途旧 stats (volume_now=30) -> 保护窗口内忽略，防止滑块回弹
        val stale = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = listOf(ip),
            samples = listOf(SpeakerVolumeSyncController.ReceiverVolumeSample(ip, "streaming", 30)),
            currentMasterVolume = 50,
            currentSpeakerVolumes = mapOf(ip to 50),
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = 11_000L,
        )
        assertFalse(stale.hasChanges)

        // t=11500ms 音箱回显目标值 50 -> 立即解除保护窗口
        val echo = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = listOf(ip),
            samples = listOf(SpeakerVolumeSyncController.ReceiverVolumeSample(ip, "streaming", 50)),
            currentMasterVolume = 50,
            currentSpeakerVolumes = mapOf(ip to 50),
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = 11_500L,
        )
        assertFalse(echo.hasChanges)

        // t=11800ms（仍在 2.5s 内但回声已解除保护）小爱语音调到 66 -> 立刻同步
        val externalAfterEcho = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = listOf(ip),
            samples = listOf(SpeakerVolumeSyncController.ReceiverVolumeSample(ip, "streaming", 66)),
            currentMasterVolume = 50,
            currentSpeakerVolumes = mapOf(ip to 50),
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = 11_800L,
        )
        assertEquals(mapOf(ip to 66), externalAfterEcho.updatedSpeakerVolumes)
        assertEquals(66, externalAfterEcho.newMasterVolume)

        // 若音箱因量化未精确回显目标值（如发 52 音箱报 50），超过 2.5s 保护窗口后最终收敛到真实值 50
        controller.recordLocalCommand(ip, 52, nowMs = 20_000L)
        val stillGuarded = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = listOf(ip),
            samples = listOf(SpeakerVolumeSyncController.ReceiverVolumeSample(ip, "streaming", 50)),
            currentMasterVolume = 52,
            currentSpeakerVolumes = mapOf(ip to 52),
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = 22_000L,
        )
        assertFalse(stillGuarded.hasChanges)

        val afterGrace = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = listOf(ip),
            samples = listOf(SpeakerVolumeSyncController.ReceiverVolumeSample(ip, "streaming", 50)),
            currentMasterVolume = 52,
            currentSpeakerVolumes = mapOf(ip to 52),
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = 22_600L,
        )
        assertEquals(mapOf(ip to 50), afterGrace.updatedSpeakerVolumes)
        assertEquals(50, afterGrace.newMasterVolume)
    }

    @Test
    fun pureStateMachineIgnoresConnectingReconnectingAndExternalTakeoverReceivers() {
        val controller = SpeakerVolumeSyncController()
        val samples = listOf(
            SpeakerVolumeSyncController.ReceiverVolumeSample("192.0.2.10", "connecting", 90),
            SpeakerVolumeSyncController.ReceiverVolumeSample("192.0.2.11", "reconnecting", 85),
            SpeakerVolumeSyncController.ReceiverVolumeSample("192.0.2.12", "streaming", 75, externalTakeover = true),
        )
        val res = controller.reconcile(
            isCasting = true,
            selectedSpeakerIds = listOf("192.0.2.10", "192.0.2.11", "192.0.2.12"),
            samples = samples,
            currentMasterVolume = 30,
            currentSpeakerVolumes = mapOf("192.0.2.10" to 30, "192.0.2.11" to 30, "192.0.2.12" to 30),
            isDraggingMaster = false,
            draggingSpeakerIds = emptySet(),
            isVolumeConfirmPending = false,
            nowMs = 10_000L,
        )
        assertFalse(res.hasChanges)
    }

    @Test
    fun parseReceiverSamplesHandlesNullOutOfRangeAndTakeover() {
        val json = JSONObject(
            """
            {
              "receivers": [
                {"ip": "192.0.2.10", "ui_state": "streaming", "volume_now": 45, "external_takeover": false},
                {"ip": "192.0.2.11", "ui_state": "streaming", "volume_now": null},
                {"ip": "192.0.2.12", "ui_state": "streaming", "volume_now": 180},
                {"ip": "192.0.2.13", "ui_state": "error", "phase": "taken_over", "volume_now": 25}
              ]
            }
            """.trimIndent(),
        )
        val parsed = SpeakerVolumeSyncController.parseReceiverSamples(json)
        assertEquals(4, parsed.size)
        assertEquals(45, parsed[0].volumeNow)
        assertFalse(parsed[0].externalTakeover)
        assertNull(parsed[1].volumeNow)
        assertNull(parsed[2].volumeNow)
        assertTrue(parsed[3].externalTakeover)
    }

    @Test
    fun mainAndQuickPanelReverseSyncRespectsDragGuardHighVolumeSafetyAndSharedState() {
        val ctx = RuntimeEnvironment.getApplication()
        val settings = PrefsCastSettingsStore(ctx)
        settings.volumeGuardEnabled = true
        settings.volumeGuardSafeLimit = 60
        var clockMs = 10_000L
        SharedSpeakerVolumeSyncState.setClockForTest { clockMs }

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
            previewMasterVolume = 30,
            previewSpeakerVolumes = mapOf("192.0.2.10" to 30, "192.0.2.11" to 30),
            previewCasting = true,
        )
        CastService.running.set(true)
        val shadowApp = shadowOf(ctx)
        shadowApp.clearStartedServices()

        // 1. 外部语音将客厅音箱调到 74%（超过 60% 高音量上限）：
        //    必须如实同步滑块且不弹出确认框、不反向发送 ACTION_VOLUME 覆盖音箱
        val statsHigh = """
            {"receivers":[
              {"ip":"192.0.2.10","ui_state":"streaming","volume_now":74,"external_takeover":false},
              {"ip":"192.0.2.11","ui_state":"streaming","volume_now":30,"external_takeover":false}
            ]}
        """.trimIndent()
        assertTrue(mainAct.syncExternalSpeakerVolumesForTest(statsHigh, nowMs = clockMs))
        assertEquals(74, mainAct.currentSpeakerVolumeForTest("192.0.2.10"))
        assertEquals(30, mainAct.currentSpeakerVolumeForTest("192.0.2.11"))
        assertEquals(52, mainAct.currentMasterVolumeForTest())
        assertTrue("Reverse sync must not send ACTION_VOLUME back to speaker", drainVolumeIntents(shadowApp).isEmpty())

        // 2. 外部语音已把客厅音箱调到 74%（高音量区），用户在高音量区内微调到 78% 遵守 L1 策略直接放行，
        //    但卧室音箱在 30%，若把总音量拉到 68% 仍因卧室音箱跨过 60% 上限触发高音量二次确认
        assertNull(mainAct.triggerSpeakerVolumeChangeForTest("192.0.2.10", "客厅音箱", 78))
        assertEquals(78, mainAct.currentSpeakerVolumeForTest("192.0.2.10"))
        shadowApp.clearStartedServices()

        // 3. 刚下发 78% 后的保护窗口内，旧 stats 报 74% 不应弹回滑块
        clockMs += 500L
        assertFalse(mainAct.syncExternalSpeakerVolumesForTest(statsHigh, nowMs = clockMs))
        assertEquals(78, mainAct.currentSpeakerVolumeForTest("192.0.2.10"))

        // 4. 拖动总音量条期间忽略外部音量更新
        clockMs += 3_000L
        mainAct.setVolumeDraggingForTest(master = true)
        val statsVoiceDown = """
            {"receivers":[
              {"ip":"192.0.2.10","ui_state":"streaming","volume_now":26,"external_takeover":false},
              {"ip":"192.0.2.11","ui_state":"streaming","volume_now":26,"external_takeover":false}
            ]}
        """.trimIndent()
        assertFalse(mainAct.syncExternalSpeakerVolumesForTest(statsVoiceDown, nowMs = clockMs))
        assertEquals(78, mainAct.currentSpeakerVolumeForTest("192.0.2.10"))

        // 松手后立即同步到 26%
        mainAct.setVolumeDraggingForTest(master = false)
        assertTrue(mainAct.syncExternalSpeakerVolumesForTest(statsVoiceDown, nowMs = clockMs))
        assertEquals(26, mainAct.currentSpeakerVolumeForTest("192.0.2.10"))
        assertEquals(26, mainAct.currentSpeakerVolumeForTest("192.0.2.11"))
        assertEquals(26, mainAct.currentMasterVolumeForTest())

        // 5. 静音态下外部语音调高音量至 40% -> QuickCastPanelActivity 同样自动同步并退出静音态
        val quickController = Robolectric.buildActivity(
            QuickCastPanelActivity::class.java,
            Intent(ctx, QuickCastPanelActivity::class.java).putExtra("ui_preview", true),
        ).setup()
        val quickAct = quickController.get()
        quickAct.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable("preview"),
            previewDevices = devices,
            previewSelectedSpeakerIds = setOf("192.0.2.10"),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "Music",
            previewMasterVolume = 0,
            previewSpeakerVolumes = mapOf("192.0.2.10" to 0),
            previewCasting = true,
            previewStats = null,
        )
        SharedMasterVolumeMuteState.resetForTest()
        SharedMasterVolumeMuteState.toggle(
            currentMasterVolume = 30,
            selectedSpeakerIds = setOf("192.0.2.10"),
            currentSpeakerVolumes = mapOf("192.0.2.10" to 30),
            policy = VolumeSafetyGuard.Policy(enabled = true, safeLimit = 60),
        )
        assertTrue(quickAct.isMasterMutedVisualForTest())

        clockMs += 3_000L
        val statsVoiceUnmute = """
            {"receivers":[
              {"ip":"192.0.2.10","ui_state":"streaming","volume_now":40,"external_takeover":false}
            ]}
        """.trimIndent()
        assertTrue(quickAct.syncExternalSpeakerVolumesForTest(statsVoiceUnmute, nowMs = clockMs))
        assertEquals(40, quickAct.currentSpeakerVolumeForTest("192.0.2.10"))
        assertEquals(40, quickAct.currentMasterVolumeForTest())
        assertFalse(quickAct.isMasterMutedVisualForTest())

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
}
