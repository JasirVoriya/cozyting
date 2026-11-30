import CozyTingCoreKit
import Foundation

/// Monitors Core Audio `kAudioProcessPropertyIsRunningOutput` via shared event-driven
/// `AudioProcessMonitor` HAL listeners and drives debounced, whitelisted auto-detection + live hot-switching (`M6`, `P1-1`, `P1-10`).
@MainActor
public final class AudioSourceAutoDetector {
    private var policy = AudioSourceAutoDetectPolicy(debounceSeconds: 0.7, manualCooldownSeconds: 4.0)
    private let processMonitor: AudioProcessMonitor
    @ObservationIgnoredShim private var _unused = false
    nonisolated(unsafe) private var monitorObserverID: UUID?
    private var debounceFollowUpTask: Task<Void, Never>?
    private var isStarted = false
    private var isEvaluating = false

    private let onDetectedBundle: @MainActor (String) async -> Void
    private let favoritesProvider: @MainActor () -> [FavoriteAudioSource]
    private let currentBundleProvider: @MainActor () -> String?
    private let enabledProvider: @MainActor () -> Bool

    public init(
        processMonitor: AudioProcessMonitor = .shared,
        favoritesProvider: @escaping @MainActor () -> [FavoriteAudioSource],
        currentBundleProvider: @escaping @MainActor () -> String?,
        enabledProvider: @escaping @MainActor () -> Bool,
        onDetectedBundle: @escaping @MainActor (String) async -> Void
    ) {
        self.processMonitor = processMonitor
        self.favoritesProvider = favoritesProvider
        self.currentBundleProvider = currentBundleProvider
        self.enabledProvider = enabledProvider
        self.onDetectedBundle = onDetectedBundle
    }

    deinit {
        debounceFollowUpTask?.cancel()
        if let id = monitorObserverID {
            processMonitor.removeObserver(id)
        }
    }

    public func start() {
        guard !isStarted else { return }
        isStarted = true
        let id = processMonitor.addObserver { [weak self] activeBundles in
            Task { @MainActor [weak self] in
                await self?.evaluateSnapshot(activeBundles)
            }
        }
        monitorObserverID = id
    }

    public func stop() {
        guard isStarted else { return }
        isStarted = false
        debounceFollowUpTask?.cancel()
        debounceFollowUpTask = nil
        if let id = monitorObserverID {
            processMonitor.removeObserver(id)
            monitorObserverID = nil
        }
        policy.reset()
    }

    public func recordManualSelection(bundleIdentifier: String) {
        policy.recordManualSelection(bundleIdentifier: bundleIdentifier, at: ProcessInfo.processInfo.systemUptime)
    }

    /// Evaluates the latest shared `AudioProcessMonitor` snapshot with re-entrancy protection (`P1-10`).
    public func sampleOnce() async {
        let outputting = processMonitor.currentActiveOutputBundleIdentifiers()
        await evaluateSnapshot(outputting)
    }

    private func evaluateSnapshot(_ outputting: Set<String>) async {
        guard isStarted, !isEvaluating else { return }
        isEvaluating = true
        defer { isEvaluating = false }

        guard enabledProvider() else {
            debounceFollowUpTask?.cancel()
            debounceFollowUpTask = nil
            policy.reset()
            return
        }
        let favorites = favoritesProvider()
        guard favorites.contains(where: \.autoDetectEnabled) else {
            debounceFollowUpTask?.cancel()
            debounceFollowUpTask = nil
            return
        }

        let currentBundle = currentBundleProvider()
        let now = ProcessInfo.processInfo.systemUptime
        if let targetBundle = policy.evaluate(
            activeOutputBundles: outputting,
            favorites: favorites,
            currentBundleID: currentBundle,
            globalEnabled: true,
            now: now
        ) {
            debounceFollowUpTask?.cancel()
            debounceFollowUpTask = nil
            await onDetectedBundle(targetBundle)
            return
        }

        // Schedule a single one-shot debounce follow-up ONLY when an eligible whitelisted
        // non-current candidate is actively outputting audio; zero idle timers otherwise.
        let normalizedCurrent = currentBundle?.lowercased()
        let normalizedActive = Set(outputting.map { $0.lowercased() })
        let hasPendingCandidate = favorites.contains { fav in
            guard fav.autoDetectEnabled else { return false }
            let lower = fav.bundleIdentifier.lowercased()
            return lower != normalizedCurrent && normalizedActive.contains(lower)
        }

        if hasPendingCandidate {
            if debounceFollowUpTask == nil {
                debounceFollowUpTask = Task { @MainActor [weak self] in
                    try? await Task.sleep(for: .milliseconds(800))
                    guard let self, !Task.isCancelled else { return }
                    self.debounceFollowUpTask = nil
                    await self.sampleOnce()
                }
            }
        } else {
            debounceFollowUpTask?.cancel()
            debounceFollowUpTask = nil
        }
    }
}

@propertyWrapper
private struct ObservationIgnoredShim<Value> {
    var wrappedValue: Value
    init(wrappedValue: Value) { self.wrappedValue = wrappedValue }
}
