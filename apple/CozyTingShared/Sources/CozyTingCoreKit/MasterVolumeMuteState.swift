import Foundation

/// Pre-mute volume snapshot capturing both master volume and per-speaker independent volumes.
public struct MasterVolumeMuteSnapshot: Sendable, Equatable {
    public let masterVolume: Int
    public let speakerVolumes: [String: Int]

    public init(masterVolume: Int, speakerVolumes: [String: Int]) {
        self.masterVolume = min(max(masterVolume, 0), 100)
        self.speakerVolumes = speakerVolumes.mapValues { min(max($0, 0), 100) }
    }
}

/// Outcome of toggling one-tap master mute.
public enum MasterVolumeMuteAction: Sendable, Equatable {
    case applyMute(
        targetMasterVolume: Int,
        speakerTargets: [String: Int],
        snapshot: MasterVolumeMuteSnapshot
    )
    case applyUnmute(
        targetMasterVolume: Int,
        speakerTargets: [String: Int],
        confirmedHighVolume: Bool
    )
    case requireConfirmUnmute(
        currentMasterVolume: Int,
        confirmDisplayTargetVolume: Int,
        targetMasterVolume: Int,
        speakerTargets: [String: Int],
        safeLimit: Int
    )
}

/// Pure, unit-testable state machine for one-tap master volume mute / restore (1:1 Android parity).
///
/// - Muting snapshots master volume and every selected speaker's individual volume, then sets `0%`.
/// - Unmuting restores each selected speaker's independent snapshot (and master volume).
/// - Zero-volume edge case with no positive snapshot restores to `defaultSafeUnmuteVolume` (`20%`, bounded by `safeLimit`).
/// - Restoring across `safeLimit` delegates to L1 `CozyTingCoreBridge.evaluateVolumeGuard` and requires confirmation.
/// - Adjusting volume to `> 0` via slider, scroll wheel, or volume keys automatically exits muted state.
public struct MasterVolumeMuteState: Sendable, Equatable {
    public static let defaultSafeUnmuteVolume = 20

    public private(set) var isMuted: Bool = false
    public private(set) var snapshot: MasterVolumeMuteSnapshot? = nil

    public init(isMuted: Bool = false, snapshot: MasterVolumeMuteSnapshot? = nil) {
        self.isMuted = isMuted
        self.snapshot = snapshot
    }

    public func safeFallbackVolume(guardEnabled: Bool, safeLimit: Int) -> Int {
        let limit = VolumeGuardPolicy.snapSafeLimit(safeLimit)
        let base = min(max(Self.defaultSafeUnmuteVolume, 1), 100)
        return guardEnabled ? min(base, limit) : base
    }

    public func isEffectivelyMuted(
        currentMaster: Int,
        selectedSpeakerIds: [String],
        speakerVolumes: [String: Int]
    ) -> Bool {
        if isMuted { return true }
        let master = min(max(currentMaster, 0), 100)
        if master > 0 { return false }
        return selectedSpeakerIds.allSatisfy { id in
            min(max(speakerVolumes[id] ?? master, 0), 100) <= 0
        }
    }

    public mutating func toggle(
        currentMaster: Int,
        selectedSpeakerIds: [String],
        speakerVolumes: [String: Int],
        guardEnabled: Bool,
        safeLimit: Int
    ) -> MasterVolumeMuteAction {
        let master = min(max(currentMaster, 0), 100)
        if !isEffectivelyMuted(
            currentMaster: master,
            selectedSpeakerIds: selectedSpeakerIds,
            speakerVolumes: speakerVolumes
        ) {
            var capturedSpeakers: [String: Int] = [:]
            for id in selectedSpeakerIds {
                capturedSpeakers[id] = min(max(speakerVolumes[id] ?? master, 0), 100)
            }
            let capturedMaster: Int = {
                if master > 0 { return master }
                if let firstPositive = selectedSpeakerIds.compactMap({ capturedSpeakers[$0] }).first(where: { $0 > 0 }) {
                    return firstPositive
                }
                return safeFallbackVolume(guardEnabled: guardEnabled, safeLimit: safeLimit)
            }()
            let snap = MasterVolumeMuteSnapshot(
                masterVolume: capturedMaster,
                speakerVolumes: capturedSpeakers
            )
            self.isMuted = true
            self.snapshot = snap
            var muteTargets: [String: Int] = [:]
            for id in selectedSpeakerIds {
                muteTargets[id] = 0
            }
            return .applyMute(
                targetMasterVolume: 0,
                speakerTargets: muteTargets,
                snapshot: snap
            )
        }

        let fallback = safeFallbackVolume(guardEnabled: guardEnabled, safeLimit: safeLimit)
        let restoreMaster: Int = {
            if let snap = snapshot, snap.masterVolume > 0 {
                return min(max(snap.masterVolume, 0), 100)
            }
            return fallback
        }()

        var restoreSpeakers: [String: Int] = [:]
        if let snap = snapshot {
            for id in selectedSpeakerIds {
                if let saved = snap.speakerVolumes[id] {
                    restoreSpeakers[id] = min(max(saved, 0), 100)
                } else {
                    restoreSpeakers[id] = restoreMaster
                }
            }
            if !restoreSpeakers.isEmpty && restoreSpeakers.values.allSatisfy({ $0 <= 0 }) {
                for id in selectedSpeakerIds {
                    restoreSpeakers[id] = restoreMaster
                }
            }
        } else {
            for id in selectedSpeakerIds {
                restoreSpeakers[id] = restoreMaster
            }
        }

        if guardEnabled {
            let normalizedLimit = VolumeGuardPolicy.snapSafeLimit(safeLimit)
            var requiredLimit: Int?

            if let decision = try? CozyTingCoreBridge.evaluateVolumeGuard(
                enabled: true,
                safeLimit: Int32(normalizedLimit),
                currentVolume: Int32(master),
                targetVolume: Int32(restoreMaster)
            ), case let .requireConfirm(_, _, limit) = decision {
                requiredLimit = limit
            }

            if requiredLimit == nil {
                for id in selectedSpeakerIds {
                    let cur = min(max(speakerVolumes[id] ?? master, 0), 100)
                    let target = restoreSpeakers[id] ?? restoreMaster
                    if let decision = try? CozyTingCoreBridge.evaluateVolumeGuard(
                        enabled: true,
                        safeLimit: Int32(normalizedLimit),
                        currentVolume: Int32(cur),
                        targetVolume: Int32(target)
                    ), case let .requireConfirm(_, _, limit) = decision {
                        requiredLimit = limit
                        break
                    }
                }
            }

            if let limit = requiredLimit {
                let peak = max(restoreMaster, restoreSpeakers.values.max() ?? restoreMaster)
                return .requireConfirmUnmute(
                    currentMasterVolume: master,
                    confirmDisplayTargetVolume: peak,
                    targetMasterVolume: restoreMaster,
                    speakerTargets: restoreSpeakers,
                    safeLimit: limit
                )
            }
        }

        self.isMuted = false
        self.snapshot = nil
        return .applyUnmute(
            targetMasterVolume: restoreMaster,
            speakerTargets: restoreSpeakers,
            confirmedHighVolume: false
        )
    }

    public mutating func confirmUnmute(
        targetMasterVolume: Int,
        speakerTargets: [String: Int]
    ) -> MasterVolumeMuteAction {
        self.isMuted = false
        self.snapshot = nil
        return .applyUnmute(
            targetMasterVolume: min(max(targetMasterVolume, 0), 100),
            speakerTargets: speakerTargets.mapValues { min(max($0, 0), 100) },
            confirmedHighVolume: true
        )
    }

    public mutating func onVolumeAdjusted(to newVolume: Int) {
        if min(max(newVolume, 0), 100) > 0 && (isMuted || snapshot != nil) {
            isMuted = false
            snapshot = nil
        }
    }

    /// Clears stale standby mute state when casting starts (or adds speakers) with any audible speaker volume > 0%.
    @discardableResult
    public mutating func onCastSpeakersActivated(
        speakerIds: [String],
        currentMaster: Int,
        speakerVolumes: [String: Int]
    ) -> Bool {
        guard isMuted || snapshot != nil else { return false }
        let fallbackMaster = min(max(currentMaster, 0), 100)
        let anyAudible = speakerIds.contains { id in
            min(max(speakerVolumes[id] ?? fallbackMaster, 0), 100) > 0
        }
        if anyAudible {
            isMuted = false
            snapshot = nil
            return true
        }
        return false
    }

    public mutating func reset() {
        isMuted = false
        snapshot = nil
    }
}
