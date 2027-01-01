package com.cozyting.app

import android.Manifest
import android.animation.ObjectAnimator
import android.app.Activity
import android.app.Dialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.cozyting.app.capture.AndroidLaunchableApps
import com.cozyting.app.capture.AndroidPackageIdentityLookup
import com.cozyting.app.capture.CaptureEngineCapabilities
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureFailReason
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.CaptureTargetResolver
import com.cozyting.app.capture.CaptureTargetResult
import com.cozyting.app.capture.FavoriteAudioSource
import com.cozyting.app.capture.LaunchableApp
import com.cozyting.app.capture.LaunchableAppCatalog
import com.cozyting.app.capture.ManualSourceSwitchPolicy
import com.cozyting.app.capture.PackageIdentityLookup
import com.cozyting.app.capture.PrefsTargetAppStore
import com.cozyting.app.capture.ShellAuthMethod
import com.cozyting.app.capture.SilenceRecoverySnapshot
import com.cozyting.app.capture.TargetAppSelection
import com.cozyting.app.capture.shell.PairingNotificationGuide
import com.cozyting.app.capture.shell.ShizukuAuthClient
import com.cozyting.app.capture.shell.WirelessDebugGuideActivity
import com.cozyting.app.cast.AutoConnectLastSpeakersPolicy
import com.cozyting.app.cast.AutoConnectSessionGuard
import com.cozyting.app.cast.CastRouteSelection
import com.cozyting.app.cast.CastRouteSelection.Effect
import com.cozyting.app.cast.CastRouteSelection.Kind
import com.cozyting.app.cast.LocalLanIpResolver
import com.cozyting.app.cast.NowPlayingInfo
import com.cozyting.app.cast.NowPlayingTracker
import com.cozyting.app.cast.PrefsDiscoveredDeviceStore
import com.cozyting.app.cast.ProtocolBadge
import com.cozyting.app.compat.AcceptanceAudioDefaults
import com.cozyting.app.compat.QuickSettingsTileCompat
import com.cozyting.app.compat.WindowInsetsApplyCompat
import com.cozyting.app.diag.AppLog
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.HardwareVolumeKeyController
import com.cozyting.app.ui.MasterVolumeMuteController
import com.cozyting.app.ui.NowPlayingCardController
import com.cozyting.app.ui.PrefsCastSettingsStore
import com.cozyting.app.ui.SharedMasterVolumeMuteState
import com.cozyting.app.ui.SharedSpeakerVolumeSyncState
import com.cozyting.app.ui.SharedUidConsentDialog
import com.cozyting.app.ui.SilenceRecoveryBannerController
import com.cozyting.app.ui.UiComponents
import com.cozyting.app.ui.UiIconCache
import com.cozyting.app.ui.UiPalette
import com.cozyting.app.ui.VolumeSafetyGuard
import org.json.JSONObject
import java.util.UUID

/**
 * 快捷悬浮控制卡（由控制中心磁贴 [CastTileService] 或投送通知栏直达）：
 * - 独立透明任务栈（`taskAffinity=""` + `excludeFromRecents="true"`），点空白处或返回键即关闭，不打断原 App；
 * - 与 [MainActivity] 1:1 共享 [NowPlayingCardController]、总音量行、紧凑常用音源快捷切换、输出设备样式 B 列表与 [CastService] 状态。
 */
class QuickCastPanelActivity : Activity() {
    companion object {
        internal const val REQ_PERMS = 51
        internal const val REQ_PROJECTION = 52
        private const val REQ_APP_PICKER = 53
        private const val ALERT_DURATION_MS = 5_000L
        private const val PANEL_VERTICAL_MARGIN_DP = 12
        private const val WHOLE_CARD_SCROLL_THRESHOLD_DP = 500
        internal const val TAG_SOURCE_CHIP_PREFIX = "quick_source_chip:"
        internal const val TAG_PANEL_CARD = "quick_panel_card"
        internal const val TAG_CARD_SCROLL = "quick_panel_card_scroll"
        internal const val TAG_DEVICE_LIST_SCROLL = "quick_panel_device_list_scroll"
        internal const val TAG_DEVICE_LIST = "quick_panel_device_list"
        internal const val TAG_DEVICE_ROW_PREFIX = "quick_device_row:"
        internal const val TAG_MASTER_MUTE_BTN = "quick_master_mute_btn"

        internal data class PanelViewportBudget(
            val cardWidthPx: Int,
            val verticalMarginPx: Int,
            val maxCardHeightPx: Int,
            val preferredDeviceListMaxHeightPx: Int,
            val useWholeCardScroll: Boolean,
        )

        internal fun computeViewportBudget(
            availableWidthPx: Int,
            availableHeightPx: Int,
            density: Float,
        ): PanelViewportBudget {
            fun dpPx(v: Int): Int = (v * density).toInt()
            val safeW = availableWidthPx.coerceAtLeast(0)
            val safeH = availableHeightPx.coerceAtLeast(0)
            val minCardW = minOf(dpPx(280), (safeW - dpPx(16)).coerceAtLeast(0))
            val cardW = (safeW - dpPx(48)).coerceAtMost(dpPx(360)).coerceAtLeast(minCardW)
            val verticalMargin = dpPx(PANEL_VERTICAL_MARGIN_DP)
            val maxCardH = (safeH - verticalMargin * 2).coerceAtLeast(0)
            val useWholeCardScroll = maxCardH < dpPx(WHOLE_CARD_SCROLL_THRESHOLD_DP)
            val preferredListMaxH = (safeH * 0.38f).toInt().coerceAtLeast(dpPx(190))
            return PanelViewportBudget(
                cardWidthPx = cardW,
                verticalMarginPx = verticalMargin,
                maxCardHeightPx = maxCardH,
                preferredDeviceListMaxHeightPx = preferredListMaxH,
                useWholeCardScroll = useWholeCardScroll,
            )
        }

        fun createLaunchIntent(context: Context): Intent =
            Intent(context, QuickCastPanelActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
    }

    private data class LatencyIndicatorViews(
        val container: LinearLayout,
        val value: TextView,
        val spinner: ProgressBar,
        val unit: TextView,
    )

    private val main = Handler(Looper.getMainLooper())
    private lateinit var targetStore: PrefsTargetAppStore
    private lateinit var deviceStore: PrefsDiscoveredDeviceStore
    private lateinit var settingsStore: PrefsCastSettingsStore
    private lateinit var routeState: CastRouteSelection.State
    private lateinit var palette: UiPalette

    private lateinit var scrimView: FrameLayout
    private lateinit var cardView: FrameLayout
    private lateinit var topSectionView: FrameLayout
    private lateinit var volRowView: LinearLayout
    private lateinit var sourceSectionView: LinearLayout
    private lateinit var deviceHeaderView: LinearLayout
    private lateinit var deviceListScrollView: ScrollView
    private lateinit var cardScrollView: ScrollView
    private lateinit var nowPlayingCard: NowPlayingCardController
    private lateinit var masterMuteBtn: FrameLayout
    private lateinit var masterMuteIcon: ImageView
    private lateinit var volumeBar: UiComponents.VolumeGuardSeekBar
    private lateinit var volumePctView: TextView
    private lateinit var sourceAutoBadge: TextView
    private lateinit var sourceGlobalBadge: TextView
    private lateinit var sourceGlobalHint: TextView
    private lateinit var quickSwitchRow: LinearLayout
    private lateinit var deviceCountView: TextView
    private lateinit var refreshBtn: FrameLayout
    private var restoreLastBtn: TextView? = null
    private lateinit var deviceList: LinearLayout
    private lateinit var alertBanner: LinearLayout
    private lateinit var alertText: TextView
    private var silenceRecoveryBanner: SilenceRecoveryBannerController? = null
    private var currentViewportBudget: PanelViewportBudget? = null
    private var currentWholeCardScroll: Boolean? = null
    private var lastInsetHorizontalPx: Int = 0
    private var lastInsetVerticalPx: Int = 0
    private var dismissing = false
    private val volumeKeyController by lazy {
        HardwareVolumeKeyController(
            shouldIntercept = {
                !dismissing &&
                    ::routeState.isInitialized &&
                    ::volumeBar.isInitialized &&
                    (routeState.selectedSpeakerIds.isNotEmpty() || (CastService.running.get() && !stopRequested)) &&
                    volumeConfirmDialog?.isShowing != true
            },
            currentVolume = { masterVolume },
            onPreview = { next ->
                volumeBar.progress = next
                applyMasterVolumeVisual(next)
                routeState.selectedSpeakerIds.forEach { id ->
                    speakerVolumeViews[id]?.first?.progress = next
                    applySpeakerVolumeVisual(id, next)
                }
            },
            onCommit = { target -> handleMasterVolumeReleased(target) },
        )
    }

    private var nowPlaying: NowPlayingInfo = NowPlayingInfo.unavailable("")
    private var nowPlayingUpdatedAtMs: Long = 0L
    private var nowPlayingTracker: NowPlayingTracker? = null
    private var selectedPackage: String = ""
    private var selectedLabel: String = ""
    private var selectedCert: String = ""
    private var currentSelectionAutoDetected: Boolean = false
    private var lastRenderedGlobalWireless: Boolean = false
    private var cachedLaunchableApps: List<LaunchableApp> = emptyList()
    private var favoriteSources: List<FavoriteAudioSource> = emptyList()
    private var lastSelectedSpeakerIds: List<String> = emptyList()
    private var masterVolume: Int = 35
    private val speakerVolume = mutableMapOf<String, Int>()
    private var lastSyncedVolumeRevision: Long = -1L
    private var needFreshAutoConnectSession: Boolean = true
    private var internalSubPageLaunched: Boolean = false
    private val speakerVolumeViews = mutableMapOf<String, Pair<UiComponents.VolumeGuardSeekBar, TextView>>()
    private val speakerSubtitles = mutableMapOf<String, TextView>()
    private val latencyIndicators = mutableMapOf<String, LatencyIndicatorViews>()

    private var masterVolumeConfirmedHigh = false
    private var suppressRoute = false
    private var castRequested = false
    private var stopRequested = false
    private var draggingMasterVolume = false
    private var draggingSpeakerVolume = false
    private val draggingSpeakerIds = linkedSetOf<String>()
    private var pendingDeviceListRender = false
    private var pendingStart: Intent? = null
    private var pendingCompatFallbackSpeakers: Set<String>? = null
    private var discoverInFlight = false
    private var refreshSpinnerAnim: ObjectAnimator? = null
    private var volumeConfirmDialog: Dialog? = null
    private var sharedUidConsentDialog: Dialog? = null
    internal var packageIdentityLookupForTest: PackageIdentityLookup? = null
    internal var resolveExecutorForTest: ((Runnable) -> Unit)? = null

    private val clearAlertRunnable = Runnable {
        if (::alertBanner.isInitialized) alertBanner.visibility = View.GONE
    }

    private val poll = object : Runnable {
        override fun run() {
            syncSharedVolumeMuteState()
            if (CastService.running.get()) {
                castRequested = false
                stopRequested = false
            }
            if (!CastService.running.get() && !castRequested && CastService.lastFailMessage.isNotBlank()) {
                showAlert(CastService.lastFailMessage)
                CastService.lastFailMessage = ""
                if (routeState.selectedSpeakerIds.isNotEmpty()) {
                    routeState = CastRouteSelection.selectThisDevice(routeState).state
                    renderDevices()
                }
            } else if (!CastService.running.get() && !castRequested && routeState.selectedSpeakerIds.isNotEmpty()) {
                routeState = CastRouteSelection.selectThisDevice(routeState).state
                renderDevices()
            } else if (CastService.running.get()) {
                val activeIps = CastService.activeReceiverIps()
                if (activeIps.isNotEmpty() && activeIps != routeState.selectedSpeakerIds) {
                    routeState = CastRouteSelection.syncActiveSpeakers(routeState, activeIps)
                    if (!draggingSpeakerVolume) {
                        renderDevices()
                    } else {
                        pendingDeviceListRender = true
                    }
                }
                if (CastService.source == "app") {
                    val activePkg = CastService.targetPackage
                    val activeLabel = CastService.targetLabel
                    val activeAuto = CastService.targetAutoDetected
                    if (activePkg.isNotBlank() &&
                        (activePkg != selectedPackage || activeAuto != currentSelectionAutoDetected)
                    ) {
                        selectedPackage = activePkg
                        selectedLabel = activeLabel.ifBlank { activePkg }
                        currentSelectionAutoDetected = activeAuto
                        targetStore.loadSelection()?.takeIf { it.packageName == activePkg }?.let {
                            selectedCert = it.signingCertSha256
                        }
                        renderAudioSourceSection()
                        nowPlayingTracker?.refresh()
                        bindNowPlaying()
                    }
                }
                CastService.consumeHotSwitchFeedback()?.let { feedback ->
                    showAlert(feedback, isInfo = true)
                }
            }
            if (lastRenderedGlobalWireless != isGlobalWirelessDisplay()) {
                renderAudioSourceSection()
            }
            refreshSilenceRecoveryBannerUi()
            val stats = runCatching { JSONObject(CastService.lastStats) }.getOrNull()
            syncExternalSpeakerVolumesFromStats(stats)
            updateLatencyAndSubtitleIndicators(stats)
            if (::nowPlayingCard.isInitialized) {
                nowPlayingCard.tickProgress()
            }
            main.postDelayed(this, 1000)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocaleManager.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        AppLog.init(applicationContext)
        targetStore = PrefsTargetAppStore(this)
        deviceStore = PrefsDiscoveredDeviceStore(this)
        settingsStore = PrefsCastSettingsStore(this)
        palette = UiPalette.forMode(settingsStore.isDark(this))

        QuickSettingsTileCompat.disableActivityTransition(this)
        QuickSettingsTileCompat.applyWindowBlurBehind(window, dp(22))

        loadPersistedState()
        needFreshAutoConnectSession = true
        buildUi()
        bindNowPlaying()
        renderAudioSourceSection()
        renderDevices()
        if (!isUiPreviewMode()) {
            scheduleEnterAnimation()
        }

        if (!isUiPreviewMode()) {
            loadLaunchableAppsAsync()
            nowPlayingTracker = NowPlayingTracker(
                context = this,
                onUpdate = { info ->
                    main.post {
                        nowPlaying = info
                        nowPlayingUpdatedAtMs = System.currentTimeMillis()
                        bindNowPlaying()
                    }
                },
            ).also { it.start() }
            if (routeState.devices.count { it.isCastSink && it.castable } == 0) {
                discover(forceRefreshNames = false)
            }
            main.post(poll)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::settingsStore.isInitialized) return
        internalSubPageLaunched = false
        val wantDark = settingsStore.isDark(this)
        if (wantDark != palette.isDark) {
            markInternalSubPageLaunched()
            recreate()
            return
        }
        loadTargetSelection()
        syncSharedVolumeMuteState()
        if (CastService.running.get()) {
            val activeIps = CastService.activeReceiverIps()
            if (activeIps.isNotEmpty()) {
                routeState = CastRouteSelection.syncActiveSpeakers(routeState, activeIps)
            }
        }
        nowPlayingTracker?.refresh()
        bindNowPlaying()
        renderAudioSourceSection()
        renderDevices()
        refreshSilenceRecoveryBannerUi()
        if (!isUiPreviewMode()) {
            if (needFreshAutoConnectSession) {
                needFreshAutoConnectSession = false
                AutoConnectSessionGuard.beginFreshStandbySession()
            }
            maybeAutoConnectLastSpeakers(afterFirstDiscovery = false)
        }
    }

    override fun onPause() {
        volumeKeyController.cancel()
        draggingMasterVolume = false
        draggingSpeakerVolume = false
        draggingSpeakerIds.clear()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !internalSubPageLaunched) {
            needFreshAutoConnectSession = true
        }
    }

    @Suppress("DEPRECATION")
    override fun startActivityForResult(intent: Intent?, requestCode: Int, options: Bundle?) {
        if (isInternalNavigationIntent(intent, requestCode)) {
            markInternalSubPageLaunched()
        }
        super.startActivityForResult(intent, requestCode, options)
    }

    private fun isInternalNavigationIntent(intent: Intent?, requestCode: Int): Boolean {
        if (requestCode == REQ_APP_PICKER || requestCode == REQ_PROJECTION) {
            return true
        }
        if (intent?.component?.packageName == packageName) return true
        val action = intent?.action.orEmpty()
        return action == Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS ||
            action == Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS ||
            action == Settings.ACTION_SETTINGS
    }

    private fun markInternalSubPageLaunched() {
        internalSubPageLaunched = true
        AutoConnectSessionGuard.onInternalSubPageLaunched()
    }

    override fun onDestroy() {
        volumeKeyController.cancel()
        pendingCompatFallbackSpeakers = null
        main.removeCallbacks(poll)
        main.removeCallbacks(clearAlertRunnable)
        if (::scrimView.isInitialized) scrimView.animate().cancel()
        if (::cardView.isInitialized) cardView.animate().cancel()
        stopRefreshSpinner()
        nowPlayingTracker?.stop()
        runCatching { volumeConfirmDialog?.dismiss() }
        runCatching { sharedUidConsentDialog?.dismiss() }
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (volumeKeyController.onDispatchKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        dismissAnimated()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (permissions.isEmpty()) {
            pendingCompatFallbackSpeakers = null
            return
        }
        var recordAudioGranted = false
        permissions.forEachIndexed { i, p ->
            val ok = grantResults.getOrNull(i) == PackageManager.PERMISSION_GRANTED
            if (p == Manifest.permission.RECORD_AUDIO) {
                if (ok) {
                    recordAudioGranted = true
                } else {
                    pendingCompatFallbackSpeakers = null
                    showAlert(getString(R.string.main_err_record_audio_denied))
                }
            }
        }
        if (recordAudioGranted) {
            val pending = pendingCompatFallbackSpeakers
            pendingCompatFallbackSpeakers = null
            if (!pending.isNullOrEmpty() && !CastService.running.get()) {
                clearAlertBanner()
                retrySpeakersAfterModeChange(pending)
                if (!::alertBanner.isInitialized || alertBanner.visibility != View.VISIBLE) {
                    showAlert(getString(R.string.silence_recovery_toast_switched_compat), isInfo = true)
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION) {
            val startIntent = pendingStart
            pendingStart = null
            if (resultCode == RESULT_OK && data != null && startIntent != null) {
                val currentIps = routeState.selectedSpeakerIds
                if (currentIps.isEmpty()) {
                    castRequested = false
                    routeState = CastRouteSelection.selectThisDevice(routeState).state
                    renderDevices()
                    return
                }
                startIntent.putExtra(CastService.EXTRA_IPS, currentIps.joinToString(","))
                castRequested = true
                CastService.primeConnectingReceivers(currentIps)
                startIntent
                    .putExtra(CastService.EXTRA_PROJ_CODE, resultCode)
                    .putExtra(CastService.EXTRA_PROJ_DATA, data)
                startForegroundService(startIntent)
                renderDevices()
            } else {
                castRequested = false
                routeState = CastRouteSelection.selectThisDevice(routeState).state
                renderDevices()
                showAlert(getString(R.string.main_status_projection_cancelled))
            }
        } else if (requestCode == REQ_APP_PICKER) {
            if (targetStore.hasInitializedFavoriteSources()) {
                favoriteSources = targetStore.loadFavoriteSources()
            }
            if (resultCode != RESULT_OK || data == null) {
                loadTargetSelection()
                renderAudioSourceSection()
                bindNowPlaying()
                return
            }
            val pickedPkg = data.getStringExtra(AppPickerActivity.EXTRA_PACKAGE).orEmpty()
            val pickedLabel = data.getStringExtra(AppPickerActivity.EXTRA_LABEL).orEmpty()
            val pickedCert = data.getStringExtra(AppPickerActivity.EXTRA_CERT).orEmpty()
            if (pickedPkg.isBlank()) {
                renderAudioSourceSection()
                return
            }
            applyManualTargetSelection(
                TargetAppSelection(
                    packageName = pickedPkg,
                    label = pickedLabel.ifBlank { pickedPkg },
                    signingCertSha256 = pickedCert,
                ),
            )
        }
    }

    private fun isUiPreviewMode(): Boolean = intent?.getBooleanExtra("ui_preview", false) == true

    private fun loadTargetSelection() {
        if (targetStore.hasInitializedFavoriteSources()) {
            favoriteSources = targetStore.loadFavoriteSources()
        }
        val saved = targetStore.loadSelection()
        if (saved != null) {
            selectedPackage = saved.packageName
            selectedLabel = saved.label
            selectedCert = saved.signingCertSha256
        }
        if (CastService.running.get() && CastService.source == "app" && CastService.targetPackage.isNotBlank()) {
            selectedPackage = CastService.targetPackage
            selectedLabel = CastService.targetLabel.ifBlank { selectedLabel.ifBlank { CastService.targetPackage } }
            currentSelectionAutoDetected = CastService.targetAutoDetected
        } else {
            currentSelectionAutoDetected = false
        }
    }

    private fun loadPersistedState() {
        loadTargetSelection()
        val policy = settingsStore.volumeGuardPolicy()
        val defaultMaster = AcceptanceAudioDefaults.speakerPremutePercent(BuildConfig.IS_ACCEPTANCE)
        masterVolume = VolumeSafetyGuard.clampForColdStartRestore(
            policy,
            settingsStore.loadMasterVolume(defaultMaster),
        )
        speakerVolume.clear()
        settingsStore.loadSpeakerVolumes().forEach { (id, v) ->
            speakerVolume[id] = VolumeSafetyGuard.clampForColdStartRestore(policy, v)
        }
        syncSharedVolumeMuteState()
        lastSelectedSpeakerIds = deviceStore.loadLastSelectedSpeakerIds()
        val cached = deviceStore.loadDevices()
        val prioritized = CastRouteSelection.prioritizeDevices(
            listOf(CastRouteSelection.Device("this", getString(R.string.main_this_device_name), Kind.THIS_DEVICE, true)) + cached,
            lastSelectedSpeakerIds,
        )
        routeState = CastRouteSelection.initial(prioritized)
        if (CastService.running.get()) {
            val activeIps = CastService.activeReceiverIps()
            if (activeIps.isNotEmpty()) {
                routeState = CastRouteSelection.syncActiveSpeakers(routeState, activeIps)
            }
        }
    }

    private fun buildUi() {
        WindowInsetsApplyCompat.applyEdgeToEdge(this, palette.isDark)
        currentViewportBudget = null
        currentWholeCardScroll = null
        lastInsetHorizontalPx = 0
        lastInsetVerticalPx = 0

        val supportsBlur = QuickSettingsTileCompat.supportsWindowBlurBehind()
        val scrimColor = when {
            palette.isDark && supportsBlur -> Color.argb(34, 6, 10, 18)
            palette.isDark -> Color.argb(88, 6, 10, 18)
            supportsBlur -> Color.argb(38, 226, 234, 246)
            else -> Color.argb(72, 15, 23, 42)
        }
        val scrim = object : FrameLayout(this) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
                    post {
                        if (!isFinishing && !isDestroyed && scrimView === this) {
                            applyViewportBudgetFor(
                                availableWidthPx = (width - paddingLeft - paddingRight).coerceAtLeast(0),
                                availableHeightPx = (height - paddingTop - paddingBottom).coerceAtLeast(0),
                            )
                        }
                    }
                }
            }
        }.apply {
            setBackgroundColor(scrimColor)
            isClickable = true
            setOnClickListener { dismissAnimated() }
        }
        scrimView = scrim

        val cardFill = when {
            palette.isDark && supportsBlur -> Color.argb(148, 18, 24, 36)
            palette.isDark -> Color.argb(218, 18, 24, 36)
            supportsBlur -> Color.argb(176, 250, 252, 255)
            else -> Color.argb(234, 250, 252, 255)
        }
        val cardStroke = if (palette.isDark) Color.argb(56, 255, 255, 255) else Color.argb(198, 255, 255, 255)
        val cardPad = dp(14)
        val card = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val effectiveHeightSpec = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                    val fallbackMaxH = currentViewportBudget?.maxCardHeightPx
                        ?: (resources.displayMetrics.heightPixels - dp(PANEL_VERTICAL_MARGIN_DP * 2)).coerceAtLeast(0)
                    MeasureSpec.makeMeasureSpec(fallbackMaxH, MeasureSpec.AT_MOST)
                } else {
                    heightMeasureSpec
                }
                super.onMeasure(widthMeasureSpec, effectiveHeightSpec)
            }
        }.apply {
            tag = TAG_PANEL_CARD
            background = UiComponents.roundedDrawable(
                fillColor = cardFill,
                radiusPx = dpf(22f),
                strokeColor = cardStroke,
                strokeWidthPx = dp(1).coerceAtLeast(1),
            )
            setPadding(cardPad, cardPad, cardPad, cardPad)
            isClickable = true
            elevation = dpf(14f)
        }
        cardView = card

        // 1. 正在播放区（与 MainActivity 100% 共享同一组件，悬浮卡启用紧凑模式）+ 卡片右上角窝爱听主界面圆钮
        nowPlayingCard = NowPlayingCardController(
            context = this,
            palette = palette,
            onOpenMusicApp = { openNowPlayingApp() },
            onSkipPrevious = { nowPlayingTracker?.skipPrevious() },
            onPlayPause = {
                if (nowPlayingTracker?.playPause() != true) {
                    openNowPlayingApp()
                }
            },
            onSkipNext = { nowPlayingTracker?.skipNext() },
            onSeekTo = { posMs -> nowPlayingTracker?.seekTo(posMs) },
            onOpenNotifSettings = {
                runCatching {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            },
            compact = true,
        )
        val openAppBtn = UiComponents.iconCircleButton(
            context = this,
            palette = palette,
            iconRes = R.drawable.ic_stat_miplay,
            contentDesc = getString(R.string.quick_panel_open_app),
            sizeDp = 28,
            iconDp = 16,
        ) {
            openFullApp()
        }.apply {
            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END)
        }
        topSectionView = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(
                nowPlayingCard.rootView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(openAppBtn)
        }

        // 2. 总音量条（带左侧一键静音热区，与 MainActivity volRow 布局一致，不增加额外行高）
        volRowView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(1), 0, dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        masterMuteIcon = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
        }
        val muteBtnSize = dp(32)
        masterMuteBtn = FrameLayout(this).apply {
            tag = TAG_MASTER_MUTE_BTN
            layoutParams = LinearLayout.LayoutParams(muteBtnSize, muteBtnSize).apply {
                marginEnd = dp(2)
            }
            background = UiComponents.rippleSurface(Color.TRANSPARENT, muteBtnSize / 2f, palette.ripple)
            isClickable = true
            isFocusable = true
            addView(masterMuteIcon)
            setOnClickListener { handleMasterMuteToggle() }
        }
        volRowView.addView(masterMuteBtn)
        val masterPolicy = settingsStore.volumeGuardPolicy()
        val masterWarning = VolumeSafetyGuard.isInHighVolumeZone(masterPolicy, masterVolume)
        volumePctView = TextView(this).apply {
            text = "$masterVolume%"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (masterWarning) volumeWarningColor(onSelectedRow = false) else palette.textSecondary)
            gravity = Gravity.END
            minWidth = dp(32)
        }
        volumeBar = UiComponents.styledVolumeSeekBar(
            context = this,
            activeColor = palette.accent,
            warningColor = volumeWarningColor(onSelectedRow = false),
            trackColor = palette.trackIdle,
            thumbFillColor = Color.WHITE,
            warning = masterWarning,
        ).apply {
            max = 100
            progress = masterVolume
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    applyMasterVolumeVisual(p)
                    if (fromUser) {
                        routeState.selectedSpeakerIds.forEach { id ->
                            speakerVolumeViews[id]?.first?.progress = p
                            applySpeakerVolumeVisual(id, p)
                        }
                    }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {
                    draggingMasterVolume = true
                }
                override fun onStopTrackingTouch(s: SeekBar?) {
                    draggingMasterVolume = false
                    handleMasterVolumeReleased(progress)
                }
            })
        }
        volRowView.addView(volumeBar)
        volRowView.addView(volumePctView)
        updateMasterMuteButtonVisual(masterVolume)

        // 3. 紧凑投送音源切换区（对齐 macOS 悬浮卡：标题 + 自动识别/全局媒体徽章 + 管理入口 + 横向常用音源胶囊）
        sourceSectionView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        val sourceHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        sourceHeader.addView(
            TextView(this).apply {
                text = getString(R.string.quick_panel_source_title)
                setTextColor(palette.textSecondary)
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
            },
        )
        sourceAutoBadge = TextView(this).apply {
            text = getString(R.string.main_source_auto_badge)
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.accentBright)
            background = UiComponents.roundedDrawable(palette.accentSoftBg, dpf(999f))
            setPadding(dp(6), dp(1), dp(6), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) }
            visibility = View.GONE
        }
        sourceHeader.addView(sourceAutoBadge)
        sourceGlobalBadge = TextView(this).apply {
            text = getString(R.string.quick_panel_source_global_badge)
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.accentBright)
            background = UiComponents.roundedDrawable(palette.accentSoftBg, dpf(999f))
            setPadding(dp(6), dp(1), dp(6), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) }
            visibility = View.GONE
        }
        sourceHeader.addView(sourceGlobalBadge)
        sourceHeader.addView(
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            },
        )
        val manageBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiComponents.rippleSurface(
                fillColor = Color.TRANSPARENT,
                radiusPx = dpf(999f),
                rippleColor = palette.ripple,
            )
            setPadding(dp(6), dp(2), dp(2), dp(2))
            isClickable = true
            isFocusable = true
            setOnClickListener { openAppPicker() }
        }
        manageBtn.addView(
            TextView(this).apply {
                text = getString(R.string.main_source_manage)
                textSize = 11f
                setTextColor(palette.textSecondary)
            },
        )
        manageBtn.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_ui_chevron_right)
                setColorFilter(palette.textTertiary)
                layoutParams = LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginStart = dp(1) }
            },
        )
        sourceHeader.addView(manageBtn)
        sourceSectionView.addView(sourceHeader)

        sourceGlobalHint = TextView(this).apply {
            textSize = 10.5f
            setTextColor(palette.textSecondary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(5))
            visibility = View.GONE
        }
        sourceSectionView.addView(sourceGlobalHint)

        quickSwitchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val quickSwitchScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(quickSwitchRow)
        }
        sourceSectionView.addView(quickSwitchScroll)

        // 4. 输出设备标题栏（样式 B：左标题 + 右计数/恢复上次/刷新按钮）
        deviceHeaderView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        deviceHeaderView.addView(
            TextView(this).apply {
                text = getString(R.string.main_output_devices)
                setTextColor(palette.textSecondary)
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        deviceCountView = TextView(this).apply {
            setTextColor(palette.textTertiary)
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
        }
        deviceHeaderView.addView(deviceCountView)

        restoreLastBtn = TextView(this).apply {
            text = getString(R.string.main_restore_last_speakers)
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(palette.accentBright)
            background = UiComponents.rippleSurface(
                fillColor = palette.accentSoftBg,
                radiusPx = dpf(999f),
                rippleColor = palette.ripple,
            )
            setPadding(dp(8), dp(3), dp(8), dp(3))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
            setOnClickListener { restoreLastUsedSpeakers() }
        }
        deviceHeaderView.addView(restoreLastBtn)

        refreshBtn = UiComponents.iconCircleButton(
            context = this,
            palette = palette,
            iconRes = R.drawable.ic_ui_refresh,
            contentDesc = getString(R.string.main_refresh_devices_desc),
            sizeDp = 28,
            iconDp = 15,
        ) {
            discover(forceRefreshNames = true)
        }
        deviceHeaderView.addView(refreshBtn)

        // 4. 输出设备列表与滚动容器：竖屏/充裕视口保留顶栏固定 + 列表限高滚动；横屏/紧凑视口切换整卡单一垂直滚动避免嵌套冲突与截断
        deviceList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = TAG_DEVICE_LIST
        }
        deviceListScrollView = ScrollView(this).apply {
            tag = TAG_DEVICE_LIST_SCROLL
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        cardScrollView = ScrollView(this).apply {
            tag = TAG_CARD_SCROLL
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        silenceRecoveryBanner = SilenceRecoveryBannerController(
            context = this,
            palette = palette,
            compact = true,
            onSwitchToCompatibility = { handleSilenceSwitchToCompatibilityMode() },
            onDisableLocalMute = { handleSilenceDisableLocalMute() },
            onReconnect = { handleSilenceReconnectCast() },
        )

        // 按需轻量提示条
        alertBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiComponents.roundedDrawable(
                fillColor = palette.rowIdleBg,
                radiusPx = dpf(UiPalette.RADIUS_CONTROL_DP.toFloat()),
                strokeColor = palette.rowIdleBorder,
                strokeWidthPx = dp(1).coerceAtLeast(1),
            )
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            visibility = View.GONE
            isClickable = true
            setOnClickListener { visibility = View.GONE }
        }
        alertText = TextView(this).apply {
            textSize = 11.5f
            setTextColor(palette.statusWarning)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        alertBanner.addView(alertText)

        applyViewportBudgetFor(
            availableWidthPx = resources.displayMetrics.widthPixels,
            availableHeightPx = resources.displayMetrics.heightPixels,
        )
        scrim.addView(card)
        ViewCompat.setOnApplyWindowInsetsListener(scrim) { v, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            lastInsetHorizontalPx = bars.left + bars.right
            lastInsetVerticalPx = bars.top + bars.bottom
            val baseW = v.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            val baseH = v.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            applyViewportBudgetFor(
                availableWidthPx = (baseW - lastInsetHorizontalPx).coerceAtLeast(0),
                availableHeightPx = (baseH - lastInsetVerticalPx).coerceAtLeast(0),
            )
            windowInsets
        }
        setContentView(scrim)
        ViewCompat.requestApplyInsets(scrim)
    }

    private fun applyViewportBudgetFor(availableWidthPx: Int, availableHeightPx: Int) {
        if (!::cardView.isInitialized) return
        val budget = computeViewportBudget(
            availableWidthPx = availableWidthPx,
            availableHeightPx = availableHeightPx,
            density = resources.displayMetrics.density,
        )
        val prev = currentViewportBudget
        currentViewportBudget = budget

        val lp = (cardView.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(budget.cardWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        val lpChanged = lp.width != budget.cardWidthPx ||
            lp.topMargin != budget.verticalMarginPx ||
            lp.bottomMargin != budget.verticalMarginPx
        if (lpChanged || cardView.layoutParams == null) {
            lp.width = budget.cardWidthPx
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.CENTER
            lp.topMargin = budget.verticalMarginPx
            lp.bottomMargin = budget.verticalMarginPx
            cardView.layoutParams = lp
        }

        if (currentWholeCardScroll != budget.useWholeCardScroll || cardView.childCount == 0) {
            currentWholeCardScroll = budget.useWholeCardScroll
            rebuildCardScrollHierarchy(wholeCardScroll = budget.useWholeCardScroll)
        } else if (prev?.preferredDeviceListMaxHeightPx != budget.preferredDeviceListMaxHeightPx) {
            cardView.requestLayout()
        }
    }

    private fun detachFromParent(view: View) {
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun rebuildCardScrollHierarchy(wholeCardScroll: Boolean) {
        cardView.removeAllViews()
        detachFromParent(topSectionView)
        detachFromParent(volRowView)
        detachFromParent(sourceSectionView)
        detachFromParent(deviceHeaderView)
        detachFromParent(deviceList)
        detachFromParent(deviceListScrollView)
        detachFromParent(cardScrollView)
        silenceRecoveryBanner?.rootView?.let { detachFromParent(it) }
        detachFromParent(alertBanner)

        if (wholeCardScroll) {
            val scrollContent = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(topSectionView)
                addView(volRowView)
                addView(sourceSectionView)
                addView(deviceHeaderView)
                addView(
                    deviceList,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                silenceRecoveryBanner?.rootView?.let { addView(it) }
                addView(alertBanner)
            }
            cardScrollView.removeAllViews()
            cardScrollView.scrollTo(0, 0)
            cardScrollView.addView(
                scrollContent,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            cardView.addView(
                cardScrollView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        } else {
            deviceListScrollView.removeAllViews()
            deviceListScrollView.scrollTo(0, 0)
            deviceListScrollView.addView(
                deviceList,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            val pinnedContent = ConstrainedPanelLayout(
                context = this,
                scrollChild = deviceListScrollView,
                maxScrollChildHeightProvider = {
                    currentViewportBudget?.preferredDeviceListMaxHeightPx
                        ?: (resources.displayMetrics.heightPixels * 0.38f).toInt().coerceAtLeast(dp(190))
                },
            ).apply {
                addView(topSectionView)
                addView(volRowView)
                addView(sourceSectionView)
                addView(deviceHeaderView)
                addView(
                    deviceListScrollView,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                silenceRecoveryBanner?.rootView?.let { addView(it) }
                addView(alertBanner)
            }
            cardView.addView(
                pinnedContent,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    /**
     * 充裕视口（竖屏/平板）下保证顶栏与提示条优先完整测量，再按剩余可用高度与偏好上限双重约束列表滚动区，
     * 避免 `LinearLayout` 在 `AT_MOST` 下让子列表撑破外层卡片高度并被裁切。
     */
    private class ConstrainedPanelLayout(
        context: Context,
        private val scrollChild: View,
        private val maxScrollChildHeightProvider: () -> Int,
    ) : LinearLayout(context) {
        init {
            orientation = VERTICAL
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val heightMode = MeasureSpec.getMode(heightMeasureSpec)
            val availableHeight = MeasureSpec.getSize(heightMeasureSpec)
            if (heightMode == MeasureSpec.UNSPECIFIED || availableHeight <= 0) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }

            var fixedHeight = paddingTop + paddingBottom
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child === scrollChild || child.visibility == View.GONE) continue
                measureChildWithMargins(child, widthMeasureSpec, 0, heightMeasureSpec, 0)
                val lp = child.layoutParams as MarginLayoutParams
                fixedHeight += child.measuredHeight + lp.topMargin + lp.bottomMargin
            }

            var scrollTotalHeight = 0
            if (scrollChild.visibility != View.GONE) {
                val scrollLp = scrollChild.layoutParams as MarginLayoutParams
                val remainingForScroll = (availableHeight - fixedHeight - scrollLp.topMargin - scrollLp.bottomMargin)
                    .coerceAtLeast(0)
                val capHeight = minOf(maxScrollChildHeightProvider(), remainingForScroll)
                val childWidthSpec = getChildMeasureSpec(
                    widthMeasureSpec,
                    paddingLeft + paddingRight + scrollLp.leftMargin + scrollLp.rightMargin,
                    scrollLp.width,
                )
                val childHeightSpec = MeasureSpec.makeMeasureSpec(capHeight, MeasureSpec.AT_MOST)
                scrollChild.measure(childWidthSpec, childHeightSpec)
                scrollTotalHeight = scrollChild.measuredHeight + scrollLp.topMargin + scrollLp.bottomMargin
            }

            val totalHeight = fixedHeight + scrollTotalHeight
            val maxChildWidth = (0 until childCount)
                .asSequence()
                .map { getChildAt(it) }
                .filter { it.visibility != View.GONE }
                .maxOfOrNull { child ->
                    val lp = child.layoutParams as MarginLayoutParams
                    child.measuredWidth + lp.leftMargin + lp.rightMargin
                } ?: 0
            val desiredWidth = maxChildWidth + paddingLeft + paddingRight

            setMeasuredDimension(
                resolveSize(desiredWidth, widthMeasureSpec),
                resolveSize(totalHeight, heightMeasureSpec),
            )
        }
    }

    private fun scheduleEnterAnimation() {
        scrimView.alpha = 0f
        cardView.alpha = 0f
        cardView.scaleX = 0.92f
        cardView.scaleY = 0.92f
        cardView.translationY = dpf(18f)

        val observer = cardView.viewTreeObserver
        observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (cardView.viewTreeObserver.isAlive) {
                    cardView.viewTreeObserver.removeOnPreDrawListener(this)
                }
                val emphasizedOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)
                val fadeOut = DecelerateInterpolator(1.5f)
                scrimView.animate()
                    .alpha(1f)
                    .setDuration(220L)
                    .setInterpolator(fadeOut)
                    .start()
                cardView.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setDuration(280L)
                    .setInterpolator(emphasizedOut)
                    .start()
                ObjectAnimator.ofFloat(cardView, View.ALPHA, 0f, 1f).apply {
                    duration = 200L
                    interpolator = fadeOut
                    start()
                }
                return true
            }
        })
    }

    private fun dismissAnimated() {
        if (dismissing) return
        dismissing = true
        if (isUiPreviewMode() || !::cardView.isInitialized || !::scrimView.isInitialized) {
            finishWithoutTransition()
            return
        }
        val emphasizedIn = PathInterpolator(0.4f, 0f, 1f, 1f)
        scrimView.animate().cancel()
        cardView.animate().cancel()
        scrimView.animate()
            .alpha(0f)
            .setDuration(180L)
            .setInterpolator(emphasizedIn)
            .start()
        cardView.animate()
            .alpha(0f)
            .scaleX(0.94f)
            .scaleY(0.94f)
            .translationY(dpf(14f))
            .setDuration(180L)
            .setInterpolator(emphasizedIn)
            .withEndAction { finishWithoutTransition() }
            .start()
    }

    private fun finishWithoutTransition() {
        finish()
        QuickSettingsTileCompat.disableActivityTransition(this)
    }

    private fun openFullApp() {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
        )
        finishWithoutTransition()
    }

    private fun isNotificationListenerEnabled(): Boolean {
        if (isUiPreviewMode()) return true
        val flat = runCatching {
            Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        val cn = ComponentName(this, NowPlayingNotificationListener::class.java).flattenToString()
        val shortCn = ComponentName(this, NowPlayingNotificationListener::class.java).flattenToShortString()
        return flat.split(':').any { it.equals(cn, ignoreCase = true) || it.equals(shortCn, ignoreCase = true) }
    }

    private fun bindNowPlaying() {
        if (!::nowPlayingCard.isInitialized) return
        nowPlayingCard.bind(
            info = nowPlaying,
            infoUpdatedAtMs = nowPlayingUpdatedAtMs,
            notifAccessGranted = isNotificationListenerEnabled(),
            selectedPackage = selectedPackage,
            selectedLabel = selectedLabel,
        )
    }

    private fun openNowPlayingApp() {
        val pkg = nowPlaying.sourcePackage?.takeIf { it.isNotBlank() }
            ?: selectedPackage.takeIf { it.isNotBlank() }
            ?: return
        val launch = packageManager.getLaunchIntentForPackage(pkg) ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            startActivity(launch)
            finishWithoutTransition()
        }
    }

    private fun isGlobalWirelessDisplay(): Boolean = GlobalMediaScopeUxPolicy.isDisplayingGlobalMedia(
        configuredEngine = settingsStore.captureEngineMode,
        configuredScope = settingsStore.captureScopeMode,
        serviceRunning = CastService.running.get(),
        activeServiceSource = CastService.source,
        activeServiceScope = CastService.activeScopeMode,
    )

    private fun loadLaunchableAppsAsync() {
        Thread {
            val apps = AndroidLaunchableApps.list(this)
            val favs = targetStore.ensureFavoriteSourcesInitialized(apps, selfPackage = packageName)
            main.post {
                if (isFinishing || isDestroyed) return@post
                cachedLaunchableApps = apps
                favoriteSources = favs
                renderAudioSourceSection()
            }
        }.start()
    }

    private fun renderAudioSourceSection() {
        if (!::quickSwitchRow.isInitialized) return
        val globalWireless = isGlobalWirelessDisplay()
        lastRenderedGlobalWireless = globalWireless

        if (::sourceAutoBadge.isInitialized) {
            sourceAutoBadge.visibility = if (!globalWireless && currentSelectionAutoDetected && selectedPackage.isNotBlank()) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
        if (::sourceGlobalBadge.isInitialized) {
            sourceGlobalBadge.visibility = if (globalWireless) View.VISIBLE else View.GONE
        }
        if (::sourceGlobalHint.isInitialized) {
            if (globalWireless) {
                val supportsSingleApp = CaptureEngineCapabilities.forSdkInt(Build.VERSION.SDK_INT)
                    .supportsShellSingleAppPolicy
                sourceGlobalHint.text = getString(
                    if (supportsSingleApp) R.string.main_source_global_sub else R.string.main_source_global_sub_api30,
                )
                sourceGlobalHint.visibility = View.VISIBLE
            } else {
                sourceGlobalHint.visibility = View.GONE
            }
        }

        quickSwitchRow.removeAllViews()
        val effectiveCurrentPkg = if (globalWireless) null else selectedPackage.takeIf { it.isNotBlank() }
        val useFavorites = targetStore.hasInitializedFavoriteSources()
        val candidates = if (useFavorites) {
            LaunchableAppCatalog.quickSwitchCandidatesFromFavorites(
                apps = cachedLaunchableApps,
                favoriteSources = favoriteSources,
                currentPackage = effectiveCurrentPkg,
                limit = favoriteSources.size.coerceAtLeast(4),
                selfPackage = packageName,
            )
        } else {
            LaunchableAppCatalog.quickSwitchCandidates(
                apps = cachedLaunchableApps,
                recentPackages = targetStore.loadRecentSelections().map { it.packageName },
                currentPackage = effectiveCurrentPkg,
                limit = 4,
                selfPackage = packageName,
            )
        }

        val displayApps = when {
            candidates.isNotEmpty() -> candidates
            !globalWireless && selectedPackage.isNotBlank() -> listOf(
                LaunchableApp(
                    packageName = selectedPackage,
                    label = selectedLabel.ifBlank { selectedPackage },
                    hasMainLauncher = true,
                ),
            )
            else -> emptyList()
        }

        if (displayApps.isEmpty()) {
            quickSwitchRow.addView(buildChooseSourcePill())
            return
        }

        displayApps.forEachIndexed { idx, app ->
            val isCurrent = !globalWireless && app.packageName == selectedPackage
            quickSwitchRow.addView(
                buildQuickSourceChip(
                    app = app,
                    isCurrent = isCurrent,
                    isLast = idx == displayApps.lastIndex,
                ),
            )
        }
    }

    private fun buildChooseSourcePill(): View {
        val bgColor = if (palette.isDark) Color.argb(34, 255, 255, 255) else Color.argb(156, 255, 255, 255)
        val borderColor = if (palette.isDark) Color.argb(40, 255, 255, 255) else Color.argb(26, 15, 23, 42)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiComponents.rippleSurface(
                fillColor = bgColor,
                radiusPx = dpf(999f),
                rippleColor = palette.ripple,
                strokeColor = borderColor,
                strokeWidthPx = dp(1).coerceAtLeast(1),
            )
            setPadding(dp(10), dp(5), dp(12), dp(5))
            isClickable = true
            isFocusable = true
            setOnClickListener { openAppPicker() }
            addView(
                ImageView(this@QuickCastPanelActivity).apply {
                    setImageResource(R.drawable.ic_ui_music_note)
                    setColorFilter(palette.accentBright)
                    layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(5) }
                },
            )
            addView(
                TextView(this@QuickCastPanelActivity).apply {
                    text = getString(R.string.quick_panel_source_choose)
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(palette.textPrimary)
                },
            )
        }
    }

    private fun buildQuickSourceChip(app: LaunchableApp, isCurrent: Boolean, isLast: Boolean): View {
        val bgColor = when {
            isCurrent && palette.isDark -> Color.argb(228, 238, 244, 251)
            isCurrent -> Color.argb(235, 235, 243, 255)
            palette.isDark -> Color.argb(34, 255, 255, 255)
            else -> Color.argb(156, 255, 255, 255)
        }
        val borderColor = when {
            isCurrent && palette.isDark -> Color.argb(240, 255, 255, 255)
            isCurrent -> palette.accent
            palette.isDark -> Color.argb(40, 255, 255, 255)
            else -> Color.argb(26, 15, 23, 42)
        }
        val borderW = if (isCurrent && !palette.isDark) dp(2).coerceAtLeast(2) else dp(1).coerceAtLeast(1)
        val txtColor = if (isCurrent) palette.onSelectedPrimary else palette.textPrimary

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiComponents.rippleSurface(
                fillColor = bgColor,
                radiusPx = dpf(999f),
                rippleColor = if (isCurrent) palette.rippleOnSelected else palette.ripple,
                strokeColor = borderColor,
                strokeWidthPx = borderW,
            )
            setPadding(dp(8), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = if (isLast) 0 else dp(6) }
            isClickable = true
            isFocusable = true
            tag = TAG_SOURCE_CHIP_PREFIX + app.packageName
            setOnClickListener { quickSelectApp(app) }

            val icon = ImageView(this@QuickCastPanelActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(5) }
                setColorFilter(txtColor)
            }
            UiIconCache.bindAppIcon(this@QuickCastPanelActivity, icon, app.packageName)
            addView(icon)

            addView(
                TextView(this@QuickCastPanelActivity).apply {
                    text = app.label
                    textSize = 11.5f
                    setTypeface(null, if (isCurrent) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(txtColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = dp(128)
                },
            )
        }
    }

    private fun quickSelectApp(app: LaunchableApp) {
        if (app.packageName == selectedPackage &&
            settingsStore.sourceMode != "silent" &&
            !isGlobalWirelessDisplay()
        ) {
            return
        }
        val task = Runnable {
            val approvedShared = targetStore.loadSharedUidConsent(app.packageName)
            val resolver = CaptureTargetResolver(packageIdentityLookupForTest ?: AndroidPackageIdentityLookup(this))
            when (val r = resolver.resolveForCapture(app.packageName, approvedSharedUidPackages = approvedShared)) {
                is CaptureTargetResult.Fail -> main.post {
                    if (isFinishing || isDestroyed) return@post
                    if (r.reason == CaptureFailReason.SHARED_UID && r.sharedPackages.size > 1) {
                        runCatching { sharedUidConsentDialog?.dismiss() }
                        sharedUidConsentDialog = SharedUidConsentDialog.show(
                            activity = this,
                            palette = palette,
                            targetLabel = app.label,
                            targetPackage = app.packageName,
                            sharedPackages = r.sharedPackages,
                            onAllow = {
                                targetStore.saveSharedUidConsent(app.packageName, r.sharedPackages)
                                quickSelectApp(app)
                            },
                            onDismissed = { sharedUidConsentDialog = null },
                        )
                    } else {
                        showAlert(r.localizedMessage(this))
                    }
                }
                is CaptureTargetResult.Ok -> {
                    val sel = TargetAppSelection(
                        packageName = r.packageName,
                        label = app.label,
                        signingCertSha256 = r.signingCertSha256,
                    )
                    main.post {
                        if (isFinishing || isDestroyed) return@post
                        applyManualTargetSelection(sel)
                    }
                }
            }
        }
        resolveExecutorForTest?.invoke(task) ?: Thread(task).start()
    }

    private fun persistManualTargetSelection(selection: TargetAppSelection) {
        selectedPackage = selection.packageName
        selectedLabel = selection.label
        selectedCert = selection.signingCertSha256
        targetStore.saveSelection(selection)
    }

    private fun applyManualTargetSelection(selection: TargetAppSelection) {
        val action = ManualSourceSwitchPolicy.decide(
            ManualSourceSwitchPolicy.Input(
                serviceRunning = CastService.running.get(),
                activeServiceSource = CastService.source,
                activeScopeMode = CastService.activeScopeMode,
                activeTargetPackage = CastService.targetPackage,
                pickedPackage = selection.packageName,
            ),
        )
        val manualOverrideBlockedPkg = nowPlaying.sourcePackage?.takeIf {
            it.isNotBlank() && it != selection.packageName
        }
        settingsStore.sourceMode = "app"
        when (action) {
            ManualSourceSwitchPolicy.Action.HOT_SWITCH_IN_CAST -> {
                startService(
                    Intent(this, CastService::class.java)
                        .setAction(CastService.ACTION_SWITCH_SOURCE)
                        .putExtra(CastService.EXTRA_TARGET_PACKAGE, selection.packageName)
                        .putExtra(CastService.EXTRA_TARGET_LABEL, selection.label)
                        .putExtra(CastService.EXTRA_MANUAL_OVERRIDE_BLOCKED_PKG, manualOverrideBlockedPkg.orEmpty()),
                )
                showAlert(getString(R.string.main_status_switching_source, selection.label), isInfo = true)
                renderAudioSourceSection()
            }
            ManualSourceSwitchPolicy.Action.KEEP_ACTIVE_TARGET -> {
                CastService.targetAutoDetected = false
                currentSelectionAutoDetected = false
                persistManualTargetSelection(selection)
                renderAudioSourceSection()
                bindNowPlaying()
            }
            ManualSourceSwitchPolicy.Action.PERSIST_SELECTION_ONLY -> {
                val scopeOutcome = GlobalMediaScopeUxPolicy.decideManualAppPick(
                    configuredEngine = settingsStore.captureEngineMode,
                    configuredScope = settingsStore.captureScopeMode,
                    supportsShellSingleAppPolicy = CaptureEngineCapabilities.forSdkInt(Build.VERSION.SDK_INT)
                        .supportsShellSingleAppPolicy,
                    serviceRunning = CastService.running.get(),
                    activeServiceSource = CastService.source,
                    activeServiceScope = CastService.activeScopeMode,
                )
                if (scopeOutcome == GlobalMediaScopeUxPolicy.PickOutcome.AUTO_SWITCH_TO_SINGLE_APP ||
                    scopeOutcome == GlobalMediaScopeUxPolicy.PickOutcome.SWITCH_TO_SINGLE_APP_ON_NEXT_CAST
                ) {
                    settingsStore.captureScopeMode = CaptureScopeMode.SINGLE_APP
                }
                currentSelectionAutoDetected = false
                persistManualTargetSelection(selection)
                renderAudioSourceSection()
                bindNowPlaying()
                when (scopeOutcome) {
                    GlobalMediaScopeUxPolicy.PickOutcome.AUTO_SWITCH_TO_SINGLE_APP -> {
                        showAlert(getString(R.string.main_status_switched_single_app, selection.label), isInfo = true)
                    }
                    GlobalMediaScopeUxPolicy.PickOutcome.SWITCH_TO_SINGLE_APP_ON_NEXT_CAST -> {
                        showAlert(getString(R.string.main_alert_switched_single_app_next_cast, selection.label))
                    }
                    GlobalMediaScopeUxPolicy.PickOutcome.KEEP_GLOBAL_MEDIA_API30_ONLY -> {
                        showAlert(getString(R.string.main_alert_global_only_api30, selection.label))
                    }
                    GlobalMediaScopeUxPolicy.PickOutcome.NORMAL_SINGLE_APP_FLOW -> Unit
                }
            }
        }
    }

    private fun openAppPicker() {
        startActivityForResult(Intent(this, AppPickerActivity::class.java), REQ_APP_PICKER)
    }

    private fun renderDevices() {
        if (!::deviceList.isInitialized) return
        pendingDeviceListRender = false
        deviceList.removeAllViews()
        latencyIndicators.clear()
        speakerSubtitles.clear()
        speakerVolumeViews.clear()
        suppressRoute = true
        val visible = CastRouteSelection.filterVisibleDevices(
            routeState.devices,
            settingsStore.showAllDiscovered,
        )
        val castableSinks = visible.count { it.isCastSink && it.castable }
        deviceCountView.text = if (castableSinks > 0) {
            getString(R.string.main_found_castable_count, castableSinks)
        } else {
            getString(R.string.main_multiroom_support)
        }
        visible.forEachIndexed { idx, d ->
            deviceList.addView(deviceRow(d, isLast = idx == visible.lastIndex))
        }
        suppressRoute = false
        val stats = runCatching { JSONObject(CastService.lastStats) }.getOrNull()
        updateLatencyAndSubtitleIndicators(stats)
        updateRestoreLastButton()
    }

    private fun updateRestoreLastButton() {
        val btn = restoreLastBtn ?: return
        val isCasting = (CastService.running.get() && !stopRequested) ||
            castRequested ||
            routeState.selectedSpeakerIds.isNotEmpty()
        if (isCasting) {
            btn.visibility = View.GONE
            return
        }
        val restorable = CastRouteSelection.resolveRestorableSpeakerIds(routeState.devices, lastSelectedSpeakerIds)
        if (restorable.isEmpty()) {
            btn.visibility = View.GONE
            return
        }
        btn.text = if (restorable.size > 1) {
            getString(R.string.main_restore_last_speakers_multi, restorable.size)
        } else {
            getString(R.string.main_restore_last_speakers)
        }
        btn.visibility = View.VISIBLE
    }

    private fun restoreLastUsedSpeakers(fromAutoConnect: Boolean = false) {
        val restorable = CastRouteSelection.resolveRestorableSpeakerIds(routeState.devices, lastSelectedSpeakerIds)
        if (restorable.isEmpty()) {
            updateRestoreLastButton()
            return
        }
        if (!fromAutoConnect) {
            AutoConnectSessionGuard.onUserStartedCast()
        }
        var next = routeState
        restorable.forEach { id ->
            next = CastRouteSelection.setSpeakerChecked(next, id, true).state
        }
        routeState = next
        rememberSelectedSpeakers(next.selectedSpeakerIds)
        renderDevices()
        if (next.selectedSpeakerIds.isNotEmpty()) {
            startCastTo(next.selectedSpeakerIds)
        }
    }

    private fun buildAutoConnectInput(): AutoConnectLastSpeakersPolicy.EvaluationInput {
        val appMode = settingsStore.sourceMode != "silent"
        val requestedEngine = settingsStore.captureEngineMode
        val requestedShellAuth = settingsStore.shellAuthMethod
        val shizukuSnap = if (appMode &&
            requestedEngine == CaptureEngineMode.WIRELESS_DEBUG &&
            requestedShellAuth == ShellAuthMethod.SHIZUKU
        ) {
            ShizukuAuthClient.queryStatus(this)
        } else {
            null
        }
        val readiness = AutoConnectLastSpeakersPolicy.evaluateCaptureReadiness(
            sdkInt = Build.VERSION.SDK_INT,
            sourceMode = settingsStore.sourceMode,
            captureEngineMode = requestedEngine,
            captureScopeMode = settingsStore.captureScopeMode,
            shellAuthMethod = requestedShellAuth,
            hasPairedCertificate = PairingNotificationGuide.keyStore(this).isPaired(),
            keepLocalOutput = settingsStore.keepLocalOutput,
            shizukuBinderReady = shizukuSnap?.binderReady == true,
            shizukuPermissionGranted = shizukuSnap?.permissionGranted == true,
            selectedPackage = selectedPackage,
        )
        val castableDevicesExist = routeState.devices.any { it.isCastSink && it.castable }
        val restorable = CastRouteSelection.resolveRestorableSpeakerIds(routeState.devices, lastSelectedSpeakerIds)
        val isCastingOrConnecting = (CastService.running.get() && !stopRequested) ||
            castRequested ||
            pendingStart != null ||
            routeState.selectedSpeakerIds.isNotEmpty()
        return AutoConnectLastSpeakersPolicy.EvaluationInput(
            settingEnabled = settingsStore.autoConnectLastSpeakers,
            isPreviewOrAutomation = isUiPreviewMode(),
            isCastingOrConnecting = isCastingOrConnecting,
            restorableSpeakerIds = restorable,
            hasAnyCachedCastableDevices = castableDevicesExist,
            hasLastSelectedSpeakerIds = lastSelectedSpeakerIds.isNotEmpty(),
            hasValidAudioSource = readiness.hasValidAudioSource,
            requiresSystemPromptOrSetup = readiness.requiresSystemPromptOrSetup,
        )
    }

    private fun maybeAutoConnectLastSpeakers(afterFirstDiscovery: Boolean): Boolean {
        if (!::settingsStore.isInitialized || !::routeState.isInitialized) return false
        val input = buildAutoConnectInput()
        val decision = if (afterFirstDiscovery) {
            AutoConnectSessionGuard.evaluateAfterFirstDiscovery(input)
        } else {
            AutoConnectSessionGuard.evaluateOnSessionEntry(input)
        }
        return when (decision) {
            is AutoConnectLastSpeakersPolicy.Decision.AutoConnect -> {
                AppLog.i(
                    CastService.TAG,
                    "AUTO_CONNECT trigger=quick_panel afterDiscovery=$afterFirstDiscovery speakers=${decision.speakerIds.joinToString(",")}",
                )
                restoreLastUsedSpeakers(fromAutoConnect = true)
                true
            }
            AutoConnectLastSpeakersPolicy.Decision.DeferUntilFirstDiscovery,
            is AutoConnectLastSpeakersPolicy.Decision.Skip -> false
        }
    }

    private fun deviceRow(d: CastRouteSelection.Device, isLast: Boolean): View {
        val selected = d.selected
        val bgColor = when {
            selected && palette.isDark -> Color.argb(228, 238, 244, 251)
            selected -> Color.argb(235, 235, 243, 255)
            palette.isDark -> Color.argb(34, 255, 255, 255)
            else -> Color.argb(156, 255, 255, 255)
        }
        val borderColor = when {
            selected && palette.isDark -> Color.argb(240, 255, 255, 255)
            selected -> palette.accent
            palette.isDark -> Color.argb(40, 255, 255, 255)
            else -> Color.argb(26, 15, 23, 42)
        }
        val borderW = if (selected && !palette.isDark) dp(2).coerceAtLeast(2) else dp(1).coerceAtLeast(1)
        val titleColor = if (selected) palette.onSelectedPrimary else palette.textPrimary
        val subColor = if (selected) palette.onSelectedSecondary else palette.textSecondary
        val iconColor = when {
            selected && !palette.isDark -> palette.accent
            selected -> palette.onSelectedPrimary
            else -> palette.textSecondary
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = TAG_DEVICE_ROW_PREFIX + d.id
            background = UiComponents.rippleSurface(
                fillColor = bgColor,
                radiusPx = dpf(14f),
                rippleColor = if (selected) palette.rippleOnSelected else palette.ripple,
                strokeColor = borderColor,
                strokeWidthPx = borderW,
            )
            setPadding(dp(11), dp(7), dp(11), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = if (isLast) 0 else dp(6) }
            isClickable = true
            isFocusable = true
            setOnClickListener { onDeviceClicked(d) }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(
            ImageView(this).apply {
                setImageResource(
                    when (d.kind) {
                        Kind.THIS_DEVICE -> R.drawable.ic_ui_phone
                        Kind.SPEAKER -> R.drawable.ic_ui_speaker
                        Kind.TV -> R.drawable.ic_ui_tv
                    },
                )
                setColorFilter(iconColor)
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) }
            },
        )
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val displayName = if (d.kind == Kind.THIS_DEVICE) getString(R.string.main_this_device_name) else d.name
        val displayRoom = if (d.kind == Kind.THIS_DEVICE) "" else d.roomName.trim()
        textCol.addView(
            TextView(this).apply {
                text = formatDeviceTitle(displayName, displayRoom, subColor)
                setTextColor(titleColor)
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        val sub = TextView(this).apply {
            text = when {
                d.kind == Kind.THIS_DEVICE -> if (selected) {
                    getString(R.string.main_this_device_active_sub)
                } else {
                    getString(R.string.main_this_device_idle_sub)
                }
                !d.castable && d.detail.isNotBlank() -> d.detail
                else -> d.id
            }
            setTextColor(subColor)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(1), 0, 0)
        }
        if (d.isCastSink) speakerSubtitles[d.id] = sub
        textCol.addView(sub)
        row.addView(textCol)

        if (d.isCastSink) {
            val pillTextColor = if (selected) palette.selectedPillText else palette.textSecondary
            val value = TextView(this).apply {
                setTextColor(pillTextColor)
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
            }
            val spinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(pillTextColor)
                layoutParams = LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginEnd = dp(3) }
            }
            val unit = TextView(this).apply {
                text = "ms"
                setTextColor(pillTextColor)
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
            }
            val indicator = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiComponents.roundedDrawable(palette.selectedPillBg, dpf(999f))
                setPadding(dp(7), dp(2), dp(7), dp(2))
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
                addView(spinner)
                addView(unit)
                addView(value)
            }
            latencyIndicators[d.id] = LatencyIndicatorViews(indicator, value, spinner, unit)
            row.addView(indicator)
        }

        val protoBadge = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(8) }
        }
        ProtocolBadge.bindWithTint(protoBadge, d.protocol, subColor)
        row.addView(protoBadge)

        if (d.isCastSink) {
            row.addView(UiComponents.checkCircle(this, palette, selected = selected, enabled = d.castable))
        } else if (selected) {
            val dotSz = dp(8)
            row.addView(
                View(this).apply {
                    background = UiComponents.roundedDrawable(palette.accent, dotSz / 2f)
                    layoutParams = LinearLayout.LayoutParams(dotSz, dotSz)
                },
            )
        }
        box.addView(row)

        if (d.isCastSink && selected && d.castable) {
            val initialVol = speakerVolume[d.id] ?: masterVolume
            val policy = settingsStore.volumeGuardPolicy()
            val warning = VolumeSafetyGuard.isInHighVolumeZone(policy, initialVol)
            val volLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, 0)
            }
            val pctView = TextView(this).apply {
                text = "$initialVol%"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (warning) volumeWarningColor(onSelectedRow = true) else subColor)
                gravity = Gravity.END
                minWidth = dp(32)
            }
            val vol = UiComponents.styledVolumeSeekBar(
                context = this,
                activeColor = palette.accent,
                warningColor = volumeWarningColor(onSelectedRow = true),
                trackColor = palette.trackOnSelected,
                thumbFillColor = Color.WHITE,
                warning = warning,
            ).apply {
                max = 100
                progress = initialVol
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        applySpeakerVolumeVisual(d.id, p)
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {
                        draggingSpeakerVolume = true
                        draggingSpeakerIds.add(d.id)
                    }
                    override fun onStopTrackingTouch(s: SeekBar?) {
                        draggingSpeakerIds.remove(d.id)
                        draggingSpeakerVolume = draggingSpeakerIds.isNotEmpty()
                        handleSpeakerVolumeReleased(d.id, d.name, progress)
                        if (pendingDeviceListRender && !draggingSpeakerVolume) {
                            pendingDeviceListRender = false
                            renderDevices()
                        }
                    }
                })
            }
            speakerVolumeViews[d.id] = vol to pctView
            volLine.addView(vol)
            volLine.addView(pctView)
            box.addView(volLine)
        }
        return box
    }

    private fun onDeviceClicked(d: CastRouteSelection.Device) {
        if (suppressRoute) return
        val transition = when (d.kind) {
            Kind.THIS_DEVICE -> {
                val t = CastRouteSelection.selectThisDevice(routeState)
                if (t.effects.isEmpty() && (CastService.running.get() || castRequested)) {
                    CastRouteSelection.Transition(t.state, listOf(Effect.StopCastToThisDevice))
                } else {
                    t
                }
            }
            Kind.SPEAKER, Kind.TV -> CastRouteSelection.setSpeakerChecked(routeState, d.id, !d.selected)
        }
        routeState = transition.state
        if (transition.state.selectedSpeakerIds.isNotEmpty()) {
            rememberSelectedSpeakers(transition.state.selectedSpeakerIds)
        }
        renderDevices()
        applyEffects(transition.effects)
    }

    private fun applyEffects(effects: List<Effect>) {
        effects.forEach { e ->
            when (e) {
                is Effect.StopCastToThisDevice -> {
                    AutoConnectSessionGuard.onManualLocalPlaybackStop()
                    stopCast()
                    updateMasterMuteButtonVisual(masterVolume)
                }
                is Effect.StartCast -> {
                    AutoConnectSessionGuard.onUserStartedCast()
                    startCastTo(e.speakerIds)
                }
                is Effect.AddSpeaker -> {
                    stopRequested = false
                    if (CastService.running.get() || castRequested) {
                        val targetVol = speakerVolume[e.id] ?: masterVolume
                        val needsConfirm = VolumeSafetyGuard.isInHighVolumeZone(settingsStore.volumeGuardPolicy(), targetVol)
                        if (SharedMasterVolumeMuteState.onCastSpeakersActivated(
                                speakerIds = setOf(e.id),
                                currentMasterVolume = masterVolume,
                                currentSpeakerVolumes = speakerVolume,
                            )
                        ) {
                            lastSyncedVolumeRevision = SharedMasterVolumeMuteState.currentRevision()
                        }
                        updateMasterMuteButtonVisual(masterVolume)
                        CastService.primeConnectingReceivers(setOf(e.id))
                        SharedSpeakerVolumeSyncState.recordLocalCommand(e.id, targetVol)
                        startService(
                            Intent(this, CastService::class.java).setAction(CastService.ACTION_ADD)
                                .putExtra(CastService.EXTRA_IP, e.id)
                                .putExtra(CastService.EXTRA_VOLUME, targetVol)
                                .putExtra(CastService.EXTRA_VOLUME_CONFIRMED, needsConfirm),
                        )
                    } else if (pendingStart != null) {
                        pendingStart?.putExtra(CastService.EXTRA_IPS, routeState.selectedSpeakerIds.joinToString(","))
                    } else {
                        startCastTo(routeState.selectedSpeakerIds)
                    }
                }
                is Effect.RemoveSpeaker -> {
                    if (pendingStart != null && !CastService.running.get() && !castRequested) {
                        pendingStart?.putExtra(CastService.EXTRA_IPS, routeState.selectedSpeakerIds.joinToString(","))
                    } else {
                        CastService.primeRemovingReceiver(e.id)
                        startService(
                            Intent(this, CastService::class.java).setAction(CastService.ACTION_REMOVE)
                                .putExtra(CastService.EXTRA_IP, e.id),
                        )
                    }
                }
                is Effect.RejectNonCastable -> showAlert(getString(R.string.main_err_cannot_cast, e.reason))
            }
        }
    }

    private fun startCastTo(speakerIds: Set<String>) {
        if (speakerIds.isEmpty()) return
        stopRequested = false
        CastService.lastFailMessage = ""
        val appMode = settingsStore.sourceMode != "silent"
        val requestedShellAuth = settingsStore.shellAuthMethod
        val shizukuSnap = if (appMode &&
            settingsStore.captureEngineMode == CaptureEngineMode.WIRELESS_DEBUG &&
            requestedShellAuth == ShellAuthMethod.SHIZUKU
        ) {
            ShizukuAuthClient.queryStatus(this)
        } else {
            null
        }
        val validation = if (appMode) {
            CaptureEngineCapabilities.forSdkInt(Build.VERSION.SDK_INT).validate(
                requestedEngine = settingsStore.captureEngineMode,
                requestedScope = settingsStore.captureScopeMode,
                hasPairedCertificate = PairingNotificationGuide.keyStore(this).isPaired(),
                keepLocalOutput = settingsStore.keepLocalOutput,
                shellAuthMethod = requestedShellAuth,
                shizukuBinderReady = shizukuSnap?.binderReady == true,
                shizukuPermissionGranted = shizukuSnap?.permissionGranted == true,
            )
        } else {
            CaptureEngineCapabilities.ValidationResult.Allowed(
                effectiveEngine = CaptureEngineMode.STANDARD,
                effectiveScope = CaptureScopeMode.SINGLE_APP,
                usesTrueSingleAppMute = false,
                effectiveAuthMethod = requestedShellAuth,
            )
        }
        if (validation is CaptureEngineCapabilities.ValidationResult.Rejected) {
            val localizedReason = validation.message(this)
            showAlert(localizedReason)
            routeState = CastRouteSelection.selectThisDevice(routeState).state
            renderDevices()
            when (validation.code) {
                CaptureEngineCapabilities.RejectionCode.SHIZUKU_PERMISSION_REQUIRED -> {
                    if (!ShizukuAuthClient.requestPermission(ShizukuAuthClient.REQ_SHIZUKU_PERMISSION)) {
                        startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
                CaptureEngineCapabilities.RejectionCode.SHIZUKU_UNAVAILABLE -> {
                    startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                else -> {
                    startActivity(Intent(this, WirelessDebugGuideActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            return
        }
        val allowed = validation as CaptureEngineCapabilities.ValidationResult.Allowed
        val needsTargetApp = appMode && allowed.effectiveScope == CaptureScopeMode.SINGLE_APP
        if (needsTargetApp && selectedPackage.isBlank()) {
            showAlert(getString(R.string.main_err_select_app_first))
            routeState = CastRouteSelection.selectThisDevice(routeState).state
            renderDevices()
            openAppPicker()
            return
        }
        if (appMode &&
            allowed.effectiveEngine == CaptureEngineMode.STANDARD &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            showAlert(getString(R.string.main_err_record_audio_needed))
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_PERMS)
            routeState = CastRouteSelection.selectThisDevice(routeState).state
            renderDevices()
            return
        }

        val ips = speakerIds.joinToString(",")
        speakerIds.forEach { id ->
            if (id !in speakerVolume) speakerVolume[id] = masterVolume
        }
        if (SharedMasterVolumeMuteState.onCastSpeakersActivated(
                speakerIds = speakerIds,
                currentMasterVolume = masterVolume,
                currentSpeakerVolumes = speakerVolume,
            )
        ) {
            lastSyncedVolumeRevision = SharedMasterVolumeMuteState.currentRevision()
        }
        updateMasterMuteButtonVisual(masterVolume)
        val initialPremute = if (speakerIds.size == 1) {
            speakerVolume[speakerIds.first()] ?: masterVolume
        } else {
            masterVolume
        }
        val speakerVolumesJson = JSONObject().apply {
            speakerIds.forEach { id -> speakerVolume[id]?.let { put(id, it) } }
        }.toString()
        SharedSpeakerVolumeSyncState.recordLocalGroupCommand(
            speakerIds.associateWith { id -> speakerVolume[id] ?: masterVolume },
        )
        val base = Intent(this, CastService::class.java).setAction(CastService.ACTION_START)
            .putExtra(CastService.EXTRA_IPS, ips)
            .putExtra(CastService.EXTRA_DELAY, settingsStore.delayMs)
            .putExtra(CastService.EXTRA_PREMUTE, initialPremute)
            .putExtra(CastService.EXTRA_SPEAKER_VOLUMES, speakerVolumesJson)
            .putExtra(CastService.EXTRA_VOLUME_CONFIRMED, masterVolumeConfirmedHigh)
            .putExtra(CastService.EXTRA_REF, settingsStore.refFunction)
            .putExtra(CastService.EXTRA_AUTH, AuthModeResolve.coerceMode(settingsStore.authMode))
            .putExtra(
                CastService.EXTRA_LOCAL_MUTE_POLICY,
                if (settingsStore.keepLocalOutput) "keep_local" else "global_mute",
            )
            .putExtra(CastService.EXTRA_CAPTURE_ENGINE, allowed.effectiveEngine.id)
            .putExtra(CastService.EXTRA_CAPTURE_SCOPE, allowed.effectiveScope.id)
            .putExtra(CastService.EXTRA_SHELL_AUTH_METHOD, allowed.effectiveAuthMethod.id)

        if (appMode && allowed.effectiveEngine == CaptureEngineMode.WIRELESS_DEBUG) {
            castRequested = true
            CastService.primeConnectingReceivers(speakerIds)
            val svcIntent = base.putExtra(CastService.EXTRA_SOURCE, "app")
            if (needsTargetApp) {
                svcIntent
                    .putExtra(CastService.EXTRA_TARGET_PACKAGE, selectedPackage)
                    .putExtra(CastService.EXTRA_TARGET_LABEL, selectedLabel)
                    .putExtra(CastService.EXTRA_TARGET_CERT, selectedCert)
            }
            startForegroundService(svcIntent)
            renderDevices()
        } else if (appMode) {
            val grantSession = UUID.randomUUID().toString()
            pendingStart = base
                .putExtra(CastService.EXTRA_SOURCE, "app")
                .putExtra(CastService.EXTRA_TARGET_PACKAGE, selectedPackage)
                .putExtra(CastService.EXTRA_TARGET_LABEL, selectedLabel)
                .putExtra(CastService.EXTRA_TARGET_CERT, selectedCert)
                .putExtra(CastService.EXTRA_GRANT_SESSION, grantSession)
            startActivityForResult(
                getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(),
                REQ_PROJECTION,
            )
        } else {
            castRequested = true
            CastService.primeConnectingReceivers(speakerIds)
            startForegroundService(base.putExtra(CastService.EXTRA_SOURCE, "silent"))
            renderDevices()
        }
    }

    internal fun refreshSilenceRecoveryBannerUi() {
        val isCasting = CastService.running.get() && !stopRequested
        silenceRecoveryBanner?.render(isCasting = isCasting, state = CastService.silenceRecoveryState)
    }

    private fun clearAlertBanner() {
        main.removeCallbacks(clearAlertRunnable)
        if (::alertBanner.isInitialized) {
            alertBanner.visibility = View.GONE
        }
    }

    private fun retrySpeakersAfterModeChange(speakerIds: Set<String>) {
        var next = routeState
        speakerIds.forEach { ip ->
            next = CastRouteSelection.setSpeakerChecked(next, ip, true).state
        }
        routeState = next
        rememberSelectedSpeakers(next.selectedSpeakerIds)
        renderDevices()
        startCastTo(speakerIds)
    }

    private fun handleSilenceSwitchToCompatibilityMode() {
        val targetSpeakers = CastService.activeReceiverIps().ifEmpty { routeState.selectedSpeakerIds }
        settingsStore.captureEngineMode = CaptureEngineMode.STANDARD
        AppLog.i(CastService.TAG, "SILENCE_RECOVERY action=user_switch_compat source=quick_panel speakers=${targetSpeakers.size}")
        CastService.silenceRecoveryState = SilenceRecoverySnapshot()
        stopCast(skipPostDisconnectPause = true)
        stopRequested = false
        renderAudioSourceSection()
        refreshSilenceRecoveryBannerUi()
        if (targetSpeakers.isNotEmpty()) {
            clearAlertBanner()
            val needRecordPerm = settingsStore.sourceMode != "silent" &&
                selectedPackage.isNotBlank() &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            pendingCompatFallbackSpeakers = if (needRecordPerm) targetSpeakers else null
            retrySpeakersAfterModeChange(targetSpeakers)
            if (!::alertBanner.isInitialized || alertBanner.visibility != View.VISIBLE) {
                showAlert(getString(R.string.silence_recovery_toast_switched_compat), isInfo = true)
            }
        } else {
            pendingCompatFallbackSpeakers = null
            showAlert(getString(R.string.main_status_switched_standard), isInfo = true)
        }
    }

    private fun handleSilenceDisableLocalMute() {
        settingsStore.keepLocalOutput = true
        AppLog.i(CastService.TAG, "SILENCE_RECOVERY action=user_disable_local_mute source=quick_panel")
        CastService.silenceRecoveryState = SilenceRecoverySnapshot()
        refreshSilenceRecoveryBannerUi()
        startService(Intent(this, CastService::class.java).setAction(CastService.ACTION_DISABLE_LOCAL_MUTE))
        showAlert(getString(R.string.silence_recovery_toast_local_mute_disabled), isInfo = true)
    }

    private fun handleSilenceReconnectCast() {
        val targetSpeakers = CastService.activeReceiverIps().ifEmpty { routeState.selectedSpeakerIds }
        AppLog.i(CastService.TAG, "SILENCE_RECOVERY action=user_reconnect source=quick_panel speakers=${targetSpeakers.size}")
        CastService.silenceRecoveryState = SilenceRecoverySnapshot()
        stopCast(skipPostDisconnectPause = true)
        stopRequested = false
        refreshSilenceRecoveryBannerUi()
        if (targetSpeakers.isNotEmpty()) {
            clearAlertBanner()
            retrySpeakersAfterModeChange(targetSpeakers)
            if (!::alertBanner.isInitialized || alertBanner.visibility != View.VISIBLE) {
                showAlert(getString(R.string.silence_recovery_toast_reconnecting), isInfo = true)
            }
        }
    }

    private fun stopCast(skipPostDisconnectPause: Boolean = false) {
        castRequested = false
        stopRequested = true
        pendingStart = null
        startService(
            Intent(this, CastService::class.java)
                .setAction(CastService.ACTION_STOP)
                .putExtra(CastService.EXTRA_STOP_SOURCE, CastService.STOP_SOURCE_QUICK_PANEL)
                .apply {
                    if (skipPostDisconnectPause) {
                        putExtra(CastService.EXTRA_SKIP_POST_DISCONNECT_PAUSE, true)
                    }
                },
        )
        QuickSettingsTileCompat.requestListeningState(this)
    }

    private fun rememberSelectedSpeakers(selectedIds: Set<String>) {
        if (selectedIds.isEmpty()) return
        val ordered = buildList {
            lastSelectedSpeakerIds.forEach { id -> if (id in selectedIds && id !in this) add(id) }
            routeState.devices.forEach { d -> if (d.id in selectedIds && d.id !in this) add(d.id) }
            selectedIds.forEach { id -> if (id !in this) add(id) }
        }
        if (ordered != lastSelectedSpeakerIds) {
            lastSelectedSpeakerIds = ordered
            deviceStore.saveLastSelectedSpeakerIds(ordered)
        }
    }

    private fun resolveLocalIp(): LocalLanIpResolver.ResolvedIp =
        LocalLanIpResolver.resolve(applicationContext)

    private fun discover(forceRefreshNames: Boolean) {
        if (discoverInFlight) return
        discoverInFlight = true
        startRefreshSpinner()
        val cachedJson = deviceStore.loadRawJson()
        Thread {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wm.createMulticastLock("miplay-mdns").apply { setReferenceCounted(false); acquire() }
            val resolvedIp = resolveLocalIp()
            val r = try {
                NativeBridge.discoverJsonEx(resolvedIp.ip, 3000, cachedJson, forceRefreshNames)
            } finally {
                lock.release()
            }
            AppLog.i(
                CastService.TAG,
                "QuickCast discoverJsonEx(force=$forceRefreshNames, local_ip=${resolvedIp.ip}/${resolvedIp.source}): $r",
            )
            main.post {
                discoverInFlight = false
                stopRefreshSpinner()
                if (isFinishing || isDestroyed) return@post
                val parsed = CastRouteSelection.parseDiscoverJsonResult(r)
                if (parsed == null || parsed.error != null) {
                    if (!CastService.running.get() || stopRequested) {
                        showAlert(getString(R.string.main_err_discover_failed))
                    }
                    return@post
                }
                deviceStore.saveDevices(parsed.cacheable)
                var next = CastRouteSelection.mergeDiscovered(routeState, parsed.merged)
                next = next.copy(
                    devices = CastRouteSelection.prioritizeDevices(next.devices, lastSelectedSpeakerIds),
                )
                if (CastService.running.get() && !stopRequested) {
                    val activeIps = CastService.activeReceiverIps()
                    if (activeIps.isNotEmpty()) {
                        next = CastRouteSelection.syncActiveSpeakers(next, activeIps)
                    }
                }
                routeState = next
                renderDevices()
                maybeAutoConnectLastSpeakers(afterFirstDiscovery = true)
            }
        }.start()
    }

    private fun startRefreshSpinner() {
        stopRefreshSpinner()
        refreshSpinnerAnim = ObjectAnimator.ofFloat(refreshBtn, View.ROTATION, 0f, 360f).apply {
            duration = 800L
            repeatCount = ObjectAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun stopRefreshSpinner() {
        refreshSpinnerAnim?.cancel()
        refreshSpinnerAnim = null
        if (::refreshBtn.isInitialized) refreshBtn.rotation = 0f
    }

    private fun volumeWarningColor(onSelectedRow: Boolean): Int =
        if (onSelectedRow) Color.rgb(217, 119, 6) else palette.statusWarning

    private fun applyMasterVolumeVisual(level: Int) {
        val v = level.coerceIn(0, 100)
        val policy = settingsStore.volumeGuardPolicy()
        val warning = VolumeSafetyGuard.isInHighVolumeZone(policy, v)
        volumePctView.text = "$v%"
        volumePctView.setTextColor(if (warning) volumeWarningColor(onSelectedRow = false) else palette.textSecondary)
        volumeBar.updateGuardVisual(warning = warning)
        updateMasterMuteButtonVisual(v)
    }

    private fun updateMasterMuteButtonVisual(displayMasterVolume: Int = masterVolume) {
        if (!::masterMuteBtn.isInitialized || !::masterMuteIcon.isInitialized) return
        val selectedIds = if (::routeState.isInitialized) routeState.selectedSpeakerIds else emptySet()
        val muted = SharedMasterVolumeMuteState.isEffectivelyMuted(
            currentMasterVolume = displayMasterVolume,
            selectedSpeakerIds = selectedIds,
            currentSpeakerVolumes = speakerVolume,
        )
        masterMuteIcon.setImageResource(
            if (muted) R.drawable.ic_ui_volume_muted else R.drawable.ic_ui_volume,
        )
        masterMuteIcon.setColorFilter(if (muted) palette.accentBright else palette.textSecondary)
        masterMuteBtn.contentDescription = getString(
            if (muted) R.string.volume_unmute_cd else R.string.volume_mute_cd,
        )
    }

    private fun syncSharedVolumeMuteState() {
        val synced = SharedMasterVolumeMuteState.snapshot()
        if (synced.revision == lastSyncedVolumeRevision) return
        lastSyncedVolumeRevision = synced.revision
        synced.masterVolume?.let { masterVolume = it }
        synced.speakerVolumes.forEach { (id, v) -> speakerVolume[id] = v }
        if (::volumeBar.isInitialized) {
            volumeBar.progress = masterVolume
            applyMasterVolumeVisual(masterVolume)
        }
        speakerVolumeViews.forEach { (id, pair) ->
            val v = speakerVolume[id] ?: masterVolume
            pair.first.progress = v
            applySpeakerVolumeVisual(id, v)
        }
    }

    private fun handleMasterMuteToggle() {
        val policy = settingsStore.volumeGuardPolicy()
        val action = SharedMasterVolumeMuteState.toggle(
            currentMasterVolume = masterVolume,
            selectedSpeakerIds = routeState.selectedSpeakerIds,
            currentSpeakerVolumes = speakerVolume,
            policy = policy,
        )
        when (action) {
            is MasterVolumeMuteController.ToggleAction.ApplyMute -> {
                applyMuteVolumes(
                    targetMaster = action.targetMasterVolume,
                    targetSpeakers = action.targetSpeakerVolumes,
                    confirmed = false,
                    sendGroupZero = true,
                )
            }
            is MasterVolumeMuteController.ToggleAction.ApplyUnmute -> {
                applyMuteVolumes(
                    targetMaster = action.targetMasterVolume,
                    targetSpeakers = action.targetSpeakerVolumes,
                    confirmed = action.confirmedHighVolume,
                    sendGroupZero = false,
                )
            }
            is MasterVolumeMuteController.ToggleAction.RequireConfirmUnmute -> {
                showVolumeConfirmDialog(
                    speakerName = null,
                    currentVolume = action.currentMasterVolume,
                    targetVolume = action.confirmDisplayTargetVolume,
                    safeLimit = action.safeLimit,
                ) {
                    val confirmedAction = SharedMasterVolumeMuteState.confirmUnmute(action)
                    applyMuteVolumes(
                        targetMaster = confirmedAction.targetMasterVolume,
                        targetSpeakers = confirmedAction.targetSpeakerVolumes,
                        confirmed = confirmedAction.confirmedHighVolume,
                        sendGroupZero = false,
                    )
                }
            }
        }
    }

    private fun applyMuteVolumes(
        targetMaster: Int,
        targetSpeakers: Map<String, Int>,
        confirmed: Boolean,
        sendGroupZero: Boolean,
    ) {
        val clampedMaster = targetMaster.coerceIn(0, 100)
        val policy = settingsStore.volumeGuardPolicy()
        masterVolume = clampedMaster
        lastSyncedVolumeRevision = SharedMasterVolumeMuteState.currentRevision()
        if (!BuildConfig.IS_ACCEPTANCE) {
            settingsStore.saveMasterVolume(clampedMaster)
        }
        val anyHigh = VolumeSafetyGuard.isInHighVolumeZone(policy, clampedMaster) ||
            targetSpeakers.values.any { VolumeSafetyGuard.isInHighVolumeZone(policy, it) }
        masterVolumeConfirmedHigh = when {
            !anyHigh -> false
            confirmed -> true
            else -> masterVolumeConfirmedHigh
        }
        volumeBar.progress = clampedMaster
        targetSpeakers.forEach { (id, vol) ->
            val v = vol.coerceIn(0, 100)
            speakerVolume[id] = v
            speakerVolumeViews[id]?.first?.progress = v
            applySpeakerVolumeVisual(id, v)
        }
        applyMasterVolumeVisual(clampedMaster)
        if (!BuildConfig.IS_ACCEPTANCE && targetSpeakers.isNotEmpty()) {
            settingsStore.saveSpeakerVolumes(speakerVolume)
        }
        if (CastService.running.get() || castRequested) {
            if (sendGroupZero || targetSpeakers.isEmpty()) {
                SharedSpeakerVolumeSyncState.recordLocalGroupCommand(
                    routeState.selectedSpeakerIds.associateWith { clampedMaster },
                )
                startService(
                    Intent(this, CastService::class.java).setAction(CastService.ACTION_VOLUME)
                        .putExtra(CastService.EXTRA_VOLUME, clampedMaster)
                        .putExtra(CastService.EXTRA_VOLUME_CONFIRMED, confirmed),
                )
            } else {
                SharedSpeakerVolumeSyncState.recordLocalGroupCommand(targetSpeakers)
                targetSpeakers.forEach { (id, vol) ->
                    startService(
                        Intent(this, CastService::class.java).setAction(CastService.ACTION_VOLUME)
                            .putExtra(CastService.EXTRA_IP, id)
                            .putExtra(CastService.EXTRA_VOLUME, vol.coerceIn(0, 100))
                            .putExtra(CastService.EXTRA_VOLUME_CONFIRMED, confirmed),
                    )
                }
            }
            QuickSettingsTileCompat.requestListeningState(this)
        }
    }

    private fun applySpeakerVolumeVisual(deviceId: String, level: Int) {
        val v = level.coerceIn(0, 100)
        val pair = speakerVolumeViews[deviceId] ?: return
        val policy = settingsStore.volumeGuardPolicy()
        val warning = VolumeSafetyGuard.isInHighVolumeZone(policy, v)
        pair.second.text = "$v%"
        pair.second.setTextColor(if (warning) volumeWarningColor(onSelectedRow = true) else palette.onSelectedSecondary)
        pair.first.updateGuardVisual(warning = warning)
    }

    private fun revertMasterVolumeVisuals() {
        volumeBar.progress = masterVolume
        applyMasterVolumeVisual(masterVolume)
        routeState.selectedSpeakerIds.forEach { id ->
            val prev = speakerVolume[id] ?: masterVolume
            speakerVolumeViews[id]?.first?.progress = prev
            applySpeakerVolumeVisual(id, prev)
        }
    }

    private fun revertSpeakerVolumeVisual(deviceId: String) {
        val prev = speakerVolume[deviceId] ?: masterVolume
        speakerVolumeViews[deviceId]?.first?.progress = prev
        applySpeakerVolumeVisual(deviceId, prev)
    }

    private fun commitMasterVolume(target: Int, confirmed: Boolean) {
        val clamped = target.coerceIn(0, 100)
        val policy = settingsStore.volumeGuardPolicy()
        masterVolume = clamped
        if (!BuildConfig.IS_ACCEPTANCE) {
            settingsStore.saveMasterVolume(clamped)
        }
        masterVolumeConfirmedHigh = when {
            !VolumeSafetyGuard.isInHighVolumeZone(policy, clamped) -> false
            confirmed -> true
            else -> masterVolumeConfirmedHigh
        }
        volumeBar.progress = clamped
        applyMasterVolumeVisual(clamped)
        val updatedSelected = linkedMapOf<String, Int>()
        routeState.selectedSpeakerIds.forEach { id ->
            speakerVolume[id] = clamped
            updatedSelected[id] = clamped
            speakerVolumeViews[id]?.first?.progress = clamped
            applySpeakerVolumeVisual(id, clamped)
        }
        SharedMasterVolumeMuteState.recordMasterVolumeCommit(clamped, updatedSelected)
        lastSyncedVolumeRevision = SharedMasterVolumeMuteState.currentRevision()
        updateMasterMuteButtonVisual(clamped)
        if (!BuildConfig.IS_ACCEPTANCE && routeState.selectedSpeakerIds.isNotEmpty()) {
            settingsStore.saveSpeakerVolumes(speakerVolume)
        }
        if (CastService.running.get() || castRequested) {
            SharedSpeakerVolumeSyncState.recordLocalGroupCommand(
                routeState.selectedSpeakerIds.associateWith { clamped },
            )
            startService(
                Intent(this, CastService::class.java).setAction(CastService.ACTION_VOLUME)
                    .putExtra(CastService.EXTRA_VOLUME, clamped)
                    .putExtra(CastService.EXTRA_VOLUME_CONFIRMED, confirmed),
            )
            QuickSettingsTileCompat.requestListeningState(this)
        }
    }

    private fun commitSpeakerVolume(deviceId: String, target: Int, confirmed: Boolean) {
        val clamped = target.coerceIn(0, 100)
        speakerVolume[deviceId] = clamped
        SharedMasterVolumeMuteState.recordSpeakerVolumeCommit(deviceId, clamped)
        lastSyncedVolumeRevision = SharedMasterVolumeMuteState.currentRevision()
        if (!BuildConfig.IS_ACCEPTANCE) {
            settingsStore.saveSpeakerVolume(deviceId, clamped)
        }
        speakerVolumeViews[deviceId]?.first?.progress = clamped
        applySpeakerVolumeVisual(deviceId, clamped)
        updateMasterMuteButtonVisual(masterVolume)
        if (CastService.running.get() || castRequested) {
            SharedSpeakerVolumeSyncState.recordLocalCommand(deviceId, clamped)
            startService(
                Intent(this, CastService::class.java).setAction(CastService.ACTION_VOLUME)
                    .putExtra(CastService.EXTRA_IP, deviceId)
                    .putExtra(CastService.EXTRA_VOLUME, clamped)
                    .putExtra(CastService.EXTRA_VOLUME_CONFIRMED, confirmed),
            )
            QuickSettingsTileCompat.requestListeningState(this)
        }
    }

    private fun handleMasterVolumeReleased(target: Int) {
        val policy = settingsStore.volumeGuardPolicy()
        val selectedCurrents = routeState.selectedSpeakerIds.map { id -> speakerVolume[id] ?: masterVolume }
        when (val decision = VolumeSafetyGuard.evaluateGroup(policy, masterVolume, selectedCurrents, target)) {
            is VolumeSafetyGuard.Decision.Allow -> commitMasterVolume(decision.volume, confirmed = false)
            is VolumeSafetyGuard.Decision.RequireConfirm -> {
                revertMasterVolumeVisuals()
                showVolumeConfirmDialog(
                    speakerName = null,
                    currentVolume = decision.currentVolume,
                    targetVolume = decision.targetVolume,
                    safeLimit = decision.safeLimit,
                ) {
                    commitMasterVolume(decision.targetVolume, confirmed = true)
                }
            }
        }
    }

    private fun handleSpeakerVolumeReleased(deviceId: String, deviceName: String, target: Int) {
        val policy = settingsStore.volumeGuardPolicy()
        val current = speakerVolume[deviceId] ?: masterVolume
        when (val decision = VolumeSafetyGuard.evaluateSingle(policy, current, target)) {
            is VolumeSafetyGuard.Decision.Allow -> commitSpeakerVolume(deviceId, decision.volume, confirmed = false)
            is VolumeSafetyGuard.Decision.RequireConfirm -> {
                revertSpeakerVolumeVisual(deviceId)
                showVolumeConfirmDialog(
                    speakerName = deviceName,
                    currentVolume = decision.currentVolume,
                    targetVolume = decision.targetVolume,
                    safeLimit = decision.safeLimit,
                ) {
                    commitSpeakerVolume(deviceId, decision.targetVolume, confirmed = true)
                }
            }
        }
    }

    private fun showVolumeConfirmDialog(
        speakerName: String?,
        currentVolume: Int,
        targetVolume: Int,
        safeLimit: Int,
        onConfirm: () -> Unit,
    ) {
        if (isFinishing || isDestroyed) return
        runCatching { volumeConfirmDialog?.dismiss() }
        val msg = if (speakerName.isNullOrBlank()) {
            getString(R.string.volume_guard_msg_master, currentVolume, targetVolume)
        } else {
            getString(R.string.volume_guard_msg_speaker, speakerName, currentVolume, targetVolume)
        }
        volumeConfirmDialog = UiComponents.showStyleBDialog(
            activity = this,
            palette = palette,
            title = getString(R.string.volume_guard_title, safeLimit),
            message = msg,
            primaryLabel = getString(R.string.volume_guard_keep, currentVolume),
            onPrimary = {},
            secondaryLabel = getString(R.string.volume_guard_confirm, targetVolume),
            onSecondary = onConfirm,
            onDismissed = { volumeConfirmDialog = null },
        )
    }

    private fun syncExternalSpeakerVolumesFromStats(
        stats: JSONObject?,
        nowMs: Long = SharedSpeakerVolumeSyncState.nowMs(),
    ): Boolean {
        if (!::routeState.isInitialized) return false
        val isCasting = (CastService.running.get() && !stopRequested) || castRequested
        val result = SharedSpeakerVolumeSyncState.reconcile(
            isCasting = isCasting,
            selectedSpeakerIds = routeState.selectedSpeakerIds,
            stats = stats,
            currentMasterVolume = masterVolume,
            currentSpeakerVolumes = speakerVolume,
            isDraggingMaster = draggingMasterVolume || volumeKeyController.isAdjusting(),
            draggingSpeakerIds = draggingSpeakerIds,
            isVolumeConfirmPending = volumeConfirmDialog?.isShowing == true,
            nowMs = nowMs,
        )
        if (!result.hasChanges) return false

        val policy = settingsStore.volumeGuardPolicy()
        result.updatedSpeakerVolumes.forEach { (id, vol) ->
            speakerVolume[id] = vol
            speakerVolumeViews[id]?.first?.progress = vol
            applySpeakerVolumeVisual(id, vol)
        }
        result.newMasterVolume?.let { nextMaster ->
            masterVolume = nextMaster
            if (!VolumeSafetyGuard.isInHighVolumeZone(policy, nextMaster)) {
                masterVolumeConfirmedHigh = false
            }
            if (::volumeBar.isInitialized) {
                volumeBar.progress = nextMaster
            }
            applyMasterVolumeVisual(nextMaster)
        }
        SharedMasterVolumeMuteState.recordExternalVolumeSync(
            masterVolume = result.newMasterVolume,
            updatedSpeakerVolumes = result.updatedSpeakerVolumes,
        )
        lastSyncedVolumeRevision = SharedMasterVolumeMuteState.currentRevision()
        updateMasterMuteButtonVisual(masterVolume)
        if (!BuildConfig.IS_ACCEPTANCE) {
            result.newMasterVolume?.let { settingsStore.saveMasterVolume(it) }
            if (result.updatedSpeakerVolumes.isNotEmpty()) {
                settingsStore.saveSpeakerVolumes(speakerVolume)
            }
        }
        return true
    }

    internal fun syncExternalSpeakerVolumesForTest(
        statsJson: String,
        nowMs: Long = SharedSpeakerVolumeSyncState.nowMs(),
    ): Boolean = syncExternalSpeakerVolumesFromStats(
        stats = runCatching { JSONObject(statsJson) }.getOrNull(),
        nowMs = nowMs,
    )

    internal fun setVolumeDraggingForTest(master: Boolean = false, speakerIds: Set<String> = emptySet()) {
        draggingMasterVolume = master
        draggingSpeakerIds.clear()
        draggingSpeakerIds.addAll(speakerIds)
        draggingSpeakerVolume = draggingSpeakerIds.isNotEmpty()
    }

    private fun updateLatencyAndSubtitleIndicators(stats: JSONObject?) {
        val failed = CastService.lastFailMessage.isNotBlank()
        val isCasting = (CastService.running.get() && !stopRequested) || castRequested
        val receivers = stats?.optJSONArray("receivers")
        latencyIndicators.forEach { (deviceId, views) ->
            val device = routeState.devices.firstOrNull { it.id == deviceId }
            val selected = device?.selected == true
            val receiverObj = if (receivers != null) {
                (0 until receivers.length())
                    .mapNotNull(receivers::optJSONObject)
                    .firstOrNull { it.optString("ip") == deviceId }
            } else {
                null
            }
            val uiState = receiverObj?.optString("ui_state", "").orEmpty().lowercase()
            val externalTakeover = receiverObj?.optBoolean("external_takeover", false) == true ||
                receiverObj?.optString("phase", "").equals("taken_over", ignoreCase = true)
            speakerSubtitles[deviceId]?.let { sub ->
                if (device != null && device.castable) {
                    sub.text = when {
                        !selected || !isCasting -> device.id
                        externalTakeover -> getString(R.string.main_device_taken_over, device.id)
                        uiState == "reconnecting" -> getString(R.string.main_device_reconnecting, device.id)
                        uiState == "error" -> getString(R.string.main_device_error, device.id)
                        uiState == "streaming" -> getString(R.string.main_device_streaming, device.id)
                        else -> getString(R.string.main_device_connecting, device.id)
                    }
                }
            }
            when (
                val indicator = LatencyDisplay.receiverIndicator(
                    stats = stats,
                    deviceId = deviceId,
                    selected = selected,
                    casting = isCasting,
                    failed = failed,
                )
            ) {
                LatencyDisplay.ReceiverIndicator.Hidden -> views.container.visibility = View.GONE
                LatencyDisplay.ReceiverIndicator.Loading -> {
                    views.container.visibility = View.VISIBLE
                    views.spinner.visibility = View.VISIBLE
                    views.unit.visibility = View.VISIBLE
                    views.value.text = ""
                }
                is LatencyDisplay.ReceiverIndicator.Value -> {
                    views.container.visibility = View.VISIBLE
                    views.spinner.visibility = View.GONE
                    views.unit.visibility = View.GONE
                    views.value.text = LatencyDisplay.formatReceiverValue(indicator.milliseconds)
                }
            }
        }
    }

    private fun showAlert(msg: String, isInfo: Boolean = false) {
        if (!::alertBanner.isInitialized || msg.isBlank()) return
        alertText.text = msg
        alertText.setTextColor(if (isInfo) palette.textPrimary else palette.statusWarning)
        alertBanner.visibility = View.VISIBLE
        main.removeCallbacks(clearAlertRunnable)
        main.postDelayed(clearAlertRunnable, ALERT_DURATION_MS)
    }

    private fun formatDeviceTitle(name: String, room: String, roomColor: Int): CharSequence {
        val sb = SpannableStringBuilder(name)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (room.isNotBlank()) {
            val sepStart = sb.length
            sb.append(" · ").append(room)
            sb.setSpan(ForegroundColorSpan(roomColor), sepStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(11.5f / 13f), sepStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    internal fun currentMasterVolumeForTest(): Int = masterVolume

    internal fun currentSpeakerVolumeForTest(deviceId: String): Int? = speakerVolume[deviceId]

    internal fun triggerMasterMuteToggleForTest(): Dialog? {
        handleMasterMuteToggle()
        return volumeConfirmDialog?.takeIf { it.isShowing }
    }

    internal fun isMasterMutedVisualForTest(): Boolean =
        SharedMasterVolumeMuteState.isEffectivelyMuted(
            currentMasterVolume = masterVolume,
            selectedSpeakerIds = if (::routeState.isInitialized) routeState.selectedSpeakerIds else emptySet(),
            currentSpeakerVolumes = speakerVolume,
        )

    internal fun triggerAutoConnectCheckForTest(afterFirstDiscovery: Boolean = false): Boolean =
        maybeAutoConnectLastSpeakers(afterFirstDiscovery = afterFirstDiscovery)

    internal fun applyUiPreviewStateForTest(
        isDark: Boolean,
        previewNowPlaying: NowPlayingInfo,
        previewDevices: List<CastRouteSelection.Device>,
        previewSelectedSpeakerIds: Set<String>,
        previewSelectedPackage: String,
        previewSelectedLabel: String,
        previewMasterVolume: Int,
        previewSpeakerVolumes: Map<String, Int>,
        previewCasting: Boolean,
        previewStats: JSONObject?,
        previewLaunchableApps: List<LaunchableApp> = emptyList(),
        previewFavoriteSources: List<FavoriteAudioSource>? = null,
        previewAutoDetected: Boolean = false,
    ) {
        palette = UiPalette.forMode(isDark)
        nowPlaying = previewNowPlaying
        nowPlayingUpdatedAtMs = System.currentTimeMillis()
        cachedLaunchableApps = previewLaunchableApps
        if (previewFavoriteSources != null) {
            targetStore.saveFavoriteSources(previewFavoriteSources)
            favoriteSources = previewFavoriteSources
        } else {
            favoriteSources = emptyList()
        }
        selectedPackage = previewSelectedPackage
        selectedLabel = previewSelectedLabel
        currentSelectionAutoDetected = previewAutoDetected
        masterVolume = previewMasterVolume.coerceIn(0, 100)
        speakerVolume.clear()
        speakerVolume.putAll(previewSpeakerVolumes)
        castRequested = false
        stopRequested = false
        routeState = CastRouteSelection.syncActiveSpeakers(
            CastRouteSelection.initial(previewDevices),
            previewSelectedSpeakerIds,
        )
        CastService.running.set(previewCasting)
        CastService.lastFailMessage = ""
        CastService.lastStats = previewStats?.toString().orEmpty()
        CastService.silenceRecoveryState = SilenceRecoverySnapshot()
        buildUi()
        volumeBar.progress = masterVolume
        applyMasterVolumeVisual(masterVolume)
        bindNowPlaying()
        renderAudioSourceSection()
        renderDevices()
        updateLatencyAndSubtitleIndicators(previewStats)
    }
}
