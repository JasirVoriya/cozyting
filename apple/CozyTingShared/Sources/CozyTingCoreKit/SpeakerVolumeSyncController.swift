import Foundation

/// Outcome of reconciling speaker-reported `volume_now` values from L1 `EngineStats` into UI slider state.
public struct SpeakerVolumeSyncResult: Sendable, Equatable {
    public let updatedSpeakerVolumes: [String: Int]
    public let newMasterVolume: Int?

    public init(updatedSpeakerVolumes: [String: Int] = [:], newMasterVolume: Int? = nil) {
        self.updatedSpeakerVolumes = updatedSpeakerVolumes
        self.newMasterVolume = newMasterVolume
    }

    public var hasChanges: Bool {
        !updatedSpeakerVolumes.isEmpty || newMasterVolume != nil
    }
}

/// Pure, unit-testable reverse-volume sync state machine (1:1 parity with Android `SpeakerVolumeSyncController`).
///
/// Consumes L1 `ReceiverStats.volumeNow` so external speaker volume adjustments (XiaoAi voice / hardware buttons)
/// update individual and group sliders without jitter or snap-back:
/// - Only consumes selected speakers currently in `.streaming` and not `isExternallyTakenOver`.
/// - Pauses all reverse writes while dragging the master slider or showing a high-volume confirmation prompt.
/// - Skips any speaker whose slider is currently being dragged (and defers master recalculation during drag).
/// - Applies a short grace window (default 2.5s) after local `setVolume` commands so stale in-flight stats frames
///   do not bounce sliders backward; releases the window immediately once the speaker echoes the target volume.
/// - Recalculates master volume as the rounded mean of selected speakers' effective volumes whenever at least one
///   selected speaker changes externally.
public struct SpeakerVolumeSyncController: Sendable, Equatable {
    public static let defaultGraceWindowSeconds: TimeInterval = 2.5

    private struct PendingCommand: Sendable, Equatable {
        let targetVolume: Int
        let sentAt: TimeInterval
    }

    public let graceWindowSeconds: TimeInterval
    private var pendingByIP: [String: PendingCommand] = [:]

    public init(graceWindowSeconds: TimeInterval = defaultGraceWindowSeconds) {
        self.graceWindowSeconds = graceWindowSeconds
    }

    public mutating func recordLocalCommand(ip: String, targetVolume: Int, now: TimeInterval) {
        let clean = ip.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        pendingByIP[clean] = PendingCommand(
            targetVolume: min(max(targetVolume, 0), 100),
            sentAt: now
        )
    }

    public mutating func recordLocalGroupCommand(speakerTargets: [String: Int], now: TimeInterval) {
        for (ip, volume) in speakerTargets {
            recordLocalCommand(ip: ip, targetVolume: volume, now: now)
        }
    }

    public mutating func clearSpeaker(ip: String) {
        pendingByIP.removeValue(forKey: ip.trimmingCharacters(in: .whitespacesAndNewlines))
    }

    public mutating func reset() {
        pendingByIP.removeAll()
    }

    public mutating func reconcile(
        isCasting: Bool,
        selectedSpeakerIds: [String],
        receivers: [ReceiverStats],
        currentMasterVolume: Int,
        currentSpeakerVolumes: [String: Int],
        isDraggingMaster: Bool,
        draggingSpeakerIds: Set<String>,
        isVolumeConfirmPending: Bool,
        now: TimeInterval
    ) -> SpeakerVolumeSyncResult {
        guard isCasting, !selectedSpeakerIds.isEmpty else {
            return SpeakerVolumeSyncResult()
        }

        var selectedOrdered: [String] = []
        var selectedSet: Set<String> = []
        for raw in selectedSpeakerIds {
            let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            if !clean.isEmpty && selectedSet.insert(clean).inserted {
                selectedOrdered.append(clean)
            }
        }
        guard !selectedOrdered.isEmpty else {
            return SpeakerVolumeSyncResult()
        }

        pendingByIP = pendingByIP.filter { selectedSet.contains($0.key) }

        guard !isDraggingMaster && !isVolumeConfirmPending else {
            return SpeakerVolumeSyncResult()
        }

        var receiverByIP: [String: ReceiverStats] = [:]
        for r in receivers {
            let clean = r.ip.trimmingCharacters(in: .whitespacesAndNewlines)
            if !clean.isEmpty {
                receiverByIP[clean] = r
            }
        }

        let clampedMaster = min(max(currentMasterVolume, 0), 100)
        var effectiveVolumes: [String: Int] = [:]
        for id in selectedOrdered {
            effectiveVolumes[id] = min(max(currentSpeakerVolumes[id] ?? clampedMaster, 0), 100)
        }

        var changedSpeakers: [String: Int] = [:]
        for id in selectedOrdered {
            if draggingSpeakerIds.contains(id) { continue }
            guard let stat = receiverByIP[id] else { continue }
            guard !stat.isExternallyTakenOver, stat.uiState == .streaming else { continue }
            guard let rawVol = stat.volumeNow else { continue }
            let reported = min(max(Int(rawVol), 0), 100)

            if let pending = pendingByIP[id] {
                if reported == pending.targetVolume {
                    pendingByIP.removeValue(forKey: id)
                } else if (now - pending.sentAt) < graceWindowSeconds {
                    continue
                } else {
                    pendingByIP.removeValue(forKey: id)
                }
            }

            let current = effectiveVolumes[id] ?? clampedMaster
            if reported != current {
                effectiveVolumes[id] = reported
                changedSpeakers[id] = reported
            }
        }

        guard !changedSpeakers.isEmpty else {
            return SpeakerVolumeSyncResult()
        }

        let nextMaster: Int?
        if !draggingSpeakerIds.isEmpty {
            nextMaster = nil
        } else {
            let sum = effectiveVolumes.values.reduce(0, +)
            let average = min(max(Int((Double(sum) / Double(effectiveVolumes.count)).rounded()), 0), 100)
            nextMaster = (average != clampedMaster) ? average : nil
        }

        return SpeakerVolumeSyncResult(
            updatedSpeakerVolumes: changedSpeakers,
            newMasterVolume: nextMaster
        )
    }
}
