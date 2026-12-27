import Foundation
import Testing
@testable import CozyTingCoreKit

@Suite("Master Volume One-Tap Mute & Auto-Connect Policy Tests")
struct MasterVolumeMuteAndAutoConnectTests {
    @Test("One-tap mute captures multi-speaker snapshot and restores each speaker independently")
    func muteAndRestoreMultiSpeakerSnapshot() {
        var state = MasterVolumeMuteState()
        let speakers = ["192.0.2.10", "192.0.2.11"]
        let currentVolumes = ["192.0.2.10": 42, "192.0.2.11": 55]

        let muteAction = state.toggle(
            currentMaster: 48,
            selectedSpeakerIds: speakers,
            speakerVolumes: currentVolumes,
            guardEnabled: true,
            safeLimit: 60
        )
        #expect(state.isMuted == true)
        #expect(muteAction == .applyMute(
            targetMasterVolume: 0,
            speakerTargets: ["192.0.2.10": 0, "192.0.2.11": 0],
            snapshot: MasterVolumeMuteSnapshot(masterVolume: 48, speakerVolumes: currentVolumes)
        ))

        let unmuteAction = state.toggle(
            currentMaster: 0,
            selectedSpeakerIds: speakers,
            speakerVolumes: ["192.0.2.10": 0, "192.0.2.11": 0],
            guardEnabled: true,
            safeLimit: 60
        )
        #expect(state.isMuted == false)
        #expect(unmuteAction == .applyUnmute(
            targetMasterVolume: 48,
            speakerTargets: currentVolumes,
            confirmedHighVolume: false
        ))
    }

    @Test("Unmute crossing high-volume safeLimit requires confirmation before restoring")
    func unmuteHighVolumeRequiresConfirmation() {
        var state = MasterVolumeMuteState()
        let speakers = ["192.0.2.10", "192.0.2.11"]
        let preMute = ["192.0.2.10": 75, "192.0.2.11": 40]

        _ = state.toggle(
            currentMaster: 55,
            selectedSpeakerIds: speakers,
            speakerVolumes: preMute,
            guardEnabled: true,
            safeLimit: 60
        )
        #expect(state.isMuted == true)

        let unmuteAttempt = state.toggle(
            currentMaster: 0,
            selectedSpeakerIds: speakers,
            speakerVolumes: ["192.0.2.10": 0, "192.0.2.11": 0],
            guardEnabled: true,
            safeLimit: 60
        )
        // Speaker A was 75% > 60% so confirmation must be required while staying muted
        #expect(state.isMuted == true)
        #expect(unmuteAttempt == .requireConfirmUnmute(
            currentMasterVolume: 0,
            confirmDisplayTargetVolume: 75,
            targetMasterVolume: 55,
            speakerTargets: preMute,
            safeLimit: 60
        ))

        let confirmed = state.confirmUnmute(targetMasterVolume: 55, speakerTargets: preMute)
        #expect(state.isMuted == false)
        #expect(confirmed == .applyUnmute(
            targetMasterVolume: 55,
            speakerTargets: preMute,
            confirmedHighVolume: true
        ))
    }

    @Test("Zero-volume edge case unmutes to safe default 20% and positive slider adjustment exits mute")
    func zeroVolumeFallbackAndManualExitMute() {
        var state = MasterVolumeMuteState()
        #expect(state.isEffectivelyMuted(
            currentMaster: 0,
            selectedSpeakerIds: ["192.0.2.10"],
            speakerVolumes: ["192.0.2.10": 0]
        ))

        let unmuteZero = state.toggle(
            currentMaster: 0,
            selectedSpeakerIds: ["192.0.2.10"],
            speakerVolumes: ["192.0.2.10": 0],
            guardEnabled: true,
            safeLimit: 60
        )
        #expect(unmuteZero == .applyUnmute(
            targetMasterVolume: 20,
            speakerTargets: ["192.0.2.10": 20],
            confirmedHighVolume: false
        ))

        _ = state.toggle(
            currentMaster: 45,
            selectedSpeakerIds: ["192.0.2.10"],
            speakerVolumes: ["192.0.2.10": 45],
            guardEnabled: true,
            safeLimit: 60
        )
        #expect(state.isMuted == true)
        state.onVolumeAdjusted(to: 15)
        #expect(state.isMuted == false)
        #expect(state.snapshot == nil)
    }

    @Test("Standby mute clears when casting starts with an audible speaker and stays muted if all speakers are 0%")
    func standbyMuteSyncOnCastStart() {
        var state = MasterVolumeMuteState()

        // Mute while in standby (no active speakers)
        _ = state.toggle(
            currentMaster: 45,
            selectedSpeakerIds: [],
            speakerVolumes: ["192.0.2.10": 52, "192.0.2.11": 0],
            guardEnabled: true,
            safeLimit: 60
        )
        #expect(state.isMuted == true)

        // Starting cast to a speaker saved at 0% keeps muted state intact
        let clearedZero = state.onCastSpeakersActivated(
            speakerIds: ["192.0.2.11"],
            currentMaster: 0,
            speakerVolumes: ["192.0.2.11": 0]
        )
        #expect(clearedZero == false)
        #expect(state.isMuted == true)

        // Starting cast to a speaker saved at 52% clears stale standby mute & snapshot
        let clearedAudible = state.onCastSpeakersActivated(
            speakerIds: ["192.0.2.10"],
            currentMaster: 0,
            speakerVolumes: ["192.0.2.10": 52]
        )
        #expect(clearedAudible == true)
        #expect(state.isMuted == false)
        #expect(state.snapshot == nil)

        // Next tap mutes the audible speaker instead of restoring the old standby snapshot
        let nextAction = state.toggle(
            currentMaster: 0,
            selectedSpeakerIds: ["192.0.2.10"],
            speakerVolumes: ["192.0.2.10": 52],
            guardEnabled: true,
            safeLimit: 60
        )
        #expect(nextAction == .applyMute(
            targetMasterVolume: 0,
            speakerTargets: ["192.0.2.10": 0],
            snapshot: MasterVolumeMuteSnapshot(masterVolume: 52, speakerVolumes: ["192.0.2.10": 52])
        ))
    }

    @Test("Auto-connect guard enforces default-OFF, manual local stop suppression, single attempt, and cold-start first discovery")
    func autoConnectGuardBoundaries() {
        var controller = AutoConnectSessionController()

        // Setting disabled -> skip
        let disabled = controller.evaluateOnSessionEntry(AutoConnectEvaluationInput(
            settingEnabled: false,
            isCasting: false,
            restorableSpeakerIds: ["192.0.2.10"],
            hasAnyCachedCastableDevices: true,
            hasLastSelectedSpeakerIds: true,
            hasValidAudioSource: true
        ))
        #expect(disabled == .skip(.settingDisabled))

        // Cold start with empty cache -> defer once until first discovery
        controller.beginFreshStandbySession()
        let deferred = controller.evaluateOnSessionEntry(AutoConnectEvaluationInput(
            settingEnabled: true,
            isCasting: false,
            restorableSpeakerIds: [],
            hasAnyCachedCastableDevices: false,
            hasLastSelectedSpeakerIds: true,
            hasValidAudioSource: true
        ))
        #expect(deferred == .deferUntilFirstDiscovery)

        // First discovery finds target -> auto-connect once
        let triggered = controller.evaluateAfterFirstDiscovery(AutoConnectEvaluationInput(
            settingEnabled: true,
            isCasting: false,
            restorableSpeakerIds: ["192.0.2.10"],
            hasAnyCachedCastableDevices: true,
            hasLastSelectedSpeakerIds: true,
            hasValidAudioSource: true
        ))
        #expect(triggered == .autoConnect(speakerIds: ["192.0.2.10"]))

        // Subsequent discovery in same session must not loop
        let noLoop = controller.evaluateAfterFirstDiscovery(AutoConnectEvaluationInput(
            settingEnabled: true,
            isCasting: false,
            restorableSpeakerIds: ["192.0.2.10"],
            hasAnyCachedCastableDevices: true,
            hasLastSelectedSpeakerIds: true,
            hasValidAudioSource: true
        ))
        #expect(noLoop == .skip(.alreadyAttemptedInSession))

        // Manual stop to local playback suppresses even a fresh session entry
        controller.onManualLocalPlaybackStop()
        controller.beginFreshStandbySession()
        let suppressed = controller.evaluateOnSessionEntry(AutoConnectEvaluationInput(
            settingEnabled: true,
            isCasting: false,
            restorableSpeakerIds: ["192.0.2.10"],
            hasAnyCachedCastableDevices: true,
            hasLastSelectedSpeakerIds: true,
            hasValidAudioSource: true
        ))
        #expect(suppressed == .skip(.suppressedAfterManualLocalPlayback))

        // Manual start cast clears suppression for future sessions
        controller.onUserStartedCast()
        controller.beginFreshStandbySession()
        let restored = controller.evaluateOnSessionEntry(AutoConnectEvaluationInput(
            settingEnabled: true,
            isCasting: false,
            restorableSpeakerIds: ["192.0.2.10"],
            hasAnyCachedCastableDevices: true,
            hasLastSelectedSpeakerIds: true,
            hasValidAudioSource: true
        ))
        #expect(restored == .autoConnect(speakerIds: ["192.0.2.10"]))
    }
}
