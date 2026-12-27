package com.cozyting.app.cast

import com.cozyting.app.capture.AutoSourceSelectionPolicy
import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.CaptureTargetResolver
import com.cozyting.app.capture.FavoriteAudioSource
import com.cozyting.app.capture.UserHandleCompat

/**
 * 纯逻辑：无感模式（无线调试 / Shizuku / Root）单 App 投送期间的活跃音频 UID 自动切源裁决器。
 *
 * 补齐无 `MediaSession` 视频/短剧 App 的自动识别，同时严守单 App 隔离与防误切红线：
 * 1. **模式硬门禁**：仅在 `isCasting && WIRELESS_DEBUG && SINGLE_APP && sourceMode == "app" && globalAutoDetectEnabled`
 *    同时满足时生效；兼容模式（MediaProjection）、全局媒体模式、静音测试源与待机态一律跳过并清空状态；
 * 2. **严格白名单**：与 [AutoSourceSelectionPolicy] 共享「常用音源名单 + 单应用 `autoDetectEnabled == true`」规则，
 *    名单外、系统/特权 UID 或自身应用绝不触发切换；
 * 3. **连续防抖**：默认连续存在 `>= 1000ms` 且至少命中 `2` 次心跳才触发切换，中途消失立即清零计时，
 *    过滤刷短视频预览、信息流或开屏广告的瞬时发声；
 * 4. **上升沿与手动/会话切源防乒乓屏蔽**：
 *    - 首次基线快照中已在发声的非当前 UID 记入屏蔽集合，须先停止发声再重新发声才允许切入；
 *    - 用户手动切源、`MediaSession` 自动切源或本选择器切源离开旧 UID 后，旧 UID 须先停止再起播才可回切，
 *      彻底避免双区音频焦点隔离下与 `MediaSession` 互相抢源乒乓。
 */
class ActiveAudioUidSelector(
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val minConsecutiveHits: Int = DEFAULT_MIN_CONSECUTIVE_HITS,
) {
    companion object {
        const val DEFAULT_DEBOUNCE_MS = 1_000L
        const val DEFAULT_MIN_CONSECUTIVE_HITS = 2
    }

    data class Input(
        val isCasting: Boolean,
        val engineMode: CaptureEngineMode,
        val scopeMode: CaptureScopeMode,
        val sourceMode: String,
        val globalAutoDetectEnabled: Boolean,
        val currentSelectedPackage: String,
        val currentSelectedUid: Int,
        val selfPackage: String,
        val selfUid: Int,
        val favoriteSources: List<FavoriteAudioSource>,
        val activeMediaUids: List<Int>,
        val nowMs: Long,
        val switchInProgress: Boolean = false,
    )

    sealed class Decision {
        data class SwitchTo(val uid: Int, val packageName: String) : Decision()
        data class Skip(val reason: String) : Decision()
    }

    private data class DebounceState(
        val packageName: String,
        val firstSeenAtMs: Long,
        val consecutiveHits: Int,
    )

    private data class ReadyCandidate(
        val uid: Int,
        val packageName: String,
        val firstSeenAtMs: Long,
        val favoriteIndex: Int,
    )

    private var baselineSnapshotted = false
    private val suppressedUntilStoppedUids = LinkedHashSet<Int>()
    private val debounceByUid = LinkedHashMap<Int, DebounceState>()
    private var lastObservedActiveUids: Set<Int> = emptySet()

    fun reset() {
        baselineSnapshotted = false
        suppressedUntilStoppedUids.clear()
        debounceByUid.clear()
        lastObservedActiveUids = emptySet()
    }

    /**
     * 投送目标已切换（手动切换、`MediaSession` 自动切换或本选择器自动切换）后更新防乒乓状态：
     * - 屏蔽刚切离的 [previousUid]，直到它停止发声后再次起播；
     * - 当 [suppressCurrentlyActiveOthers] 为 true（如用户手动切源）时，一并屏蔽此刻仍在后台发声的其他 UID，
     *   防止多应用同播时被其他背景音立刻抢回；
     * - 清空当前防抖计数，要求新候选重新满足连续防抖门槛。
     */
    fun onTargetSwitched(
        previousUid: Int,
        newUid: Int,
        suppressCurrentlyActiveOthers: Boolean = false,
    ) {
        debounceByUid.clear()
        if (previousUid > 0 && previousUid != newUid) {
            suppressedUntilStoppedUids.add(previousUid)
        }
        if (suppressCurrentlyActiveOthers) {
            for (uid in lastObservedActiveUids) {
                if (uid > 0 && uid != newUid) {
                    suppressedUntilStoppedUids.add(uid)
                }
            }
        }
        if (newUid > 0) {
            suppressedUntilStoppedUids.remove(newUid)
        }
    }

    /** 用户手动发起切换请求时立即屏蔽旧目标、显式屏蔽源与当前其他正在发声的 UID。 */
    fun onManualSwitchRequested(
        currentUid: Int,
        blockedUid: Int,
        newTargetUid: Int,
    ) {
        debounceByUid.clear()
        if (currentUid > 0 && currentUid != newTargetUid) {
            suppressedUntilStoppedUids.add(currentUid)
        }
        if (blockedUid > 0 && blockedUid != newTargetUid) {
            suppressedUntilStoppedUids.add(blockedUid)
        }
        for (uid in lastObservedActiveUids) {
            if (uid > 0 && uid != newTargetUid) {
                suppressedUntilStoppedUids.add(uid)
            }
        }
        if (newTargetUid > 0) {
            suppressedUntilStoppedUids.remove(newTargetUid)
        }
    }

    /** 屏蔽单个 UID 直至其从活跃媒体 UID 列表中消失（如校验拒绝、起投屏蔽或热切失败回滚）。 */
    fun suppressUidUntilStopped(uid: Int) {
        if (uid <= 0) return
        suppressedUntilStoppedUids.add(uid)
        debounceByUid.remove(uid)
    }

    internal fun suppressedUidsSnapshot(): Set<Int> = suppressedUntilStoppedUids.toSet()

    fun onHeartbeat(
        input: Input,
        packagesForUid: (Int) -> List<String>,
    ): Decision {
        if (!input.isCasting) {
            reset()
            return Decision.Skip("not_casting")
        }
        if (input.engineMode != CaptureEngineMode.WIRELESS_DEBUG) {
            reset()
            return Decision.Skip("non_seamless_engine")
        }
        if (input.scopeMode != CaptureScopeMode.SINGLE_APP) {
            reset()
            return Decision.Skip("non_single_app_scope")
        }
        if (input.sourceMode != "app") {
            reset()
            return Decision.Skip("non_app_source_mode")
        }
        if (!input.globalAutoDetectEnabled) {
            reset()
            return Decision.Skip("global_disabled")
        }

        val activeSet = LinkedHashSet<Int>(input.activeMediaUids.size)
        for (uid in input.activeMediaUids) {
            if (uid > 0 &&
                uid != input.selfUid &&
                (input.selfUid <= 0 || UserHandleCompat.isSameAppUser(input.selfUid, uid)) &&
                !CaptureTargetResolver.isSystemOrPrivilegedUid(uid, null)
            ) {
                activeSet.add(uid)
            }
        }

        if (!baselineSnapshotted) {
            baselineSnapshotted = true
            suppressedUntilStoppedUids.retainAll(activeSet)
            for (uid in activeSet) {
                if (uid != input.currentSelectedUid) {
                    suppressedUntilStoppedUids.add(uid)
                }
            }
            debounceByUid.clear()
            lastObservedActiveUids = activeSet.toSet()
            return Decision.Skip("initial_baseline_snapshotted")
        }

        // 任一 UID 一旦停止发声（离开活跃集合），解除其屏蔽并重置其防抖状态
        suppressedUntilStoppedUids.retainAll(activeSet)
        debounceByUid.keys.retainAll(activeSet)
        lastObservedActiveUids = activeSet.toSet()

        if (input.switchInProgress) {
            return Decision.Skip("switch_in_progress")
        }

        val favoriteIndexByPkg = LinkedHashMap<String, Int>()
        input.favoriteSources.forEachIndexed { index, fav ->
            val pkg = fav.packageName.trim()
            if (fav.autoDetectEnabled &&
                pkg.isNotEmpty() &&
                pkg != input.selfPackage &&
                pkg !in favoriteIndexByPkg
            ) {
                favoriteIndexByPkg[pkg] = index
            }
        }
        if (favoriteIndexByPkg.isEmpty()) {
            debounceByUid.clear()
            return Decision.Skip("no_eligible_favorites")
        }

        val currentPkg = input.currentSelectedPackage.trim()
        val readyCandidates = ArrayList<ReadyCandidate>()

        for (uid in activeSet) {
            if (uid == input.currentSelectedUid || uid in suppressedUntilStoppedUids) {
                debounceByUid.remove(uid)
                continue
            }

            val pkgs = packagesForUid(uid)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            if (pkgs.isEmpty() ||
                input.selfPackage in pkgs ||
                (currentPkg.isNotEmpty() && currentPkg in pkgs)
            ) {
                debounceByUid.remove(uid)
                continue
            }

            val matchedPkg = pkgs
                .filter { it in favoriteIndexByPkg }
                .minByOrNull { favoriteIndexByPkg.getValue(it) }
            if (matchedPkg == null) {
                debounceByUid.remove(uid)
                continue
            }

            val policyDecision = AutoSourceSelectionPolicy.decide(
                AutoSourceSelectionPolicy.Input(
                    globalAutoDetectEnabled = input.globalAutoDetectEnabled,
                    isCasting = input.isCasting,
                    sourceMode = input.sourceMode,
                    currentSelectedPackage = currentPkg,
                    selfPackage = input.selfPackage,
                    nowPlayingPackage = matchedPkg,
                    nowPlayingIsPlaying = true,
                    favoriteSources = input.favoriteSources,
                ),
            )
            if (policyDecision !is AutoSourceSelectionPolicy.Decision.AutoSelect) {
                debounceByUid.remove(uid)
                continue
            }

            val prev = debounceByUid[uid]
            val nextState = if (prev == null || prev.packageName != matchedPkg) {
                DebounceState(
                    packageName = matchedPkg,
                    firstSeenAtMs = input.nowMs,
                    consecutiveHits = 1,
                )
            } else {
                val firstSeen = if (input.nowMs < prev.firstSeenAtMs) input.nowMs else prev.firstSeenAtMs
                prev.copy(
                    firstSeenAtMs = firstSeen,
                    consecutiveHits = prev.consecutiveHits + 1,
                )
            }
            debounceByUid[uid] = nextState

            val elapsedMs = (input.nowMs - nextState.firstSeenAtMs).coerceAtLeast(0L)
            if (elapsedMs >= debounceMs && nextState.consecutiveHits >= minConsecutiveHits) {
                readyCandidates.add(
                    ReadyCandidate(
                        uid = uid,
                        packageName = matchedPkg,
                        firstSeenAtMs = nextState.firstSeenAtMs,
                        favoriteIndex = favoriteIndexByPkg.getValue(matchedPkg),
                    ),
                )
            }
        }

        if (readyCandidates.isEmpty()) {
            return Decision.Skip(if (debounceByUid.isEmpty()) "no_eligible_candidate" else "debouncing")
        }

        val winner = readyCandidates.sortedWith(
            compareByDescending<ReadyCandidate> { it.firstSeenAtMs }
                .thenBy { it.favoriteIndex }
                .thenBy { it.packageName }
                .thenBy { it.uid },
        ).first()
        return Decision.SwitchTo(uid = winner.uid, packageName = winner.packageName)
    }
}
