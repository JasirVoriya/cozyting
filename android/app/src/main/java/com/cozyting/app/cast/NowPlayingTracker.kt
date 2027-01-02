package com.cozyting.app.cast

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import com.cozyting.app.compat.Media3ServiceCompat
import com.cozyting.app.diag.AppLog
import com.cozyting.app.NowPlayingNotificationListener

/**
 * 读取全部活跃源 App 的 MediaSession。无通知使用权时 getActiveSessions 通常为空 → 诚实占位。
 * 为所有活跃会话注册独立回调并追踪每次「开始播放」上升沿，避免旧软件未关闭时新软件起播被漏检。
 *
 * - 前台 UI 模式（[publishMetadata] = true）：同步发布封面/歌名/进度与播控句柄。
 * - 后台热切换模式（[publishMetadata] = false）：跳过 MediaMetadata/封面读取，忽略同态进度刷屏，
 *   且仅在会话快照发生实际变化时回调 [onSessionsChanged]，将后台开销压到最低。
 */
class NowPlayingTracker(
    private val context: Context,
    private val onUpdate: (NowPlayingInfo) -> Unit,
    private val onSessionsChanged: (List<ActiveMediaSessionSelector.SessionSnapshot>) -> Unit = {},
    private val publishMetadata: Boolean = true,
    private val ignoreSameStateProgressUpdates: Boolean = !publishMetadata,
) {
    private class ObservedController(
        val token: MediaSession.Token,
        val tokenKey: String,
        val controller: MediaController,
        val callback: MediaController.Callback,
        var wasPlaying: Boolean,
        var lastBecamePlayingSeq: Long,
        var listOrderIndex: Int,
    )

    private data class PublishedFingerprint(
        val tokenKey: String?,
        val playbackState: Int?,
        val isPlaying: Boolean?,
        val title: String?,
        val artist: String?,
        val durationMs: Long?,
        val positionMs: Long?,
        val artworkSignature: String,
        val sourcePackage: String?,
    )

    private val main = Handler(Looper.getMainLooper())
    private val msm = context.getSystemService(MediaSessionManager::class.java)
    private val observed = linkedMapOf<MediaSession.Token, ObservedController>()
    private val media3ServiceCache = linkedMapOf<String, Boolean>()
    private var controller: MediaController? = null
    private var initialized = false
    private var listenerRegistered = false
    private var seqCounter = 0L
    private var lastEmittedSnapshots: List<ActiveMediaSessionSelector.SessionSnapshot>? = null
    private var lastPublishedFingerprint: PublishedFingerprint? = null
    private var pendingFallbackGeneration = 0L
    private var pendingPlayPauseFallback: MediaControlDispatchPolicy.PendingPlayPauseFallback? = null
    private var pendingPlayPauseFallbackRunnable: Runnable? = null
    internal var isMedia3ServicePackageOverrideForTest: ((String) -> Boolean)? = null
    internal var sendTransportOverrideForTest: ((MediaController, MediaControlDispatchPolicy.ControlAction) -> Unit)? = null
    internal var dispatchMediaButtonOverrideForTest: ((MediaController, Int) -> Boolean)? = null
    internal var packageNameOverrideForTest: ((MediaController) -> String)? = null
    internal var playbackStateOverrideForTest: ((MediaController) -> Int?)? = null
    internal var activeSessionsProviderForTest: (() -> List<MediaController>?)? = null

    private fun resolvePackageName(target: MediaController): String =
        packageNameOverrideForTest?.invoke(target) ?: target.packageName.orEmpty()

    private fun resolvePlaybackState(target: MediaController): Int? =
        playbackStateOverrideForTest?.invoke(target) ?: target.playbackState?.state

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { refreshControllers(it, skipPublishIfUnchanged = true) }

    private val listenerConnectedCallback: () -> Unit = {
        main.post { refresh() }
    }

    fun start() {
        NowPlayingNotificationListener.registerSessionChangeCallback(listenerConnectedCallback)
        val cn = ComponentName(context, NowPlayingNotificationListener::class.java)
        ensureSessionListenerRegistered(cn)
        runCatching {
            val sessions = activeSessionsProviderForTest?.invoke() ?: msm?.getActiveSessions(cn)
            refreshControllers(sessions, skipPublishIfUnchanged = false)
        }.onFailure {
            AppLog.i(TAG, "MediaSession 不可用: ${it.message}")
            listenerRegistered = false
            if (publishMetadata) {
                onUpdate(
                    NowPlayingInfo.unavailable("无法读取 MediaSession（需通知使用权或系统限制）"),
                )
            }
            emitSessionsIfChanged(emptyList())
        }
        // 无监听器权限时 getActiveSessions 可能抛 SecurityException 或返回空
        if (publishMetadata && controller == null && observed.isEmpty()) {
            onUpdate(
                NowPlayingInfo.unavailable("未取得正在播放（请在系统设置中开启通知使用权）"),
            )
        }
    }

    fun stop() {
        cancelPendingPlayPauseFallback()
        NowPlayingNotificationListener.unregisterSessionChangeCallback(listenerConnectedCallback)
        if (listenerRegistered) {
            runCatching { msm?.removeOnActiveSessionsChangedListener(sessionsListener) }
            listenerRegistered = false
        }
        observed.values.forEach { entry ->
            runCatching { entry.controller.unregisterCallback(entry.callback) }
        }
        observed.clear()
        media3ServiceCache.clear()
        controller = null
        initialized = false
        lastEmittedSnapshots = null
        lastPublishedFingerprint = null
    }

    /** 回到前台、刚授予通知使用权返回或低频兜底校验时主动补注册监听器并拉取活跃会话。 */
    fun refresh() {
        val cn = ComponentName(context, NowPlayingNotificationListener::class.java)
        ensureSessionListenerRegistered(cn)
        runCatching {
            val sessions = activeSessionsProviderForTest?.invoke() ?: msm?.getActiveSessions(cn)
            refreshControllers(sessions, skipPublishIfUnchanged = true)
        }.onFailure {
            listenerRegistered = false
        }
    }

    private fun ensureSessionListenerRegistered(cn: ComponentName) {
        if (listenerRegistered) return
        runCatching {
            msm?.addOnActiveSessionsChangedListener(sessionsListener, cn, main)
            listenerRegistered = true
        }.onFailure {
            listenerRegistered = false
        }
    }

    fun currentSessionsSnapshot(): List<ActiveMediaSessionSelector.SessionSnapshot> = buildSnapshots()

    internal fun refreshControllersForTest(list: List<MediaController>?) {
        refreshControllers(list)
    }

    /**
     * 向当前活跃（且正在播放）的音源 MediaSession 发送一次显式 PAUSE 指令（绝不触发 PLAY / toggle）。
     * 优先匹配 [preferredPackage]（如当前投送目标 App），无匹配时回退至正在播放的活跃非自身会话；
     * 若无任何正在播放的 MediaSession（或无通知使用权），安全静默返回 `false`。
     * 复用既有 [MediaControlDispatchPolicy]（含 Media3 `MediaSessionService` 兼容媒体键路径）。
     */
    fun pauseActiveSession(preferredPackage: String = ""): Boolean {
        if (observed.isEmpty()) {
            refresh()
        }
        val target = selectControllerToPause(preferredPackage) ?: return false
        val st = resolvePlaybackState(target)
        if (!MediaControlDispatchPolicy.isPlayingPlaybackState(st)) {
            return false
        }
        dispatchControl(
            target = target,
            action = MediaControlDispatchPolicy.ControlAction.PAUSE,
            initialPlaybackState = st,
        )
        return true
    }

    /**
     * 查询当前是否确认目标音源处于播放态（PLAYING / BUFFERING）。
     * - 指定 [preferredPackage]（单 App 模式）时严格仅匹配该包，绝不误匹配其他正在播放的 App；
     * - [preferredPackage] 为空（全局媒体模式）时匹配最近进入播放态的活跃非自身会话；
     * - 实时读取控制器当前 `PlaybackState` 避免命中陈旧缓存。
     */
    fun findPlayingTargetSession(preferredPackage: String = ""): ActiveMediaSessionSelector.SessionSnapshot? {
        if (observed.isEmpty()) {
            refresh()
        }
        val targetPkg = preferredPackage.trim()
        val selfPkg = context.packageName
        val playingEntries = observed.values
            .filter { entry ->
                val pkg = resolvePackageName(entry.controller)
                if (pkg.isBlank() || pkg == selfPkg) return@filter false
                if (targetPkg.isNotEmpty() && pkg != targetPkg) return@filter false
                isPlayingState(resolvePlaybackState(entry.controller))
            }
            .sortedWith(
                compareByDescending<ObservedController> { it.lastBecamePlayingSeq }
                    .thenBy { it.listOrderIndex },
            )
        val chosen = playingEntries.firstOrNull() ?: return null
        return ActiveMediaSessionSelector.SessionSnapshot(
            tokenKey = chosen.tokenKey,
            packageName = resolvePackageName(chosen.controller),
            isPlaying = true,
            lastBecamePlayingSeq = chosen.lastBecamePlayingSeq,
            listOrderIndex = chosen.listOrderIndex,
        )
    }

    /**
     * 查询指定目标音源当前实时播放态：
     * - 优先按 [targetTokenKey] 精确匹配同一会话；
     * - 回退按 [targetPackage] 匹配时，若该包任一会话处于播放态则优先返回播放态，避免被同包陈旧暂停会话误判。
     */
    fun findTargetSessionPlaybackState(
        targetPackage: String,
        targetTokenKey: String = "",
    ): Int? {
        val entry = selectObservedEntryForTarget(targetPackage, targetTokenKey) ?: return null
        return resolvePlaybackState(entry.controller)
    }

    /**
     * 向已暂停/已停止的目标音源发送一次显式 `PLAY` 指令（绝不调用 `playPause` 翻转）：
     * - 仅当目标会话当前实时状态确为 `STATE_PAUSED` 或 `STATE_STOPPED` 时执行；
     * - 若目标会话已在播放、缓冲、连接或未知态，或无匹配会话，安全返回 `false`。
     */
    fun playPausedSession(
        targetPackage: String,
        targetTokenKey: String = "",
    ): Boolean {
        val pkg = targetPackage.trim()
        if (pkg.isEmpty() || pkg == context.packageName) return false
        if (observed.isEmpty()) {
            refresh()
        }
        val entry = selectObservedEntryForTarget(pkg, targetTokenKey) ?: return false
        val target = entry.controller
        val st = resolvePlaybackState(target)
        if (!isPausedOrStoppedState(st)) {
            return false
        }
        dispatchControl(
            target = target,
            action = MediaControlDispatchPolicy.ControlAction.PLAY,
            initialPlaybackState = st,
        )
        return true
    }

    private fun selectObservedEntryForTarget(
        targetPackage: String,
        targetTokenKey: String = "",
    ): ObservedController? {
        val pkg = targetPackage.trim()
        if (pkg.isEmpty() || pkg == context.packageName) return null
        val candidates = observed.values
            .filter { resolvePackageName(it.controller) == pkg }
            .sortedBy { it.listOrderIndex }
        if (candidates.isEmpty()) return null
        if (targetTokenKey.isNotBlank()) {
            candidates.firstOrNull { it.tokenKey == targetTokenKey }?.let { return it }
        }
        candidates.firstOrNull { isPlayingState(resolvePlaybackState(it.controller)) }?.let { return it }
        candidates.firstOrNull { isPausedOrStoppedState(resolvePlaybackState(it.controller)) }?.let { return it }
        return candidates.first()
    }

    private fun isPausedOrStoppedState(state: Int?): Boolean =
        state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_STOPPED

    private fun selectControllerToPause(preferredPackage: String): MediaController? {
        val snapshots = buildSnapshots()
        val chosen = ActiveMediaSessionSelector.selectPlayingSessionToPause(
            sessions = snapshots,
            preferredPackage = preferredPackage,
            selfPackage = context.packageName,
        ) ?: return null
        return observed.values.firstOrNull { it.tokenKey == chosen.tokenKey }?.controller
    }

    fun hasControllableSession(): Boolean = controller != null

    fun currentPlaybackIsPlaying(): Boolean = isPlayingState(controller?.let { resolvePlaybackState(it) })

    fun playPause(): Boolean {
        val c = controller ?: return false
        val st = resolvePlaybackState(c)
        val action = MediaControlDispatchPolicy.resolvePlayPauseAction(st)
        dispatchControl(c, action, initialPlaybackState = st)
        return true
    }

    fun skipNext(): Boolean {
        val c = controller ?: return false
        dispatchControl(
            target = c,
            action = MediaControlDispatchPolicy.ControlAction.SKIP_NEXT,
            initialPlaybackState = resolvePlaybackState(c),
        )
        return true
    }

    fun skipPrevious(): Boolean {
        val c = controller ?: return false
        dispatchControl(
            target = c,
            action = MediaControlDispatchPolicy.ControlAction.SKIP_PREVIOUS,
            initialPlaybackState = resolvePlaybackState(c),
        )
        return true
    }

    fun seekTo(posMs: Long) {
        cancelPendingPlayPauseFallback()
        controller?.transportControls?.seekTo(posMs)
    }

    private fun dispatchControl(
        target: MediaController,
        action: MediaControlDispatchPolicy.ControlAction,
        initialPlaybackState: Int?,
    ) {
        cancelPendingPlayPauseFallback()
        val pkg = resolvePackageName(target)
        val isMedia3 = isMedia3ServicePackage(pkg)
        val plan = MediaControlDispatchPolicy.planDispatch(
            action = action,
            isMedia3ServiceSession = isMedia3,
        )
        val outcome = MediaControlDispatchPolicy.executeImmediate(
            plan = plan,
            sendTransport = { sendTransportControl(target, it) },
            sendMediaButton = { keyCode -> dispatchMediaButton(target, keyCode) },
        )
        AppLog.i(
            TAG,
            "control pkg=${pkg.ifBlank { "unknown" }} action=${action.logName} media3=$isMedia3 via=${outcome.logName}",
        )
        if (plan.delayedFallbackChannel == MediaControlDispatchPolicy.DispatchChannel.MEDIA_BUTTON &&
            plan.delayedFallbackDelayMs > 0L
        ) {
            scheduleDelayedPlayPauseFallback(
                target = target,
                packageName = pkg,
                action = action,
                initialPlaybackState = initialPlaybackState,
                delayMs = plan.delayedFallbackDelayMs,
            )
        }
    }

    private fun sendTransportControl(
        target: MediaController,
        action: MediaControlDispatchPolicy.ControlAction,
    ) {
        sendTransportOverrideForTest?.let {
            it(target, action)
            return
        }
        val controls = target.transportControls
        when (action) {
            MediaControlDispatchPolicy.ControlAction.PLAY -> controls.play()
            MediaControlDispatchPolicy.ControlAction.PAUSE -> controls.pause()
            MediaControlDispatchPolicy.ControlAction.SKIP_NEXT -> controls.skipToNext()
            MediaControlDispatchPolicy.ControlAction.SKIP_PREVIOUS -> controls.skipToPrevious()
        }
    }

    private fun dispatchMediaButton(target: MediaController, keyCode: Int): Boolean {
        dispatchMediaButtonOverrideForTest?.let { return it(target, keyCode) }
        val downTime = SystemClock.uptimeMillis()
        val downEvent = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        val downAccepted = runCatching {
            target.dispatchMediaButtonEvent(downEvent)
        }.getOrDefault(false)
        if (!downAccepted) {
            return false
        }
        val upEvent = KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0)
        runCatching {
            target.dispatchMediaButtonEvent(upEvent)
        }
        return true
    }

    private fun isMedia3ServicePackage(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        isMedia3ServicePackageOverrideForTest?.let { return it(packageName) }
        media3ServiceCache[packageName]?.let { return it }
        val detected = Media3ServiceCompat.queryExportedMedia3Service(context.packageManager, packageName)
        if (detected != null) {
            if (media3ServiceCache.size >= MAX_MEDIA3_CACHE_SIZE) {
                media3ServiceCache.clear()
            }
            media3ServiceCache[packageName] = detected
            return detected
        }
        return false
    }

    private fun scheduleDelayedPlayPauseFallback(
        target: MediaController,
        packageName: String,
        action: MediaControlDispatchPolicy.ControlAction,
        initialPlaybackState: Int?,
        delayMs: Long,
    ) {
        val tokenKey = observed[target.sessionToken]?.tokenKey ?: return
        val generation = ++pendingFallbackGeneration
        val pending = MediaControlDispatchPolicy.PendingPlayPauseFallback(
            generation = generation,
            tokenKey = tokenKey,
            packageName = packageName,
            action = action,
            initialPlaybackState = initialPlaybackState,
        )
        val runnable = Runnable {
            val currentPending = pendingPlayPauseFallback
            if (currentPending == null || currentPending.generation != generation) {
                return@Runnable
            }
            pendingPlayPauseFallback = null
            pendingPlayPauseFallbackRunnable = null
            val targetEntry = if (publishMetadata) {
                controller?.sessionToken?.let { observed[it] }
            } else {
                observed.values.firstOrNull { it.tokenKey == currentPending.tokenKey }
            }
            val activeController = targetEntry?.controller
            val currentTokenKey = targetEntry?.tokenKey
            val currentState = activeController?.let { resolvePlaybackState(it) }
            if (!MediaControlDispatchPolicy.shouldFireDelayedPlayPauseFallback(
                    pending = currentPending,
                    activeGeneration = pendingFallbackGeneration,
                    currentTokenKey = currentTokenKey,
                    currentPlaybackState = currentState,
                )
            ) {
                return@Runnable
            }
            val targetController = activeController ?: return@Runnable
            val ok = dispatchMediaButton(targetController, currentPending.action.mediaKeyCode)
            AppLog.i(
                TAG,
                "control fallback pkg=${currentPending.packageName.ifBlank { "unknown" }} action=${currentPending.action.logName} via=media_button ok=$ok",
            )
        }
        pendingPlayPauseFallback = pending
        pendingPlayPauseFallbackRunnable = runnable
        main.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingPlayPauseFallback() {
        pendingFallbackGeneration++
        pendingPlayPauseFallbackRunnable?.let { main.removeCallbacks(it) }
        pendingPlayPauseFallbackRunnable = null
        pendingPlayPauseFallback = null
    }

    private fun isPlayingState(state: Int?): Boolean =
        MediaControlDispatchPolicy.isPlayingPlaybackState(state)

    private fun refreshControllers(
        list: List<MediaController>?,
        skipPublishIfUnchanged: Boolean = false,
    ) {
        val incoming = list.orEmpty()
        val incomingTokens = incoming.mapTo(linkedSetOf()) { it.sessionToken }

        // 清理已消失的会话回调
        val iter = observed.entries.iterator()
        while (iter.hasNext()) {
            val (token, entry) = iter.next()
            if (token !in incomingTokens) {
                runCatching { entry.controller.unregisterCallback(entry.callback) }
                iter.remove()
            }
        }

        val isInitialSnapshot = !initialized
        if (isInitialSnapshot) {
            seqCounter = incoming.size.toLong()
        }

        incoming.forEachIndexed { index, mc ->
            val token = mc.sessionToken
            val playingNow = isPlayingState(resolvePlaybackState(mc))
            val existing = observed[token]
            if (existing == null) {
                val initSeq = when {
                    !playingNow -> 0L
                    isInitialSnapshot -> (incoming.size - index).toLong()
                    else -> ++seqCounter
                }
                val tokenKey = "${resolvePackageName(mc)}@${System.identityHashCode(token)}"
                lateinit var entry: ObservedController
                val cb = object : MediaController.Callback() {
                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        if (!publishMetadata) return
                        if (controller?.sessionToken == token) {
                            publish()
                        }
                    }

                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        val pending = pendingPlayPauseFallback
                        if (pending != null &&
                            MediaControlDispatchPolicy.shouldCancelDelayedPlayPauseFallback(
                                pending = pending,
                                eventTokenKey = entry.tokenKey,
                                newPlaybackState = state?.state,
                            )
                        ) {
                            cancelPendingPlayPauseFallback()
                        }
                        val nowPlaying = isPlayingState(state?.state)
                        if (ignoreSameStateProgressUpdates && entry.wasPlaying == nowPlaying) {
                            // 后台或低频通知模式：忽略同一播放态下的定期进度刷新
                            return
                        }
                        if (!entry.wasPlaying && nowPlaying) {
                            entry.lastBecamePlayingSeq = ++seqCounter
                        }
                        entry.wasPlaying = nowPlaying
                        reselectAndEmit()
                    }

                    override fun onSessionDestroyed() {
                        if (pendingPlayPauseFallback?.tokenKey == entry.tokenKey) {
                            cancelPendingPlayPauseFallback()
                        }
                        observed.remove(token)?.let { removed ->
                            runCatching { removed.controller.unregisterCallback(removed.callback) }
                        }
                        reselectAndEmit()
                    }
                }
                entry = ObservedController(
                    token = token,
                    tokenKey = tokenKey,
                    controller = mc,
                    callback = cb,
                    wasPlaying = playingNow,
                    lastBecamePlayingSeq = initSeq,
                    listOrderIndex = index,
                )
                observed[token] = entry
                runCatching { mc.registerCallback(cb, main) }
            } else {
                existing.listOrderIndex = index
                if (!existing.wasPlaying && playingNow) {
                    existing.lastBecamePlayingSeq = ++seqCounter
                }
                existing.wasPlaying = playingNow
            }
        }
        initialized = true
        reselectAndEmit(skipPublishIfUnchanged = skipPublishIfUnchanged)
    }

    private fun buildSnapshots(): List<ActiveMediaSessionSelector.SessionSnapshot> =
        observed.values
            .sortedBy { it.listOrderIndex }
            .map { entry ->
                ActiveMediaSessionSelector.SessionSnapshot(
                    tokenKey = entry.tokenKey,
                    packageName = resolvePackageName(entry.controller),
                    isPlaying = entry.wasPlaying,
                    lastBecamePlayingSeq = entry.lastBecamePlayingSeq,
                    listOrderIndex = entry.listOrderIndex,
                )
            }

    private fun reselectAndEmit(skipPublishIfUnchanged: Boolean = false) {
        val snapshots = buildSnapshots()
        if (publishMetadata) {
            val preferredPkg = com.cozyting.app.CastService.targetPackage
            val isCasting = com.cozyting.app.CastService.running.get()
            val chosen = ActiveMediaSessionSelector.selectDisplaySession(
                sessions = snapshots,
                preferredPackage = preferredPkg,
                isCasting = isCasting,
                selfPackage = context.packageName,
            )
            controller = chosen?.let { sel ->
                observed.values.firstOrNull { it.tokenKey == sel.tokenKey }?.controller
            }
            val activeTokenKey = controller?.sessionToken?.let { observed[it]?.tokenKey }
            if (pendingPlayPauseFallback != null && pendingPlayPauseFallback?.tokenKey != activeTokenKey) {
                cancelPendingPlayPauseFallback()
            }
            publish(skipIfUnchanged = skipPublishIfUnchanged)
        }
        emitSessionsIfChanged(snapshots)
    }

    private fun emitSessionsIfChanged(snapshots: List<ActiveMediaSessionSelector.SessionSnapshot>) {
        if (snapshots == lastEmittedSnapshots) return
        lastEmittedSnapshots = snapshots
        onSessionsChanged(snapshots)
    }

    private fun publish(skipIfUnchanged: Boolean = false) {
        val c = controller
        if (c == null) {
            val fp = PublishedFingerprint(
                tokenKey = null,
                playbackState = null,
                isPlaying = null,
                title = null,
                artist = null,
                durationMs = null,
                positionMs = null,
                artworkSignature = "",
                sourcePackage = null,
            )
            if (skipIfUnchanged && fp == lastPublishedFingerprint) return
            lastPublishedFingerprint = fp
            onUpdate(
                NowPlayingInfo.unavailable("未取得正在播放（请在系统设置中开启通知使用权）"),
            )
            return
        }
        val md = c.metadata
        val st = c.playbackState
        val stateCode = resolvePlaybackState(c)
        val art: Bitmap? = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        val dur = md?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 }
        val pos = st?.position?.takeIf { it >= 0 }
        val playing = when (stateCode) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING -> true
            PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED -> false
            else -> null
        }
        val sourcePkg = packageNameOverrideForTest?.invoke(c) ?: c.packageName
        val tokenKey = observed[c.sessionToken]?.tokenKey
        val fp = PublishedFingerprint(
            tokenKey = tokenKey,
            playbackState = stateCode,
            isPlaying = playing,
            title = title,
            artist = artist,
            durationMs = dur,
            positionMs = if (ignoreSameStateProgressUpdates) null else pos,
            artworkSignature = NowPlayingInfo.artworkSignature(art),
            sourcePackage = sourcePkg,
        )
        if (skipIfUnchanged && fp == lastPublishedFingerprint) return
        lastPublishedFingerprint = fp
        onUpdate(
            NowPlayingInfo(
                title = title,
                artist = artist,
                durationMs = dur,
                positionMs = pos,
                isPlaying = playing,
                artwork = art,
                sourcePackage = sourcePkg,
                available = title != null || artist != null || art != null,
                placeholderReasonZh = if (title == null) "会话无标题字段" else "",
            ),
        )
    }

    companion object {
        private const val TAG = "NowPlaying"
        private const val MAX_MEDIA3_CACHE_SIZE = 64

        fun isNotificationListenerEnabled(context: Context): Boolean {
            val appCtx = context.applicationContext ?: context
            return runCatching {
                val enabled = Settings.Secure.getString(
                    appCtx.contentResolver,
                    "enabled_notification_listeners",
                ).orEmpty()
                enabled.split(':').any { entry ->
                    entry.trim().startsWith("${appCtx.packageName}/")
                }
            }.getOrDefault(false)
        }
    }
}
