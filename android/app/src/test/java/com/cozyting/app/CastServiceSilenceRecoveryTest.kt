package com.cozyting.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.cozyting.app.capture.AudioCaptureBackend
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.MediaProjectionBackend
import com.cozyting.app.capture.SilenceRecoveryAction
import com.cozyting.app.capture.SilenceRecoveryPolicy
import com.cozyting.app.capture.SilenceRecoverySnapshot
import com.cozyting.app.capture.TargetAppSelection
import com.cozyting.app.capture.PrefsTargetAppStore
import com.cozyting.app.cast.CastRouteSelection
import com.cozyting.app.cast.NowPlayingInfo
import com.cozyting.app.ui.AppLanguage
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.PrefsCastSettingsStore
import com.cozyting.app.ui.SilenceRecoveryBannerController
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
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CastServiceSilenceRecoveryTest {

    private class FakeCaptureBackend(
        private val onRebuild: (uid: Int, keepLocal: Boolean) -> AudioCaptureBackend.StartResult = { uid, keepLocal ->
            AudioCaptureBackend.StartResult.Started(
                muteHandling = if (keepLocal) {
                    AudioCaptureBackend.LocalMuteHandling.KEEP_LOCAL_OUTPUT
                } else {
                    AudioCaptureBackend.LocalMuteHandling.MANAGED_BY_GLOBAL_STREAM_MUTE
                },
                statusLine = "rebuilt(uid=$uid,keepLocal=$keepLocal)",
            )
        },
    ) : AudioCaptureBackend {
        val rebuildCalls = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        val stopCount = AtomicInteger(0)

        override fun start(
            request: AudioCaptureBackend.CaptureRequest,
            onPcmFrame: (pcm: ByteArray, length: Int) -> Unit,
            onFatalError: (reasonZh: String) -> Unit,
        ): AudioCaptureBackend.StartResult = AudioCaptureBackend.StartResult.Started(
            AudioCaptureBackend.LocalMuteHandling.MANAGED_BY_GLOBAL_STREAM_MUTE,
            "started",
        )

        override fun hotSwitchUid(newUid: Int, keepLocalOutput: Boolean): AudioCaptureBackend.StartResult =
            AudioCaptureBackend.StartResult.Failed("unused")

        override fun rebuildCapture(uid: Int, keepLocalOutput: Boolean): AudioCaptureBackend.StartResult {
            rebuildCalls += uid to keepLocalOutput
            return onRebuild(uid, keepLocalOutput)
        }

        override fun stop() {
            stopCount.incrementAndGet()
        }
    }

    @Before
    fun setUp() {
        resetStatics()
    }

    @After
    fun tearDown() {
        resetStatics()
        AppLocaleManager.saveSelectedLanguage(RuntimeEnvironment.getApplication(), AppLanguage.SYSTEM)
    }

    private fun resetStatics() {
        CastService.running.set(false)
        CastService.handle = 0L
        CastService.paused = false
        CastService.source = "silent"
        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = ""
        CastService.targetLabel = ""
        CastService.lastStats = ""
        CastService.lastEvent = "空闲"
        CastService.lastFailMessage = ""
        CastService.silenceHintMessage = ""
        CastService.silenceRecoveryState = SilenceRecoverySnapshot()
        CastService.targetChangeListener = null
        CastService.clearActiveReceiverIps()
        CastService.clearRecentEventsForTest()
    }

    @Test
    fun compatibilityMode_autoRebuildPreservesRtspHandle_logsOutcome_andClearsOnAudibleResume() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val fakeBackend = FakeCaptureBackend()
        var nowMs = 60_000L

        CastService.running.set(true)
        CastService.handle = 12345L
        CastService.source = "app"
        CastService.paused = false
        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.targetPackage = "com.example.kuwo"
        service.resetSessionCounters()
        service.clockMsProvider = { nowMs }
        service.autoRebuildExecutorForTest = { it.run() }
        service.setCaptureBackendForTest(fakeBackend, uid = 10292, keepLocalOutput = false)

        // Establish audible baseline
        service.recordCapturedPcmPeak(32768)
        service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)

        // 10 consecutive silent ticks while player is still playing -> triggers auto-rebuild 1/2
        for (tick in 1..CastService.SILENCE_THRESHOLD_TICKS) {
            nowMs += 1_000L
            service.recordCapturedPcmPeak(0)
            service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, fakeBackend.rebuildCalls.size)
        assertEquals(10292 to false, fakeBackend.rebuildCalls[0])
        assertEquals("Active RTSP session handle must remain intact", 12345L, CastService.handle)
        assertTrue(CastService.running.get())
        assertEquals(1, service.silenceRecoveryPolicy.attemptsUsed())

        val eventsAfterRebuild = CastService.recentEventsSnapshot()
        assertTrue(
            "Expected auto_rebuild_start log, got $eventsAfterRebuild",
            eventsAfterRebuild.any { it.contains("SILENCE_RECOVERY action=auto_rebuild_start attempt=1/2") && it.contains("keepLocal=false") },
        )
        assertTrue(
            "Expected auto_rebuild_result ok=true log, got $eventsAfterRebuild",
            eventsAfterRebuild.any { it.contains("SILENCE_RECOVERY action=auto_rebuild_result attempt=1/2 ok=true") },
        )

        // Non-zero PCM resumes 800ms after rebuild -> clears banner & records audible_resumed
        nowMs += 800L
        service.recordCapturedPcmPeak(16384)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(CastService.silenceRecoveryState.active)
        assertEquals(SilenceRecoveryAction.NONE, CastService.silenceRecoveryState.action)
        assertEquals("", CastService.silenceHintMessage)
        assertTrue(
            "Expected audible_resumed log, got ${CastService.recentEventsSnapshot()}",
            CastService.recentEventsSnapshot().any {
                it.contains("SILENCE_RECOVERY action=audible_resumed attempt=1/2 peak=16384") && it.contains("keepLocal=false")
            },
        )

        CastService.handle = 0L
        controller.destroy()
    }

    @Test
    fun compatibilityMode_continuousSilence120s_capsAtTwoRebuildsWithCooldown_andOffersDisableLocalMute() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val rebuildTimestamps = mutableListOf<Long>()
        var nowMs = 10_000L
        val fakeBackend = FakeCaptureBackend(
            onRebuild = { uid, keepLocal ->
                rebuildTimestamps += nowMs
                AudioCaptureBackend.StartResult.Started(
                    AudioCaptureBackend.LocalMuteHandling.MANAGED_BY_GLOBAL_STREAM_MUTE,
                    "rebuilt($uid,$keepLocal)",
                )
            },
        )

        CastService.running.set(true)
        CastService.handle = 98765L
        CastService.source = "app"
        CastService.paused = false
        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.targetPackage = "com.example.kuwo"
        service.resetSessionCounters()
        service.clockMsProvider = { nowMs }
        service.autoRebuildExecutorForTest = { it.run() }
        service.setCaptureBackendForTest(fakeBackend, uid = 10292, keepLocalOutput = false)

        // Audible baseline
        service.recordCapturedPcmPeak(20000)
        service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)

        // 120 seconds of continuous peak=0 with positive playback evidence
        for (sec in 1..120) {
            nowMs += 1_000L
            service.recordCapturedPcmPeak(0)
            service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Must cap auto-rebuilds at 2 per session", 2, fakeBackend.rebuildCalls.size)
        assertEquals(2, rebuildTimestamps.size)
        assertTrue(
            "Cooldown between rebuild 1 and 2 must be >= 15s, actual=${rebuildTimestamps[1] - rebuildTimestamps[0]}ms",
            (rebuildTimestamps[1] - rebuildTimestamps[0]) >= SilenceRecoveryPolicy.DEFAULT_COOLDOWN_MS,
        )
        assertTrue(CastService.silenceRecoveryState.active)
        assertEquals(SilenceRecoveryAction.DISABLE_LOCAL_MUTE, CastService.silenceRecoveryState.action)
        assertTrue(CastService.silenceRecoveryState.localMuteEnabled)
        assertEquals("RTSP handle must remain intact", 98765L, CastService.handle)

        // One-tap ACTION_DISABLE_LOCAL_MUTE persists keepLocalOutput=true, resets state, and rebuilds with keepLocal=true
        val disableIntent = Intent(service, CastService::class.java).setAction(CastService.ACTION_DISABLE_LOCAL_MUTE)
        service.onStartCommand(disableIntent, 0, 2)
        shadowOf(Looper.getMainLooper()).idle()

        val settingsStore = PrefsCastSettingsStore(service)
        assertTrue("keepLocalOutput preference must be saved as true", settingsStore.keepLocalOutput)
        assertEquals(3, fakeBackend.rebuildCalls.size)
        assertEquals(10292 to true, fakeBackend.rebuildCalls[2])
        assertFalse(CastService.silenceRecoveryState.active)
        assertEquals(0, service.silenceRecoveryPolicy.attemptsUsed())
        assertEquals("", CastService.silenceHintMessage)
        assertTrue(
            CastService.recentEventsSnapshot().any { it.contains("SILENCE_RECOVERY action=disable_local_mute_result ok=true") },
        )

        CastService.handle = 0L
        controller.destroy()
    }

    @Test
    fun mediaProjectionBackend_rebuildCapture_replacesAudioRecordWithoutFiringFatalError() {
        val projection = ReflectionHelpers.callConstructor(MediaProjection::class.java)
        val running = AtomicBoolean(true)
        val fatalCount = AtomicInteger(0)
        val openedCount = AtomicInteger(0)
        val nonZeroFrames = CountDownLatch(1)
        val firstReadEntered = CountDownLatch(1)
        val unblockFirstRead = CountDownLatch(1)

        val backend = MediaProjectionBackend(
            projection = projection,
            isSessionRunning = { running.get() },
            onEvent = {},
            recordOpener = { _, _, _, _ ->
                val idx = openedCount.incrementAndGet()
                val session = object : MediaProjectionBackend.RecordSession {
                    override val state: Int = AudioRecord.STATE_INITIALIZED
                    override var recordingState: Int = AudioRecord.RECORDSTATE_STOPPED
                        private set
                    override val bufferSizeInFrames: Int = 4096
                    override val sampleRate: Int = AudioCaptureBackend.SAMPLE_RATE_HZ
                    override val routedDeviceType: Int = 2
                    override val audioSessionId: Int = 100 + idx

                    override fun startRecording() {
                        recordingState = AudioRecord.RECORDSTATE_RECORDING
                    }

                    override fun read(buf: ByteArray, offset: Int, length: Int): Int {
                        return if (idx == 1) {
                            firstReadEntered.countDown()
                            runCatching { unblockFirstRead.await(2, TimeUnit.SECONDS) }
                            AudioRecord.ERROR_INVALID_OPERATION
                        } else {
                            // Non-zero PCM from rebuilt AudioRecord
                            buf.fill(0x20, offset, offset + length)
                            length
                        }
                    }

                    override fun stop() {
                        recordingState = AudioRecord.RECORDSTATE_STOPPED
                        if (idx == 1) unblockFirstRead.countDown()
                    }

                    override fun release() {
                        recordingState = AudioRecord.RECORDSTATE_STOPPED
                    }
                }
                MediaProjectionBackend.OpenRecordResult.Ready(session)
            },
        )

        val startRes = backend.start(
            request = AudioCaptureBackend.CaptureRequest(
                scopeMode = CaptureScopeMode.SINGLE_APP,
                targetUid = 10300,
                keepLocalOutput = false,
            ),
            onPcmFrame = { buf, len ->
                if (len > 0 && buf[0] != 0.toByte()) {
                    nonZeroFrames.countDown()
                }
            },
            onFatalError = { fatalCount.incrementAndGet() },
        )
        assertTrue(startRes is AudioCaptureBackend.StartResult.Started)
        assertTrue(firstReadEntered.await(2, TimeUnit.SECONDS))

        val rebuildRes = backend.rebuildCapture(uid = 10300, keepLocalOutput = false)
        assertTrue("Expected Started on rebuildCapture, got $rebuildRes", rebuildRes is AudioCaptureBackend.StartResult.Started)
        assertTrue("Expected rebuilt AudioRecord to deliver non-zero PCM", nonZeroFrames.await(2, TimeUnit.SECONDS))
        assertEquals(2, openedCount.get())
        assertEquals("Rebuild must not fire fatalCallback for replaced record", 0, fatalCount.get())

        running.set(false)
        backend.stop()
    }

    @Test
    fun seamlessMode_oneTapFallbackSavesCompatibilityModeAndRestartsCastCleanly() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        val settingsStore = PrefsCastSettingsStore(app)
        settingsStore.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settingsStore.captureScopeMode = CaptureScopeMode.SINGLE_APP
        settingsStore.sourceMode = "app"
        PrefsTargetAppStore(app).saveSelection(
            TargetAppSelection(
                packageName = "com.example.music",
                label = "示例音乐",
                signingCertSha256 = "cert-abc",
            ),
        )
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

        val svcController = Robolectric.buildService(CastService::class.java).create()
        val service = svcController.get()
        CastService.running.set(true)
        CastService.source = "app"
        CastService.activeEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        CastService.activeScopeMode = CaptureScopeMode.SINGLE_APP
        CastService.targetPackage = "com.example.music"
        CastService.targetLabel = "示例音乐"
        CastService.setActiveReceiverIps(listOf("192.0.2.10"))
        service.resetSessionCounters()

        // 10 ticks of startup peak=0 in Seamless mode -> surfaces SWITCH_TO_COMPATIBILITY_MODE
        for (tick in 1..CastService.SILENCE_THRESHOLD_TICKS) {
            service.recordCapturedPcmPeak(0)
            service.evaluateSilenceTick(targetSessionPlaying = false, isMusicActiveOverride = false)
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(CastService.silenceRecoveryState.active)
        assertEquals(
            SilenceRecoveryAction.SWITCH_TO_COMPATIBILITY_MODE,
            CastService.silenceRecoveryState.action,
        )

        val actController = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent().putExtra("ui_preview", true),
        ).setup()
        val activity = actController.get()
        val recoveryState = CastService.silenceRecoveryState
        activity.applyUiPreviewStateForTest(
            isDark = true,
            previewNowPlaying = NowPlayingInfo.unavailable(""),
            previewDevices = listOf(
                CastRouteSelection.Device("this", "本机", CastRouteSelection.Kind.THIS_DEVICE, true),
                CastRouteSelection.Device("192.0.2.10", "小爱音箱-0001", CastRouteSelection.Kind.SPEAKER, true),
            ),
            previewSelectedSpeakerIds = setOf("192.0.2.10"),
            previewSelectedPackage = "com.example.music",
            previewSelectedLabel = "示例音乐",
            previewCasting = true,
        )
        // Restore Seamless silence recovery state and sync UI
        CastService.silenceRecoveryState = recoveryState
        CastService.targetChangeListener?.invoke()
        shadowOf(Looper.getMainLooper()).idle()

        val root = activity.window.decorView
        val banner = root.findViewWithTag<View>(SilenceRecoveryBannerController.TAG_BANNER)
        assertNotNull("Expected silence recovery banner in MainActivity", banner)
        assertEquals(View.VISIBLE, banner!!.visibility)

        val actionBtn = root.findViewWithTag<TextView>(SilenceRecoveryBannerController.TAG_ACTION_BUTTON)
        assertNotNull("Expected one-tap action button on silence banner", actionBtn)
        assertEquals(
            activity.getString(R.string.silence_recovery_action_switch_compat),
            actionBtn!!.text.toString(),
        )

        // Tap "一键切换兼容模式"
        actionBtn.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            "Engine preference must be saved as Compatibility mode (STANDARD)",
            CaptureEngineMode.STANDARD,
            settingsStore.captureEngineMode,
        )
        assertEquals(View.GONE, banner.visibility)

        // Verify ACTION_STOP was sent to CastService and MediaProjection intent flow was initiated
        val nextSvc = shadowOf(activity).nextStartedService
        assertNotNull("Expected ACTION_STOP service intent", nextSvc)
        assertEquals(CastService.ACTION_STOP, nextSvc!!.action)

        val nextActivity = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("Expected MediaProjection consent activity to be started cleanly", nextActivity)

        actController.pause().stop().destroy()
        svcController.destroy()
    }

    @Test
    fun quickCastPanel_seamlessFallbackWithoutRecordAudio_resumesAfterGrantAndClearsOnDenial() {
        val app = RuntimeEnvironment.getApplication()
        AppLocaleManager.saveSelectedLanguage(app, AppLanguage.ZH_CN)
        val settingsStore = PrefsCastSettingsStore(app)
        settingsStore.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
        settingsStore.captureScopeMode = CaptureScopeMode.SINGLE_APP
        settingsStore.sourceMode = "app"
        PrefsTargetAppStore(app).saveSelection(
            TargetAppSelection(
                packageName = "com.example.music",
                label = "示例音乐",
                signingCertSha256 = "cert-abc",
            ),
        )
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)

        val fallbackSnapshot = SilenceRecoverySnapshot(
            active = true,
            phase = SilenceRecoveryPolicy.PHASE_STARTUP_SILENT,
            engineMode = CaptureEngineMode.WIRELESS_DEBUG,
            action = SilenceRecoveryAction.SWITCH_TO_COMPATIBILITY_MODE,
            episodeNonce = 7L,
        )

        fun buildQuickPanelCasting(): Pair<org.robolectric.android.controller.ActivityController<QuickCastPanelActivity>, QuickCastPanelActivity> {
            settingsStore.captureEngineMode = CaptureEngineMode.WIRELESS_DEBUG
            CastService.setActiveReceiverIps(listOf("192.0.2.10"))
            val ctrl = Robolectric.buildActivity(
                QuickCastPanelActivity::class.java,
                Intent().putExtra("ui_preview", true),
            ).setup()
            val act = ctrl.get()
            act.applyUiPreviewStateForTest(
                isDark = true,
                previewNowPlaying = NowPlayingInfo.unavailable(""),
                previewDevices = listOf(
                    CastRouteSelection.Device("this", "本机", CastRouteSelection.Kind.THIS_DEVICE, true),
                    CastRouteSelection.Device("192.0.2.10", "小爱音箱-0001", CastRouteSelection.Kind.SPEAKER, true),
                ),
                previewSelectedSpeakerIds = setOf("192.0.2.10"),
                previewSelectedPackage = "com.example.music",
                previewSelectedLabel = "示例音乐",
                previewMasterVolume = 35,
                previewSpeakerVolumes = mapOf("192.0.2.10" to 35),
                previewCasting = true,
                previewStats = null,
            )
            CastService.silenceRecoveryState = fallbackSnapshot
            act.refreshSilenceRecoveryBannerUi()
            shadowOf(Looper.getMainLooper()).idle()
            return ctrl to act
        }

        // 1) Permission granted -> cleanly resumes MediaProjection cast switch
        val (grantCtrl, grantAct) = buildQuickPanelCasting()
        val grantActionBtn = grantAct.window.decorView.findViewWithTag<TextView>(SilenceRecoveryBannerController.TAG_ACTION_BUTTON)
        assertNotNull("Expected switch-to-compat button in QuickCastPanelActivity", grantActionBtn)
        grantActionBtn!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(CaptureEngineMode.STANDARD, settingsStore.captureEngineMode)
        val stopSvc = shadowOf(grantAct).nextStartedService
        assertNotNull("Expected ACTION_STOP service intent", stopSvc)
        assertEquals(CastService.ACTION_STOP, stopSvc!!.action)
        val permReq = shadowOf(grantAct).lastRequestedPermission
        assertNotNull("Expected RECORD_AUDIO permission request", permReq)
        assertEquals(QuickCastPanelActivity.REQ_PERMS, permReq.requestCode)
        assertTrue(permReq.requestedPermissions.contains(Manifest.permission.RECORD_AUDIO))
        val permActivityReq = shadowOf(grantAct).nextStartedActivityForResult
        assertNotNull("Expected Android permission prompt activity", permActivityReq)
        assertEquals(QuickCastPanelActivity.REQ_PERMS, permActivityReq!!.requestCode)
        assertNull("MediaProjection must not launch before RECORD_AUDIO is granted", shadowOf(grantAct).nextStartedActivityForResult)

        // Also confirm alert banner wasn't overwritten by premature "switched" toast
        val grantAlertText = ReflectionHelpers.getField<TextView>(grantAct, "alertText")
        assertEquals(grantAct.getString(R.string.main_err_record_audio_needed), grantAlertText.text.toString())

        // Simulate CastService stopped & user granting RECORD_AUDIO
        CastService.running.set(false)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        grantAct.onRequestPermissionsResult(
            QuickCastPanelActivity.REQ_PERMS,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )
        shadowOf(Looper.getMainLooper()).idle()

        val projectionReq = shadowOf(grantAct).nextStartedActivityForResult
        assertNotNull("Expected MediaProjection consent activity after RECORD_AUDIO grant", projectionReq)
        assertEquals(QuickCastPanelActivity.REQ_PROJECTION, projectionReq!!.requestCode)
        grantCtrl.pause().stop().destroy()

        // 2) Permission denied -> clears pending state with feedback and does NOT start cast
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val (denyCtrl, denyAct) = buildQuickPanelCasting()
        val denyActionBtn = denyAct.window.decorView.findViewWithTag<TextView>(SilenceRecoveryBannerController.TAG_ACTION_BUTTON)
        assertNotNull(denyActionBtn)
        denyActionBtn!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val denyPermActivityReq = shadowOf(denyAct).nextStartedActivityForResult
        assertNotNull(denyPermActivityReq)
        assertEquals(QuickCastPanelActivity.REQ_PERMS, denyPermActivityReq!!.requestCode)

        CastService.running.set(false)
        denyAct.onRequestPermissionsResult(
            QuickCastPanelActivity.REQ_PERMS,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertNull("MediaProjection must not launch when RECORD_AUDIO is denied", shadowOf(denyAct).nextStartedActivityForResult)
        val alertTextView = ReflectionHelpers.getField<TextView>(denyAct, "alertText")
        assertEquals(denyAct.getString(R.string.main_err_record_audio_denied), alertTextView.text.toString())

        // Later unrelated grant must not replay stale speakers because pending state was cleared
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        denyAct.onRequestPermissionsResult(
            QuickCastPanelActivity.REQ_PERMS,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("Pending fallback speakers must stay cleared after denial", shadowOf(denyAct).nextStartedActivityForResult)

        denyCtrl.pause().stop().destroy()
    }

    @Test
    fun disableLocalMuteAndRebuildCapture_whenRebuildFails_surfacesReconnectCastAndNotifiesUi() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        var nowMs = 30_000L
        val listenerInvocations = AtomicInteger(0)
        val failingBackend = FakeCaptureBackend(
            onRebuild = { _, _ -> AudioCaptureBackend.StartResult.Failed("MediaProjection expired") },
        )

        CastService.running.set(true)
        CastService.handle = 55555L
        CastService.source = "app"
        CastService.paused = false
        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.targetPackage = "com.example.kuwo"
        CastService.targetChangeListener = { listenerInvocations.incrementAndGet() }
        service.resetSessionCounters()
        service.clockMsProvider = { nowMs }
        service.autoRebuildExecutorForTest = { it.run() }
        service.setCaptureBackendForTest(failingBackend, uid = 10292, keepLocalOutput = false)

        val disableIntent = Intent(service, CastService::class.java).setAction(CastService.ACTION_DISABLE_LOCAL_MUTE)
        service.onStartCommand(disableIntent, 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, failingBackend.rebuildCalls.size)
        assertEquals(10292 to true, failingBackend.rebuildCalls[0])
        assertTrue(PrefsCastSettingsStore(service).keepLocalOutput)
        assertTrue("Failed manual rebuild must keep banner active", CastService.silenceRecoveryState.active)
        assertEquals(
            "Failed manual rebuild must direct user to RECONNECT_CAST instead of silent dead capture",
            SilenceRecoveryAction.RECONNECT_CAST,
            CastService.silenceRecoveryState.action,
        )
        assertFalse(CastService.silenceRecoveryState.rebuildInProgress)
        assertFalse(CastService.silenceRecoveryState.localMuteEnabled)
        assertTrue("Notification/UI hint should be populated on rebuild failure", CastService.silenceHintMessage.isNotBlank())
        assertTrue("UI targetChangeListener must be notified on failure", listenerInvocations.get() > 0)
        assertTrue(
            CastService.recentEventsSnapshot().any {
                it.contains("SILENCE_RECOVERY action=disable_local_mute_result ok=false")
            },
        )

        // Subsequent silent ticks must not trigger endless rebuilds on the failed backend
        for (sec in 1..20) {
            nowMs += 1_000L
            service.recordCapturedPcmPeak(0)
            service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Must not trigger additional rebuilds after manual rebuild failure", 1, failingBackend.rebuildCalls.size)
        assertEquals(SilenceRecoveryAction.RECONNECT_CAST, CastService.silenceRecoveryState.action)

        CastService.handle = 0L
        controller.destroy()
    }

    @Test
    fun compatibilityMode_autoRebuildingClearsWhenAbortedWhilePausedOrMusicPausesAfterRebuild() {
        val controller = Robolectric.buildService(CastService::class.java).create()
        val service = controller.get()
        val fakeBackend = FakeCaptureBackend()
        val listenerInvocations = AtomicInteger(0)
        val deferredTasks = mutableListOf<Runnable>()
        var nowMs = 40_000L

        CastService.running.set(true)
        CastService.handle = 77777L
        CastService.source = "app"
        CastService.paused = false
        CastService.activeEngineMode = CaptureEngineMode.STANDARD
        CastService.targetPackage = "com.example.kuwo"
        CastService.targetChangeListener = { listenerInvocations.incrementAndGet() }
        service.resetSessionCounters()
        service.clockMsProvider = { nowMs }
        service.autoRebuildExecutorForTest = { deferredTasks += it }
        service.setCaptureBackendForTest(fakeBackend, uid = 10292, keepLocalOutput = false)

        // Part A: Scheduled rebuild aborts early when paused before captureLock executes
        service.recordCapturedPcmPeak(24000)
        service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)
        for (tick in 1..CastService.SILENCE_THRESHOLD_TICKS) {
            nowMs += 1_000L
            service.recordCapturedPcmPeak(0)
            service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, deferredTasks.size)
        assertTrue(CastService.silenceRecoveryState.active)
        assertEquals(SilenceRecoveryAction.AUTO_REBUILDING, CastService.silenceRecoveryState.action)

        val notificationsBeforeAbort = listenerInvocations.get()
        CastService.paused = true
        deferredTasks.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Aborted rebuild must not touch backend", fakeBackend.rebuildCalls.isEmpty())
        assertFalse("Aborted rebuild must clear AUTO_REBUILDING banner", CastService.silenceRecoveryState.active)
        assertEquals(SilenceRecoveryAction.NONE, CastService.silenceRecoveryState.action)
        assertEquals("Aborted rebuild must refund attempt quota", 0, service.silenceRecoveryPolicy.attemptsUsed())
        assertTrue("UI listener must be notified on early abort", listenerInvocations.get() > notificationsBeforeAbort)

        // Part B: Rebuild 1 finishes, then user pauses music -> AUTO_REBUILDING clears on next tick
        CastService.paused = false
        service.autoRebuildExecutorForTest = { it.run() }
        for (tick in 1..CastService.SILENCE_THRESHOLD_TICKS) {
            nowMs += 1_000L
            service.recordCapturedPcmPeak(0)
            service.evaluateSilenceTick(targetSessionPlaying = true, isMusicActiveOverride = true)
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, fakeBackend.rebuildCalls.size)
        assertTrue(CastService.silenceRecoveryState.active)
        assertEquals(SilenceRecoveryAction.AUTO_REBUILDING, CastService.silenceRecoveryState.action)
        assertFalse(CastService.silenceRecoveryState.rebuildInProgress)

        val notificationsBeforePause = listenerInvocations.get()
        nowMs += 1_000L
        service.recordCapturedPcmPeak(0)
        service.evaluateSilenceTick(targetSessionPlaying = false, isMusicActiveOverride = false)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Pausing music after rebuild must clear AUTO_REBUILDING spinner", CastService.silenceRecoveryState.active)
        assertEquals(SilenceRecoveryAction.NONE, CastService.silenceRecoveryState.action)
        assertEquals("Used attempt quota must remain recorded", 1, service.silenceRecoveryPolicy.attemptsUsed())
        assertTrue("UI listener must be notified when spinner clears on pause", listenerInvocations.get() > notificationsBeforePause)

        CastService.handle = 0L
        controller.destroy()
    }

    @Test
    fun silenceRecoveryStrings_areCompleteAndDistinctAcrossZhEnJa() {
        val app = RuntimeEnvironment.getApplication()
        val langs = listOf(AppLanguage.ZH_CN, AppLanguage.EN, AppLanguage.JA)
        val states = listOf(
            SilenceRecoverySnapshot(
                active = true,
                engineMode = CaptureEngineMode.WIRELESS_DEBUG,
                action = SilenceRecoveryAction.SWITCH_TO_COMPATIBILITY_MODE,
                episodeNonce = 1L,
            ),
            SilenceRecoverySnapshot(
                active = true,
                engineMode = CaptureEngineMode.STANDARD,
                action = SilenceRecoveryAction.AUTO_REBUILDING,
                autoRebuildAttempts = 1,
                maxAutoRebuildAttempts = 2,
                rebuildInProgress = true,
                episodeNonce = 2L,
            ),
            SilenceRecoverySnapshot(
                active = true,
                engineMode = CaptureEngineMode.STANDARD,
                action = SilenceRecoveryAction.DISABLE_LOCAL_MUTE,
                autoRebuildAttempts = 2,
                maxAutoRebuildAttempts = 2,
                localMuteEnabled = true,
                episodeNonce = 3L,
            ),
            SilenceRecoverySnapshot(
                active = true,
                engineMode = CaptureEngineMode.STANDARD,
                action = SilenceRecoveryAction.RECONNECT_CAST,
                autoRebuildAttempts = 2,
                maxAutoRebuildAttempts = 2,
                localMuteEnabled = false,
                episodeNonce = 4L,
            ),
        )

        for (state in states) {
            val titles = mutableSetOf<String>()
            val bodies = mutableSetOf<String>()
            val actions = mutableSetOf<String>()
            for (lang in langs) {
                AppLocaleManager.saveSelectedLanguage(app, lang)
                val ctx = AppLocaleManager.localizedContext(app)
                val copy = SilenceRecoveryBannerController.resolveCopy(ctx, state)
                assertNotNull("Expected non-null copy for ${state.action} in $lang", copy)
                assertTrue(copy!!.title.isNotBlank())
                assertTrue(copy.body.isNotBlank())
                titles += copy.title
                bodies += copy.body
                copy.actionLabel?.let { actions += it }
            }
            assertEquals("Expected distinct titles for ${state.action} across zh/en/ja", 3, titles.size)
            assertEquals("Expected distinct bodies for ${state.action} across zh/en/ja", 3, bodies.size)
            if (state.action != SilenceRecoveryAction.AUTO_REBUILDING) {
                assertEquals("Expected distinct action labels for ${state.action} across zh/en/ja", 3, actions.size)
            }
        }
    }
}
