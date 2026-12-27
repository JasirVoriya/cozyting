import Foundation

public enum AutoConnectSkipReason: Sendable, Equatable {
    case settingDisabled
    case notStandby
    case suppressedAfterManualLocalPlayback
    case alreadyAttemptedInSession
    case noRestorableSpeakers
    case missingOrStoppedAudioSource
}

public enum AutoConnectDecision: Sendable, Equatable {
    case autoConnect(speakerIds: [String])
    case deferUntilFirstDiscovery
    case skip(AutoConnectSkipReason)
}

public struct AutoConnectEvaluationInput: Sendable, Equatable {
    public let settingEnabled: Bool
    public let isCasting: Bool
    public let restorableSpeakerIds: [String]
    public let hasAnyCachedCastableDevices: Bool
    public let hasLastSelectedSpeakerIds: Bool
    public let hasValidAudioSource: Bool

    public init(
        settingEnabled: Bool,
        isCasting: Bool,
        restorableSpeakerIds: [String],
        hasAnyCachedCastableDevices: Bool,
        hasLastSelectedSpeakerIds: Bool,
        hasValidAudioSource: Bool
    ) {
        self.settingEnabled = settingEnabled
        self.isCasting = isCasting
        self.restorableSpeakerIds = restorableSpeakerIds
        self.hasAnyCachedCastableDevices = hasAnyCachedCastableDevices
        self.hasLastSelectedSpeakerIds = hasLastSelectedSpeakerIds
        self.hasValidAudioSource = hasValidAudioSource
    }
}

/// Pure, unit-testable guard state machine for opt-in "Auto-connect last speaker on open"
/// (1:1 aligned with Android `AutoConnectLastSpeakersPolicy.SessionController`).
public struct AutoConnectSessionController: Sendable, Equatable {
    public private(set) var suppressedAfterManualLocalStop: Bool = false
    public private(set) var attemptedInCurrentSession: Bool = false
    public private(set) var awaitingFirstDiscovery: Bool = false

    public init() {}

    public mutating func onManualLocalPlaybackStop() {
        suppressedAfterManualLocalStop = true
        attemptedInCurrentSession = true
        awaitingFirstDiscovery = false
    }

    public mutating func onUserStartedCast() {
        suppressedAfterManualLocalStop = false
        attemptedInCurrentSession = true
        awaitingFirstDiscovery = false
    }

    public mutating func beginFreshStandbySession() {
        attemptedInCurrentSession = false
        awaitingFirstDiscovery = false
    }

    public mutating func evaluateOnSessionEntry(_ input: AutoConnectEvaluationInput) -> AutoConnectDecision {
        if let reason = firstBlockingReason(input) {
            if reason != .notStandby && reason != .settingDisabled {
                attemptedInCurrentSession = true
            }
            awaitingFirstDiscovery = false
            return .skip(reason)
        }
        if input.restorableSpeakerIds.isEmpty {
            if !input.hasAnyCachedCastableDevices && input.hasLastSelectedSpeakerIds {
                awaitingFirstDiscovery = true
                return .deferUntilFirstDiscovery
            }
            attemptedInCurrentSession = true
            awaitingFirstDiscovery = false
            return .skip(.noRestorableSpeakers)
        }
        attemptedInCurrentSession = true
        awaitingFirstDiscovery = false
        return .autoConnect(speakerIds: input.restorableSpeakerIds)
    }

    public mutating func evaluateAfterFirstDiscovery(_ input: AutoConnectEvaluationInput) -> AutoConnectDecision {
        guard awaitingFirstDiscovery else {
            return .skip(.alreadyAttemptedInSession)
        }
        awaitingFirstDiscovery = false
        if let reason = firstBlockingReason(input) {
            attemptedInCurrentSession = true
            return .skip(reason)
        }
        guard !input.restorableSpeakerIds.isEmpty else {
            attemptedInCurrentSession = true
            return .skip(.noRestorableSpeakers)
        }
        attemptedInCurrentSession = true
        return .autoConnect(speakerIds: input.restorableSpeakerIds)
    }

    public mutating func reset() {
        suppressedAfterManualLocalStop = false
        attemptedInCurrentSession = false
        awaitingFirstDiscovery = false
    }

    private func firstBlockingReason(_ input: AutoConnectEvaluationInput) -> AutoConnectSkipReason? {
        if !input.settingEnabled { return .settingDisabled }
        if input.isCasting { return .notStandby }
        if suppressedAfterManualLocalStop { return .suppressedAfterManualLocalPlayback }
        if attemptedInCurrentSession { return .alreadyAttemptedInSession }
        if !input.hasValidAudioSource { return .missingOrStoppedAudioSource }
        return nil
    }
}
