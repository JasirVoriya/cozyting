package com.cozyting.app.cast

import com.cozyting.app.capture.CaptureEngineMode
import com.cozyting.app.capture.CaptureScopeMode
import com.cozyting.app.capture.FavoriteAudioSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveAudioUidSelectorTest {

    private val pkgMusic = "com.example.music"
    private val pkgVideo = "com.example.shortdrama"
    private val pkgVideo2 = "com.example.video2"
    private val pkgDisabledFav = "com.example.disabled"
    private val pkgUnlisted = "com.example.unlisted"
    private val pkgSelf = "com.cozyting.app"

    private val uidMusic = 10101
    private val uidVideo = 10102
    private val uidVideo2 = 10103
    private val uidDisabledFav = 10104
    private val uidUnlisted = 10105
    private val uidSelf = 10999

    private val favorites = listOf(
        FavoriteAudioSource(pkgMusic, autoDetectEnabled = true),
        FavoriteAudioSource(pkgVideo, autoDetectEnabled = true),
        FavoriteAudioSource(pkgVideo2, autoDetectEnabled = true),
        FavoriteAudioSource(pkgDisabledFav, autoDetectEnabled = false),
    )

    private val uidMap = mapOf(
        uidMusic to listOf(pkgMusic),
        uidVideo to listOf(pkgVideo),
        uidVideo2 to listOf(pkgVideo2),
        uidDisabledFav to listOf(pkgDisabledFav),
        uidUnlisted to listOf(pkgUnlisted),
        uidSelf to listOf(pkgSelf),
    )

    private fun resolvePackages(uid: Int): List<String> = uidMap[uid].orEmpty()

    private fun input(
        activeUids: List<Int>,
        nowMs: Long,
        isCasting: Boolean = true,
        engineMode: CaptureEngineMode = CaptureEngineMode.WIRELESS_DEBUG,
        scopeMode: CaptureScopeMode = CaptureScopeMode.SINGLE_APP,
        sourceMode: String = "app",
        globalEnabled: Boolean = true,
        currentPkg: String = pkgMusic,
        currentUid: Int = uidMusic,
        favs: List<FavoriteAudioSource> = favorites,
        switchInProgress: Boolean = false,
    ) = ActiveAudioUidSelector.Input(
        isCasting = isCasting,
        engineMode = engineMode,
        scopeMode = scopeMode,
        sourceMode = sourceMode,
        globalAutoDetectEnabled = globalEnabled,
        currentSelectedPackage = currentPkg,
        currentSelectedUid = currentUid,
        selfPackage = pkgSelf,
        selfUid = uidSelf,
        favoriteSources = favs,
        activeMediaUids = activeUids,
        nowMs = nowMs,
        switchInProgress = switchInProgress,
    )

    @Test
    fun switchesAfterContinuousDebounceThreshold() {
        val selector = ActiveAudioUidSelector()

        // t=0: initial baseline snapshot (only current app playing)
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("initial_baseline_snapshotted"),
            selector.onHeartbeat(input(listOf(uidMusic), nowMs = 0L), ::resolvePackages),
        )

        // t=500: whitelisted video app appears -> hit 1, elapsed=0ms
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 500L), ::resolvePackages),
        )

        // t=1000: hit 2, elapsed=500ms < 1000ms
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 1_000L), ::resolvePackages),
        )

        // t=1500: hit 3, elapsed=1000ms >= 1000ms -> emits SwitchTo
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(uidVideo, pkgVideo),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 1_500L), ::resolvePackages),
        )
    }

    @Test
    fun transientBlipResetsDebounceWhenUidDisappears() {
        val selector = ActiveAudioUidSelector()
        selector.onHeartbeat(input(listOf(uidMusic), nowMs = 0L), ::resolvePackages)

        // Short scroll/ad blip for 500ms (2 hits), then disappears at t=1500
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 500L), ::resolvePackages),
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 1_000L), ::resolvePackages),
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
            selector.onHeartbeat(input(listOf(uidMusic), nowMs = 1_500L), ::resolvePackages),
        )

        // Reappears at t=2000: timer must have reset, so t=2500 (500ms) is still debouncing
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(input(listOf(uidVideo), nowMs = 2_000L), ::resolvePackages),
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(input(listOf(uidVideo), nowMs = 2_500L), ::resolvePackages),
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(uidVideo, pkgVideo),
            selector.onHeartbeat(input(listOf(uidVideo), nowMs = 3_000L), ::resolvePackages),
        )
    }

    @Test
    fun singleHitAfterClockJumpNeverTriggersWithoutMinConsecutiveHits() {
        val selector = ActiveAudioUidSelector()
        selector.onHeartbeat(input(emptyList(), nowMs = 0L), ::resolvePackages)

        // First sighting after a 5-second pause still only has 1 hit -> must debounce
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(input(listOf(uidVideo), nowMs = 5_000L), ::resolvePackages),
        )
        // Second consecutive hit 1000ms later -> 2 hits and >= 1000ms -> switches
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(uidVideo, pkgVideo),
            selector.onHeartbeat(input(listOf(uidVideo), nowMs = 6_000L), ::resolvePackages),
        )
    }

    @Test
    fun strictlyGatesOnModeScopeSourceGlobalToggleWhitelistAndPerAppToggle() {
        val selector = ActiveAudioUidSelector()

        // Non-seamless (Compatible / MediaProjection) mode -> always skip
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("non_seamless_engine"),
            selector.onHeartbeat(
                input(listOf(uidVideo), nowMs = 0L, engineMode = CaptureEngineMode.STANDARD),
                ::resolvePackages,
            ),
        )
        // Global media mode -> always skip
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("non_single_app_scope"),
            selector.onHeartbeat(
                input(listOf(uidVideo), nowMs = 500L, scopeMode = CaptureScopeMode.GLOBAL_MEDIA),
                ::resolvePackages,
            ),
        )
        // Silent test source -> always skip
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("non_app_source_mode"),
            selector.onHeartbeat(
                input(listOf(uidVideo), nowMs = 1_000L, sourceMode = "silent"),
                ::resolvePackages,
            ),
        )
        // Idle / not casting -> always skip
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("not_casting"),
            selector.onHeartbeat(
                input(listOf(uidVideo), nowMs = 1_500L, isCasting = false),
                ::resolvePackages,
            ),
        )
        // Global auto-detect disabled -> always skip
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("global_disabled"),
            selector.onHeartbeat(
                input(listOf(uidVideo), nowMs = 2_000L, globalEnabled = false),
                ::resolvePackages,
            ),
        )

        // Baseline after valid mode starts
        selector.onHeartbeat(input(listOf(uidMusic), nowMs = 3_000L), ::resolvePackages)

        // Non-whitelisted app, per-app disabled favorite, self UID, and system UID must NEVER switch
        for (t in listOf(3_500L, 4_000L, 4_500L, 5_000L)) {
            assertEquals(
                ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
                selector.onHeartbeat(
                    input(listOf(uidMusic, uidUnlisted, uidDisabledFav, uidSelf, 1000, 2000), nowMs = t),
                    ::resolvePackages,
                ),
            )
        }
    }

    @Test
    fun risingEdgeSuppressesAlreadyPlayingUidAtStartUntilItStopsAndRestarts() {
        val selector = ActiveAudioUidSelector()

        // Cast starts while both music (target) and video are ALREADY playing
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("initial_baseline_snapshotted"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 0L), ::resolvePackages),
        )
        assertTrue(uidVideo in selector.suppressedUidsSnapshot())

        // Video keeps playing continuously -> must NEVER hijack
        for (t in listOf(500L, 1_000L, 1_500L, 2_000L, 2_500L)) {
            assertEquals(
                ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
                selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = t), ::resolvePackages),
            )
        }

        // Video stops playing -> unblocks suppression
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
            selector.onHeartbeat(input(listOf(uidMusic), nowMs = 3_000L), ::resolvePackages),
        )
        assertTrue(selector.suppressedUidsSnapshot().isEmpty())

        // Video starts playing again -> debounces then switches
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 3_500L), ::resolvePackages),
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 4_000L), ::resolvePackages),
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(uidVideo, pkgVideo),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 4_500L), ::resolvePackages),
        )
    }

    @Test
    fun manualSwitchAndAutoSwitchPreventPingPongWhileOldAppKeepsPlaying() {
        val selector = ActiveAudioUidSelector()
        selector.onHeartbeat(input(listOf(uidMusic), nowMs = 0L), ::resolvePackages)

        // Video starts playing -> auto-switches music -> video
        selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 500L), ::resolvePackages)
        selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 1_000L), ::resolvePackages)
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(uidVideo, pkgVideo),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 1_500L), ::resolvePackages),
        )

        // CastService notifies selector of target switch (music -> video)
        selector.onTargetSwitched(previousUid = uidMusic, newUid = uidVideo)

        // Under dual-zone audio focus isolation, music is STILL playing alongside video -> must NOT ping-pong back!
        for (t in listOf(2_000L, 2_500L, 3_000L, 3_500L)) {
            assertEquals(
                ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
                selector.onHeartbeat(
                    input(listOf(uidMusic, uidVideo), nowMs = t, currentPkg = pkgVideo, currentUid = uidVideo),
                    ::resolvePackages,
                ),
            )
        }

        // Now user manually switches back from video to music while video + video2 are both active
        selector.onHeartbeat(
            input(listOf(uidMusic, uidVideo, uidVideo2), nowMs = 4_000L, currentPkg = pkgVideo, currentUid = uidVideo),
            ::resolvePackages,
        )
        selector.onManualSwitchRequested(currentUid = uidVideo, blockedUid = uidVideo, newTargetUid = uidMusic)
        selector.onTargetSwitched(
            previousUid = uidVideo,
            newUid = uidMusic,
            suppressCurrentlyActiveOthers = true,
        )

        // Neither video nor video2 (both already playing before manual switch) may hijack music
        for (t in listOf(4_500L, 5_000L, 5_500L, 6_000L)) {
            assertEquals(
                ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
                selector.onHeartbeat(
                    input(listOf(uidMusic, uidVideo, uidVideo2), nowMs = t, currentPkg = pkgMusic, currentUid = uidMusic),
                    ::resolvePackages,
                ),
            )
        }

        // Once video stops and restarts later, it can auto-switch again
        selector.onHeartbeat(
            input(listOf(uidMusic, uidVideo2), nowMs = 6_500L, currentPkg = pkgMusic, currentUid = uidMusic),
            ::resolvePackages,
        )
        selector.onHeartbeat(
            input(listOf(uidMusic, uidVideo, uidVideo2), nowMs = 7_000L, currentPkg = pkgMusic, currentUid = uidMusic),
            ::resolvePackages,
        )
        selector.onHeartbeat(
            input(listOf(uidMusic, uidVideo, uidVideo2), nowMs = 7_500L, currentPkg = pkgMusic, currentUid = uidMusic),
            ::resolvePackages,
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(uidVideo, pkgVideo),
            selector.onHeartbeat(
                input(listOf(uidMusic, uidVideo, uidVideo2), nowMs = 8_000L, currentPkg = pkgMusic, currentUid = uidMusic),
                ::resolvePackages,
            ),
        )
    }

    @Test
    fun disablingAndReenablingGlobalAutoDetectResetsBaseline() {
        val selector = ActiveAudioUidSelector()
        selector.onHeartbeat(input(listOf(uidMusic), nowMs = 0L), ::resolvePackages)

        // Toggle global auto-detect OFF
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("global_disabled"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 500L, globalEnabled = false), ::resolvePackages),
        )

        // Re-enable global auto-detect while video is ALREADY playing -> snapshots baseline, no immediate hijack
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("initial_baseline_snapshotted"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 1_000L, globalEnabled = true), ::resolvePackages),
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
            selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = 2_500L, globalEnabled = true), ::resolvePackages),
        )
    }

    @Test
    fun multipleSimultaneousCandidatesAndSharedUidAreDeterministic() {
        val selector = ActiveAudioUidSelector()
        val sharedUid = 10555
        val customResolver: (Int) -> List<String> = { uid ->
            when (uid) {
                sharedUid -> listOf(pkgUnlisted, pkgVideo2, pkgVideo)
                else -> resolvePackages(uid)
            }
        }

        selector.onHeartbeat(input(listOf(uidMusic), nowMs = 0L), customResolver)

        // Shared UID containing both pkgVideo (index 1) and pkgVideo2 (index 2) picks pkgVideo deterministically
        selector.onHeartbeat(input(listOf(uidMusic, sharedUid), nowMs = 500L), customResolver)
        selector.onHeartbeat(input(listOf(uidMusic, sharedUid), nowMs = 1_000L), customResolver)
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(sharedUid, pkgVideo),
            selector.onHeartbeat(input(listOf(uidMusic, sharedUid), nowMs = 1_500L), customResolver),
        )

        // Shared UID containing currentSelectedPackage does NOT trigger a self-switch
        val selector2 = ActiveAudioUidSelector()
        val sharedWithCurrent: (Int) -> List<String> = { uid ->
            if (uid == sharedUid) listOf(pkgMusic, pkgVideo) else emptyList()
        }
        selector2.onHeartbeat(input(emptyList(), nowMs = 0L, currentPkg = pkgMusic, currentUid = sharedUid), sharedWithCurrent)
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
            selector2.onHeartbeat(input(listOf(sharedUid), nowMs = 500L, currentPkg = pkgMusic, currentUid = -1), sharedWithCurrent),
        )

        // Multiple ready whitelisted UIDs with same firstSeenAtMs break ties by favorite order
        val selector3 = ActiveAudioUidSelector()
        selector3.onHeartbeat(input(listOf(uidMusic), nowMs = 0L), ::resolvePackages)
        selector3.onHeartbeat(input(listOf(uidVideo2, uidVideo), nowMs = 500L), ::resolvePackages)
        selector3.onHeartbeat(input(listOf(uidVideo2, uidVideo), nowMs = 1_000L), ::resolvePackages)
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(uidVideo, pkgVideo),
            selector3.onHeartbeat(input(listOf(uidVideo2, uidVideo), nowMs = 1_500L), ::resolvePackages),
        )
    }

    @Test
    fun suppressedRejectedUidAndSwitchInProgressBehaveCleanly() {
        val selector = ActiveAudioUidSelector()
        selector.onHeartbeat(input(listOf(uidMusic), nowMs = 0L), ::resolvePackages)

        // Simulate resolver rejection suppressing uidVideo
        selector.suppressUidUntilStopped(uidVideo)
        for (t in listOf(500L, 1_000L, 1_500L, 2_000L)) {
            assertEquals(
                ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
                selector.onHeartbeat(input(listOf(uidMusic, uidVideo), nowMs = t), ::resolvePackages),
            )
        }

        // Stops during switchInProgress -> suppression is still pruned while switchInProgress=true
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("switch_in_progress"),
            selector.onHeartbeat(input(listOf(uidMusic), nowMs = 2_500L, switchInProgress = true), ::resolvePackages),
        )
        assertTrue(selector.suppressedUidsSnapshot().isEmpty())
    }

    @Test
    fun crossUserAndClonedAppUidsAreFilteredOutAndNeverSwitch() {
        val selector = ActiveAudioUidSelector()
        val workProfileVideoUid = 1010102 // user 10 (Work Profile)
        val clonedAppVideoUid = 99910102 // user 999 (ColorOS / MIUI dual-app clone)
        val queriedUids = mutableListOf<Int>()
        val crossUserResolver: (Int) -> List<String> = { uid ->
            queriedUids += uid
            when (uid) {
                workProfileVideoUid, clonedAppVideoUid -> listOf(pkgVideo)
                else -> resolvePackages(uid)
            }
        }

        // Baseline snapshot with cross-user UIDs present: cross-user UIDs must be ignored completely
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("initial_baseline_snapshotted"),
            selector.onHeartbeat(
                input(listOf(uidMusic, clonedAppVideoUid), nowMs = 0L),
                crossUserResolver,
            ),
        )
        assertTrue(selector.suppressedUidsSnapshot().isEmpty())

        // Cross-user work-profile & cloned-app UIDs remain active well past debounce -> must NEVER trigger switch
        for (t in listOf(500L, 1_000L, 1_500L, 2_000L, 2_500L)) {
            assertEquals(
                ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
                selector.onHeartbeat(
                    input(listOf(uidMusic, workProfileVideoUid, clonedAppVideoUid), nowMs = t),
                    crossUserResolver,
                ),
            )
        }
        assertTrue(
            "Cross-user UIDs must be filtered before package resolution, queried=$queriedUids",
            workProfileVideoUid !in queriedUids && clonedAppVideoUid !in queriedUids,
        )

        // Same-user whitelisted UID still switches normally alongside cross-user UIDs
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(
                input(listOf(uidMusic, uidVideo, clonedAppVideoUid), nowMs = 3_000L),
                crossUserResolver,
            ),
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.Skip("debouncing"),
            selector.onHeartbeat(
                input(listOf(uidMusic, uidVideo, clonedAppVideoUid), nowMs = 3_500L),
                crossUserResolver,
            ),
        )
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(uidVideo, pkgVideo),
            selector.onHeartbeat(
                input(listOf(uidMusic, uidVideo, clonedAppVideoUid), nowMs = 4_000L),
                crossUserResolver,
            ),
        )

        // Secondary user self (user 10): user 0 UID is filtered out, user 10 UID is allowed
        val secondarySelector = ActiveAudioUidSelector()
        val secondarySelfUid = 1010999
        val secondaryMusicUid = 1010101
        val secondaryResolver: (Int) -> List<String> = { uid ->
            when (uid) {
                secondaryMusicUid -> listOf(pkgMusic)
                workProfileVideoUid -> listOf(pkgVideo)
                uidVideo -> listOf(pkgVideo)
                else -> emptyList()
            }
        }
        fun secondaryInput(activeUids: List<Int>, nowMs: Long) = ActiveAudioUidSelector.Input(
            isCasting = true,
            engineMode = CaptureEngineMode.WIRELESS_DEBUG,
            scopeMode = CaptureScopeMode.SINGLE_APP,
            sourceMode = "app",
            globalAutoDetectEnabled = true,
            currentSelectedPackage = pkgMusic,
            currentSelectedUid = secondaryMusicUid,
            selfPackage = pkgSelf,
            selfUid = secondarySelfUid,
            favoriteSources = favorites,
            activeMediaUids = activeUids,
            nowMs = nowMs,
        )

        secondarySelector.onHeartbeat(secondaryInput(listOf(secondaryMusicUid), nowMs = 0L), secondaryResolver)
        for (t in listOf(500L, 1_000L, 1_500L, 2_000L)) {
            assertEquals(
                ActiveAudioUidSelector.Decision.Skip("no_eligible_candidate"),
                secondarySelector.onHeartbeat(secondaryInput(listOf(secondaryMusicUid, uidVideo), nowMs = t), secondaryResolver),
            )
        }
        secondarySelector.onHeartbeat(secondaryInput(listOf(secondaryMusicUid, workProfileVideoUid), nowMs = 2_500L), secondaryResolver)
        secondarySelector.onHeartbeat(secondaryInput(listOf(secondaryMusicUid, workProfileVideoUid), nowMs = 3_000L), secondaryResolver)
        assertEquals(
            ActiveAudioUidSelector.Decision.SwitchTo(workProfileVideoUid, pkgVideo),
            secondarySelector.onHeartbeat(secondaryInput(listOf(secondaryMusicUid, workProfileVideoUid), nowMs = 3_500L), secondaryResolver),
        )
    }
}
