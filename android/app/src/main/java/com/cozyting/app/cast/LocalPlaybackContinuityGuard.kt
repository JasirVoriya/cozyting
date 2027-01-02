package com.cozyting.app.cast

import android.content.Context
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.cozyting.app.CastService
import com.cozyting.app.diag.AppLog
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 切回本机 / 蓝牙耳机继续播放后的有界连续性保护器（应用级生命周期，绝不持有 `Service` 引用）。
 *
 * 仅在以下条件全部满足时启用：
 * 1. 本次停投策略明确意在继续本机播放（`MANUAL + RESUME_LOCAL` 或 `BLUETOOTH_AUTOSWITCH`）；
 * 2. 具备通知使用权，且停投前 `NowPlayingTracker` 已确认目标音源处于播放态；
 * 3. 停投后短窗口（默认 2500ms）内投送未重新启动，且目标音源意外跌落至 `PAUSED` / `STOPPED`。
 *
 * 触发时至多下发一次显式 `PLAY` 指令（经 [NowPlayingTracker.playPausedSession]，绝不触发 `playPause` 翻转），
 * 并在窗口结束、恢复播放、新投送启动或显式取消时立即停止监听并释放回调，杜绝内存/回调泄漏。
 */
internal class LocalPlaybackContinuityGuard(
    private val isCastRunning: () -> Boolean,
    private val monitorWindowMs: Long = DEFAULT_MONITOR_WINDOW_MS,
    private val minDispatchDelayMs: Long = DEFAULT_MIN_DISPATCH_DELAY_MS,
    private val postPlayGraceMs: Long = DEFAULT_POST_PLAY_GRACE_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val trackerFactory: (
        Context,
        (List<ActiveMediaSessionSelector.SessionSnapshot>) -> Unit,
    ) -> NowPlayingTracker = { appCtx, onSessionsChanged ->
        NowPlayingTracker(
            context = appCtx,
            onUpdate = {},
            onSessionsChanged = onSessionsChanged,
            publishMetadata = false,
            ignoreSameStateProgressUpdates = true,
        )
    },
    private val onOpsEvent: (Context, String) -> Unit = { appCtx, line ->
        AppLog.i(TAG, line)
        val opsFile = runCatching { File(appCtx.filesDir, "cast_ops.log") }.getOrNull()
        CastService.recordOperationEvent(line, opsFile)
    },
) {
    private val main: Handler by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Handler(Looper.getMainLooper())
    }
    private val generation = AtomicLong(0L)

    @Volatile private var activeAppContext: Context? = null
    @Volatile private var activeTargetPackage: String? = null
    private var activeTargetTokenKey: String = ""
    private var activeTrigger: String = ""
    private var armedAtMs: Long = 0L
    @Volatile private var playDispatched: Boolean = false
    @Volatile private var tracker: NowPlayingTracker? = null
    private var windowTimeoutRunnable: Runnable? = null
    private var deferredCheckRunnable: Runnable? = null
    private var postPlayCleanupRunnable: Runnable? = null

    fun arm(
        context: Context,
        targetPackage: String,
        targetTokenKey: String = "",
        trigger: String = "",
    ) {
        val pkg = targetPackage.trim()
        if (pkg.isEmpty()) return
        val appCtx = context.applicationContext ?: context
        val myGen = generation.incrementAndGet()
        val startTask = Runnable {
            startMonitoringOnMain(
                myGen = myGen,
                appCtx = appCtx,
                targetPackage = pkg,
                targetTokenKey = targetTokenKey,
                trigger = trigger,
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startTask.run()
        } else {
            main.post(startTask)
        }
    }

    fun cancel(reason: String) {
        val cancelGen = generation.incrementAndGet()
        if (activeTargetPackage == null && tracker == null) return
        val stopTask = Runnable {
            if (generation.get() != cancelGen) return@Runnable
            teardownOnMain(reason)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            teardownOnMain(reason)
        } else {
            main.post(stopTask)
        }
    }

    internal fun isMonitoringForTest(): Boolean =
        activeTargetPackage != null || tracker != null

    internal fun hasDispatchedPlayForTest(): Boolean = playDispatched

    private fun startMonitoringOnMain(
        myGen: Long,
        appCtx: Context,
        targetPackage: String,
        targetTokenKey: String,
        trigger: String,
    ) {
        teardownOnMain("replaced")
        if (generation.get() != myGen || isCastRunning()) return

        activeAppContext = appCtx
        activeTargetPackage = targetPackage
        activeTargetTokenKey = targetTokenKey
        activeTrigger = trigger
        armedAtMs = clockMs()
        playDispatched = false

        val createdTracker = trackerFactory(appCtx) { _ ->
            evaluateOnMain(myGen)
        }
        tracker = createdTracker

        val timeoutTask = Runnable {
            if (generation.get() != myGen) return@Runnable
            val pkg = activeTargetPackage
            val trig = activeTrigger
            val dispatched = playDispatched
            teardownOnMain("window_elapsed")
            if (pkg != null) {
                AppLog.i(
                    TAG,
                    "LOCAL_CONTINUITY_GUARD finished trigger=$trig pkg=$pkg reason=window_elapsed playDispatched=$dispatched",
                )
            }
        }
        windowTimeoutRunnable = timeoutTask
        main.postDelayed(timeoutTask, monitorWindowMs.coerceAtLeast(1L))

        AppLog.i(
            TAG,
            "LOCAL_CONTINUITY_GUARD armed trigger=$trigger pkg=$targetPackage windowMs=$monitorWindowMs",
        )
        createdTracker.start()
        evaluateOnMain(myGen)
    }

    private fun evaluateOnMain(myGen: Long) {
        if (generation.get() != myGen) return
        val pkg = activeTargetPackage ?: return
        val activeTracker = tracker ?: return

        if (isCastRunning()) {
            val trig = activeTrigger
            teardownOnMain("cast_restarted")
            AppLog.i(TAG, "LOCAL_CONTINUITY_GUARD cancelled trigger=$trig pkg=$pkg reason=cast_restarted")
            return
        }

        val state = activeTracker.findTargetSessionPlaybackState(pkg, activeTargetTokenKey)
        if (playDispatched) {
            if (MediaControlDispatchPolicy.isPlayingPlaybackState(state)) {
                val trig = activeTrigger
                teardownOnMain("playback_recovered")
                AppLog.i(TAG, "LOCAL_CONTINUITY_GUARD recovered trigger=$trig pkg=$pkg")
            }
            return
        }

        if (state != PlaybackState.STATE_PAUSED && state != PlaybackState.STATE_STOPPED) {
            return
        }

        val elapsed = (clockMs() - armedAtMs).coerceAtLeast(0L)
        val remainingSettle = minDispatchDelayMs - elapsed
        if (remainingSettle > 0L) {
            if (deferredCheckRunnable == null) {
                val deferred = Runnable {
                    deferredCheckRunnable = null
                    if (generation.get() != myGen) return@Runnable
                    if (tracker?.currentSessionsSnapshot().orEmpty().isEmpty()) {
                        tracker?.refresh()
                    }
                    evaluateOnMain(myGen)
                }
                deferredCheckRunnable = deferred
                main.postDelayed(deferred, remainingSettle)
            }
            return
        }

        // 严格至多下发一次显式 PLAY（绝不使用 playPause 翻转）
        playDispatched = true
        deferredCheckRunnable?.let { main.removeCallbacks(it) }
        deferredCheckRunnable = null
        windowTimeoutRunnable?.let { main.removeCallbacks(it) }
        windowTimeoutRunnable = null

        val sent = activeTracker.playPausedSession(
            targetPackage = pkg,
            targetTokenKey = activeTargetTokenKey,
        )
        val appCtx = activeAppContext
        val summary = "LOCAL_CONTINUITY_GUARD action=explicit_play trigger=$activeTrigger " +
            "pkg=$pkg observedState=$state elapsedMs=$elapsed sent=$sent"
        if (appCtx != null) {
            onOpsEvent(appCtx, summary)
        } else {
            AppLog.i(TAG, summary)
        }

        if (sent) {
            val cleanup = Runnable {
                if (generation.get() != myGen) return@Runnable
                teardownOnMain("post_play_grace_elapsed")
            }
            postPlayCleanupRunnable = cleanup
            main.postDelayed(cleanup, postPlayGraceMs.coerceAtLeast(0L))
        } else {
            teardownOnMain("play_not_dispatched")
        }
    }

    private fun teardownOnMain(reason: String) {
        windowTimeoutRunnable?.let { main.removeCallbacks(it) }
        windowTimeoutRunnable = null
        deferredCheckRunnable?.let { main.removeCallbacks(it) }
        deferredCheckRunnable = null
        postPlayCleanupRunnable?.let { main.removeCallbacks(it) }
        postPlayCleanupRunnable = null
        val oldTracker = tracker
        tracker = null
        runCatching { oldTracker?.stop() }
        activeAppContext = null
        activeTargetPackage = null
        activeTargetTokenKey = ""
        activeTrigger = ""
        armedAtMs = 0L
        playDispatched = false
        if (reason == "new_cast_started") {
            AppLog.i(TAG, "LOCAL_CONTINUITY_GUARD cancelled reason=$reason")
        }
    }

    companion object {
        private const val TAG = "CozyTing"
        const val DEFAULT_MONITOR_WINDOW_MS: Long = 2_500L
        const val DEFAULT_MIN_DISPATCH_DELAY_MS: Long = 120L
        const val DEFAULT_POST_PLAY_GRACE_MS: Long =
            MediaControlDispatchPolicy.PLAY_PAUSE_FALLBACK_DELAY_MS + 200L
    }
}
