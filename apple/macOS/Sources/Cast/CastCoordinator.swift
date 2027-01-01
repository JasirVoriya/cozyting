import AppKit
import CozyTingAudioKit
import CozyTingCoreKit
import CozyTingDesignKit
import Foundation
import Observation

/// Pending high-volume confirmation request surfaced by L1 `evaluateVolumeGuard`.
public struct PendingVolumeConfirmation: Sendable, Equatable, Identifiable {
    public let id = UUID()
    public let speakerID: String? // `nil` means master group volume
    public let currentVolume: Int
    public let targetVolume: Int
    public let safeLimit: Int
    public let restoreMasterVolume: Int?
    public let restoreSpeakerVolumes: [String: Int]?

    public init(
        speakerID: String?,
        currentVolume: Int,
        targetVolume: Int,
        safeLimit: Int,
        restoreMasterVolume: Int? = nil,
        restoreSpeakerVolumes: [String: Int]? = nil
    ) {
        self.speakerID = speakerID
        self.currentVolume = currentVolume
        self.targetVolume = targetVolume
        self.safeLimit = safeLimit
        self.restoreMasterVolume = restoreMasterVolume
        self.restoreSpeakerVolumes = restoreSpeakerVolumes
    }
}

/// Actionable, localized user-facing error banner displayed in the menu bar popover.
public struct CastErrorNotice: Sendable, Equatable {
    public enum Action: Sendable, Equatable {
        case none
        case launchAndCast(bundleIdentifier: String, appName: String, speakerIds: [String])
        case openAudioPermission
        case openFirewallSettings
        case openLocalNetworkSettings
        case openAccessibilitySettings
        case retryDiscovery
    }

    public let message: String
    public let action: Action

    public init(message: String, action: Action = .none) {
        self.message = message
        self.action = action
    }
}

/// Central `@MainActor` coordinator integrating L1 discovery, multi-speaker sync engine,
/// `ProcessTapAudioEngine`, 1 Hz stats polling, and volume / delay / source state.
///
/// All blocking L1 and Core Audio HAL calls execute on dedicated background queues,
/// keeping the macOS menu bar, popover, and settings/update windows strictly responsive.
@MainActor
@Observable
public final class CastCoordinator {
    public let preferences: PreferencesStore
    public let logManager: CozyTingLogManager
    public let discoveryClient: CozyTingDiscoveryClient
    public let audioEngine: ProcessTapAudioEngine
    public let sourceCatalog: AppSourceCatalog
    public let nowPlayingBridge: NowPlayingBridge

    // MARK: - Published UI State

    public private(set) var devices: [Device] = []
    public private(set) var isDiscovering: Bool = false
    public private(set) var isCasting: Bool = false
    public private(set) var isPaused: Bool = false
    public private(set) var isStandbyWaitingForAudio: Bool = false
    public private(set) var selectedSpeakerIds: [String] = []
    public private(set) var receiverStatsByIP: [String: ReceiverStats] = [:]
    public private(set) var engineStats: EngineStats?
    public private(set) var errorNotice: CastErrorNotice?
    public var lastError: String? { errorNotice?.message }
    public private(set) var activeSource: AudioSourceSelection?
    public private(set) var favoriteSources: [FavoriteAudioSource] = []
    public private(set) var autoDetectAudioSource: Bool = true
    public private(set) var autoConnectLastSpeakers: Bool = false
    public private(set) var manualDisconnectPlaybackAction: PostDisconnectPlaybackAction = .resumeLocal
    public private(set) var abnormalDisconnectPlaybackAction: PostDisconnectPlaybackAction = .pausePlayback
    public private(set) var hardwareVolumeKeysEnabled: Bool = false
    public private(set) var isMasterMuted: Bool = false
    public private(set) var lastSourceSwitchWasAuto: Bool = false
    public private(set) var activeWifiFrequencyMHz: Int32 = 0

    // Volume & Delay reactive mirrors of PreferencesStore
    public private(set) var masterVolume: Int
    public private(set) var speakerVolumes: [String: Int]
    public private(set) var delayMs: Int
    public private(set) var muteLocalAudio: Bool
    public private(set) var showAllDiscovered: Bool
    public private(set) var volumeGuardEnabled: Bool
    public private(set) var volumeGuardSafeLimit: Int
    public private(set) var authMode: AuthMode
    public private(set) var refFunction: String
    public private(set) var sourceMode: SourceMode
    public private(set) var themeMode: ThemeMode
    public private(set) var appLanguage: AppLanguage
    public private(set) var lastSelectedSpeakerIds: [String]
    public var pendingVolumeConfirmation: PendingVolumeConfirmation?
    public private(set) var availableUpdateBanner: UpdateDecision?
    public private(set) var hasUpdateBadge: Bool = false
    public private(set) var isPopoverVisible: Bool = false
    public private(set) var castSuccessCount: Int
    public private(set) var qqGroupNudgeDismissed: Bool
    public private(set) var hasCompletedDiscovery: Bool = false

    // MARK: - Internal Session Handles

    private var l1Engine: CozyTingEngine?
    private var sessionGeneration: UInt64 = 0
    private var externalTakeoverPauseLatched: Bool = false
    private var lastHandledTakeoverEpoch: UInt64 = 0
    private var transitionTailTask: Task<Void, Never>?
    private var statsPollingTask: Task<Void, Never>?
    private var connectTask: Task<Void, Never>?
    private var coldRetryTask: Task<Void, Never>?
    private var hasScheduledColdDiscoveryRetry: Bool = false
    private var lastDiscoveryUptime: TimeInterval = -.infinity
    private var updateService: UpdateService?
    private var autoDetector: AudioSourceAutoDetector?
    private var hardwareVolumeKeyInterceptor: HardwareVolumeKeyInterceptor?
    private var masterMuteState = MasterVolumeMuteState()
    private var speakerVolumeSync = SpeakerVolumeSyncController()
    private var isDraggingMasterVolume: Bool = false
    private var draggingSpeakerIds: Set<String> = []
    private var autoConnectController = AutoConnectSessionController()
    private var thisDeviceNameProvider: () -> String

    public init(
        preferences: PreferencesStore,
        logManager: CozyTingLogManager,
        discoveryClient: CozyTingDiscoveryClient = CozyTingDiscoveryClient(),
        thisDeviceNameProvider: @escaping () -> String = { "Mac" }
    ) {
        self.preferences = preferences
        self.logManager = logManager
        self.discoveryClient = discoveryClient
        self.audioEngine = ProcessTapAudioEngine(logger: logManager.runtimeLogger)
        self.sourceCatalog = AppSourceCatalog(preferences: preferences)
        self.nowPlayingBridge = NowPlayingBridge()
        self.thisDeviceNameProvider = thisDeviceNameProvider

        self.volumeGuardEnabled = preferences.volumeGuardEnabled
        self.volumeGuardSafeLimit = preferences.volumeGuardSafeLimit
        self.masterVolume = preferences.loadMasterVolumeForColdStart()
        self.speakerVolumes = preferences.loadSpeakerVolumesForColdStart()
        self.delayMs = preferences.delayMs
        self.muteLocalAudio = preferences.muteLocalAudio
        self.showAllDiscovered = preferences.showAllDiscovered
        self.authMode = preferences.authMode
        self.refFunction = preferences.refFunction
        self.sourceMode = preferences.sourceMode
        self.themeMode = preferences.themeMode
        self.appLanguage = preferences.appLanguage
        self.lastSelectedSpeakerIds = preferences.loadLastSelectedSpeakerIds()
        self.autoDetectAudioSource = preferences.autoDetectAudioSource
        self.autoConnectLastSpeakers = preferences.autoConnectLastSpeakers
        self.manualDisconnectPlaybackAction = preferences.manualDisconnectPlaybackAction
        self.abnormalDisconnectPlaybackAction = preferences.abnormalDisconnectPlaybackAction
        self.hardwareVolumeKeysEnabled = preferences.hardwareVolumeKeysEnabled
        self.castSuccessCount = preferences.castSuccessCount
        self.qqGroupNudgeDismissed = preferences.qqGroupNudgeDismissed
        self.refreshMasterMuteIndicator()

        self.sourceCatalog.refreshCatalog()
        self.favoriteSources = preferences.loadFavoriteAudioSources()
        self.activeSource = preferences.loadSelectedAudioSource()

        CozyTingCoreBridge.setVolumeGuardPolicy(
            enabled: volumeGuardEnabled,
            safeLimit: Int32(volumeGuardSafeLimit)
        )
        CozyTingCoreBridge.setAuthMode(authMode)

        // Hydrate initial list from cached devices immediately on cold start.
        let cached = preferences.loadCachedDevices()
        rebuildDeviceList(from: [makeThisDevice(selected: true)] + cached)

        self.autoDetector = AudioSourceAutoDetector(
            favoritesProvider: { [weak self] in self?.favoriteSources ?? [] },
            currentBundleProvider: { [weak self] in self?.activeSource?.bundleIdentifier },
            enabledProvider: { [weak self] in self?.autoDetectAudioSource ?? false },
            onDetectedBundle: { [weak self] bundleID in
                await self?.handleAutoDetectedAudioSource(bundleIdentifier: bundleID)
            }
        )
        if autoDetectAudioSource {
            self.autoDetector?.start()
        }

        self.hardwareVolumeKeyInterceptor = HardwareVolumeKeyInterceptor(
            isCastingProvider: { [weak self] in self?.isCasting ?? false },
            onVolumeStep: { [weak self] delta in
                await self?.stepMasterVolume(by: delta)
            }
        )
        if hardwareVolumeKeysEnabled {
            let started = self.hardwareVolumeKeyInterceptor?.setEnabled(true) ?? false
            if !started {
                self.hardwareVolumeKeysEnabled = false
                preferences.hardwareVolumeKeysEnabled = false
            }
        }

        // NowPlayingBridge polling is gated on `isCasting || isUISurfaceVisible` (P1-1).
        updateNowPlayingPollingState()
    }

    // MARK: - Computed Helpers

    public var visibleDevices: [Device] {
        DeviceDisplayFormatter.orderedDevices(
            devices,
            lastSelectedIds: lastSelectedSpeakerIds,
            showAllDiscovered: showAllDiscovered
        )
    }

    public var canRestoreLastSelection: Bool {
        guard !isCasting, !lastSelectedSpeakerIds.isEmpty else { return false }
        let availableIDs = Set(devices.filter { $0.kind != .thisDevice && $0.castable }.map(\.id))
        return lastSelectedSpeakerIds.contains { availableIDs.contains($0) }
    }

    public var currentLatencyPreset: LatencyPreset {
        LatencyPreset(delayMs: delayMs)
    }

    public var effectiveDelayMs: Int {
        currentLatencyPreset.effectiveDelayMs(wifiFrequencyMHz: activeWifiFrequencyMHz)
    }

    public var effectiveStartupRunwayAUs: Int {
        currentLatencyPreset.startupRunwayAUs(wifiFrequencyMHz: activeWifiFrequencyMHz)
    }

    public var restorableLastSpeakerCount: Int {
        let availableIDs = Set(devices.filter { $0.kind != .thisDevice && $0.castable }.map(\.id))
        return lastSelectedSpeakerIds.filter { availableIDs.contains($0) }.count
    }

    public var isActiveSourceRunning: Bool {
        guard let bid = activeSource?.bundleIdentifier, !bid.isEmpty else { return false }
        return sourceCatalog.isRunning(bundleIdentifier: bid)
    }

    public var hasCastableSpeakers: Bool {
        visibleDevices.contains { $0.kind != .thisDevice && $0.castable }
    }

    public var receiverAggregateState: ReceiverAggregateState {
        ReceiverAggregateState.evaluate(
            isCasting: isCasting,
            isPaused: isPaused,
            externalTakeoverPaused: engineStats?.isPausedByExternalTakeover ?? false,
            receivers: Array(receiverStatsByIP.values)
        )
    }

    public var shouldShowQQGroupHomeNudge: Bool {
        QQGroupNudgePolicy.shouldShowHomeNudge(
            castSuccessCount: castSuccessCount,
            qqGroupNudgeDismissed: qqGroupNudgeDismissed,
            isCasting: isCasting,
            hasUpdateBanner: availableUpdateBanner != nil
        )
    }

    public func dismissQQGroupHomeNudge() {
        qqGroupNudgeDismissed = true
        preferences.markQQGroupNudgeDismissed()
    }

    public func recordQQGroupInteraction() {
        dismissQQGroupHomeNudge()
    }

    public func clearError() {
        errorNotice = nil
    }

    // MARK: - Actionable Error Recovery

    public func performErrorAction(_ action: CastErrorNotice.Action) async {
        switch action {
        case .none:
            clearError()
        case let .launchAndCast(bundleID, _, speakerIds):
            clearError()
            let launched = await sourceCatalog.launchApplicationAndWait(bundleIdentifier: bundleID, timeoutSeconds: 5.0)
            let name = sourceCatalog.displayName(for: bundleID)
            guard launched else {
                errorNotice = CastErrorNotice(
                    message: CozyTingL10n.format(.errAppNotRunning, language: appLanguage, name),
                    action: .launchAndCast(bundleIdentifier: bundleID, appName: name, speakerIds: speakerIds)
                )
                return
            }
            let targetSelection = AudioSourceSelection(bundleIdentifier: bundleID, displayName: name)
            await enqueueTransition { [weak self] in
                guard let self else { return }
                if self.isCasting && self.l1Engine != nil {
                    // Already casting: seamlessly hot-switch to the newly launched app without dropping speakers.
                    await self.selectAudioSourceInternal(targetSelection, manual: true)
                    return
                }
                self.activeSource = targetSelection
                self.preferences.saveSelectedAudioSource(targetSelection)
                self.nowPlayingBridge.resetForSourceChange()
                self.refreshNowPlayingIfVisibleOrCasting()
                if !speakerIds.isEmpty {
                    var working = self.devices
                    for id in speakerIds {
                        if let transition = try? CozyTingCoreBridge.routeApply(
                            devices: working,
                            action: .check,
                            target: id
                        ) {
                            working = transition.state.devices
                        }
                    }
                    self.rebuildDeviceList(from: working)
                    self.selectedSpeakerIds = speakerIds
                    await self.startCastSessionInternal(speakerIds: speakerIds)
                }
            }
        case .openAudioPermission:
            Self.openSystemSettings("x-apple.systempreferences:com.apple.preference.security?Privacy_AudioCapture")
        case .openFirewallSettings:
            Self.openSystemSettings("x-apple.systempreferences:com.apple.Network-Settings.extension")
        case .openLocalNetworkSettings:
            Self.openSystemSettings("x-apple.systempreferences:com.apple.preference.security?Privacy_LocalNetwork")
        case .openAccessibilitySettings:
            HardwareVolumeKeyInterceptor.openAccessibilitySettings()
        case .retryDiscovery:
            clearError()
            await discoverDevices(manual: true)
        }
    }

    public static func openSystemSettings(_ urlString: String) {
        if let url = URL(string: urlString) {
            NSWorkspace.shared.open(url)
        }
    }

    // MARK: - LAN Discovery

    public func updateWifiFrequencyMHz(_ mhz: Int32) {
        activeWifiFrequencyMHz = mhz
    }

    public func refreshWifiFrequency() {
        let detected = WiFiFrequencyProbe.currentFrequencyMHz()
        activeWifiFrequencyMHz = detected
        logManager.runtimeLogger.info(tag: "WiFi", "Detected Wi-Fi band frequency=\(detected)MHz")
    }

    public func discoverDevicesIfStale(minInterval: TimeInterval = 30) async {
        guard !isDiscovering else { return }
        let elapsed = ProcessInfo.processInfo.systemUptime - lastDiscoveryUptime
        guard elapsed >= minInterval else { return }
        await discoverDevices(manual: false)
    }

    public func discoverDevices(manual: Bool, timeoutMs: Int32 = 1500) async {
        guard !isDiscovering else { return }
        isDiscovering = true
        defer { isDiscovering = false }

        let localIP = NetworkInterfaceHelper.primaryLocalIPv4()
        refreshWifiFrequency()
        let cachedForMerge: [Device] = manual ? [] : preferences.loadCachedDevices()
        logManager.castOpsLogger.record("DISCOVER start manual=\(manual) local_ip=\(localIP)")

        do {
            let result = try await discoveryClient.discover(
                localIP: localIP,
                timeoutMs: timeoutMs,
                cachedDevices: cachedForMerge,
                forceRefreshNames: manual
            )
            preferences.saveCachedDevices(result.cacheable)
            lastDiscoveryUptime = ProcessInfo.processInfo.systemUptime

            var incoming = result.merged
            if !selectedSpeakerIds.isEmpty {
                let incomingIDs = Set(incoming.map(\.id))
                for existing in devices where selectedSpeakerIds.contains(existing.id) && !incomingIDs.contains(existing.id) {
                    incoming.append(existing)
                }
            }

            if isCasting {
                let transition = try CozyTingCoreBridge.routeApply(
                    devices: devices,
                    action: .mergeDiscovered,
                    target: encodeDevicesJSON(incoming)
                )
                applyRouteState(transition.state)
            } else {
                rebuildDeviceList(from: [makeThisDevice(selected: true)] + incoming)
            }
            hasScheduledColdDiscoveryRetry = false
            hasCompletedDiscovery = true
            // Clear stale discovery errors once a scan succeeds.
            if case .openLocalNetworkSettings = errorNotice?.action {
                errorNotice = nil
            } else if case .retryDiscovery = errorNotice?.action {
                errorNotice = nil
            }
            logManager.castOpsLogger.record(
                "DISCOVER done manual=\(manual) fresh=\(result.freshCount) castable=\(result.castableCount) hidden=\(result.hiddenCount)"
            )
            if !isCasting {
                await maybeAutoConnectLastSpeakers(afterFirstDiscovery: true)
            }
        } catch {
            let raw = String(describing: error)
            logManager.runtimeLogger.warn(tag: "Discovery", "Discovery failed: \(raw)")

            let isLocalNetBlock = raw.contains("os error 65")
                || raw.localizedCaseInsensitiveContains("No route to host")
                || raw.localizedCaseInsensitiveContains("Operation not permitted")
                || raw.contains("os error 1")

            // On cold start while macOS Local Network prompt may still be visible, silently schedule
            // one delayed retry instead of immediately flashing an error banner.
            if !manual && isLocalNetBlock && !hasScheduledColdDiscoveryRetry {
                hasScheduledColdDiscoveryRetry = true
                coldRetryTask?.cancel()
                coldRetryTask = Task { [weak self] in
                    try? await Task.sleep(for: .milliseconds(2500))
                    guard let self, !Task.isCancelled else { return }
                    await self.discoverDevices(manual: false)
                }
                return
            }

            if isLocalNetBlock {
                errorNotice = CastErrorNotice(
                    message: CozyTingL10n.text(.errLocalNetwork, language: appLanguage),
                    action: .openLocalNetworkSettings
                )
            } else {
                errorNotice = CastErrorNotice(
                    message: formatFriendlyError(error),
                    action: .retryDiscovery
                )
            }
        }
    }

    /// Manually adds a speaker by IPv4 address for subnets where mDNS is restricted.
    @discardableResult
    public func addManualSpeaker(ip rawIP: String, name rawName: String = "") -> Bool {
        let ip = rawIP.trimmingCharacters(in: .whitespacesAndNewlines)
        guard NetworkInterfaceHelper.isValidIPv4(ip) else { return false }
        let name = rawName.trimmingCharacters(in: .whitespacesAndNewlines)
        let manualDevice = Device(
            id: ip,
            name: name.isEmpty ? ip : name,
            kind: .speaker,
            castable: true,
            selected: false,
            detail: "manual",
            protocol: .miplay
        )

        var updated = devices.filter { $0.id != ip }
        updated.append(manualDevice)
        rebuildDeviceList(from: updated)
        preferences.saveCachedDevices(updated.filter { $0.kind != .thisDevice })
        logManager.castOpsLogger.record("MANUAL_SPEAKER added ip=\(ip)")
        return true
    }

    // MARK: - Route Selection & Multi-Speaker Sync (Serialized w/ Generation Guard)

    private func enqueueTransition(_ operation: @escaping @MainActor () async -> Void) async {
        let previous = transitionTailTask
        let task = Task { @MainActor in
            await previous?.value
            await operation()
        }
        transitionTailTask = task
        await task.value
    }

    public func selectThisDevice() async {
        await enqueueTransition { [weak self] in
            await self?.selectThisDeviceInternal()
        }
    }

    private func selectThisDeviceInternal() async {
        autoConnectController.onManualLocalPlaybackStop()
        do {
            let transition = try CozyTingCoreBridge.routeApply(
                devices: devices,
                action: .selectThis
            )
            applyRouteState(transition.state)
            await executeRouteEffects(transition.effects)
        } catch {
            errorNotice = CastErrorNotice(message: formatFriendlyError(error))
        }
    }

    public func toggleSpeaker(id: String) async {
        await enqueueTransition { [weak self] in
            await self?.toggleSpeakerInternal(id: id)
        }
    }

    private func toggleSpeakerInternal(id: String) async {
        guard let target = devices.first(where: { $0.id == id }) else { return }
        let action: RouteAction = target.selected ? .uncheck : .check
        if action == .check {
            autoConnectController.onUserStartedCast()
        }
        do {
            let transition = try CozyTingCoreBridge.routeApply(
                devices: devices,
                action: action,
                target: id
            )
            applyRouteState(transition.state)
            await executeRouteEffects(transition.effects)
        } catch {
            errorNotice = CastErrorNotice(message: formatFriendlyError(error))
        }
    }

    public func restoreLastSelectedSpeakers() async {
        await enqueueTransition { [weak self] in
            await self?.restoreLastSelectedSpeakersInternal(fromAutoConnect: false)
        }
    }

    private func restoreLastSelectedSpeakersInternal(fromAutoConnect: Bool) async {
        let availableIDs = Set(devices.filter { $0.kind != .thisDevice && $0.castable }.map(\.id))
        let targets = lastSelectedSpeakerIds.filter { availableIDs.contains($0) }
        guard !targets.isEmpty else { return }
        if !fromAutoConnect {
            autoConnectController.onUserStartedCast()
        }

        var working = devices
        for id in targets {
            if let transition = try? CozyTingCoreBridge.routeApply(
                devices: working,
                action: .check,
                target: id
            ) {
                working = transition.state.devices
            }
        }
        rebuildDeviceList(from: working)
        selectedSpeakerIds = targets
        await startCastSessionInternal(speakerIds: targets)
    }

    private func maybeAutoConnectLastSpeakers(afterFirstDiscovery: Bool) async {
        let availableIDs = Set(devices.filter { $0.kind != .thisDevice && $0.castable }.map(\.id))
        let restorable = lastSelectedSpeakerIds.filter { availableIDs.contains($0) }
        let hasValidSource: Bool = {
            if sourceMode == .silent { return true }
            return activeSource != nil && isActiveSourceRunning
        }()
        let input = AutoConnectEvaluationInput(
            settingEnabled: autoConnectLastSpeakers,
            isCasting: isCasting,
            restorableSpeakerIds: restorable,
            hasAnyCachedCastableDevices: !availableIDs.isEmpty,
            hasLastSelectedSpeakerIds: !lastSelectedSpeakerIds.isEmpty,
            hasValidAudioSource: hasValidSource
        )
        let decision = afterFirstDiscovery
            ? autoConnectController.evaluateAfterFirstDiscovery(input)
            : autoConnectController.evaluateOnSessionEntry(input)
        guard case let .autoConnect(targets) = decision, !targets.isEmpty else {
            return
        }
        logManager.castOpsLogger.record(
            "AUTO_CONNECT trigger=popover afterDiscovery=\(afterFirstDiscovery) speakers=\(targets.joined(separator: ","))"
        )
        await enqueueTransition { [weak self] in
            guard let self, !self.isCasting else { return }
            await self.restoreLastSelectedSpeakersInternal(fromAutoConnect: true)
        }
    }

    // MARK: - Audio Source Selection, Favorites & Auto-Detect Hot Switch

    public func selectAudioSource(_ selection: AudioSourceSelection, manual: Bool = true) async {
        await enqueueTransition { [weak self] in
            await self?.selectAudioSourceInternal(selection, manual: manual)
        }
    }

    private func selectAudioSourceInternal(_ selection: AudioSourceSelection, manual: Bool) async {
        let previous = activeSource
        if manual {
            autoDetector?.recordManualSelection(bundleIdentifier: selection.bundleIdentifier)
        }
        lastSourceSwitchWasAuto = !manual

        if isCasting, sourceMode == .app, let engine = l1Engine {
            let capturedGen = sessionGeneration
            if previous?.bundleIdentifier.caseInsensitiveCompare(selection.bundleIdentifier) == .orderedSame {
                activeSource = selection
                preferences.saveSelectedAudioSource(selection)
                nowPlayingBridge.resetForSourceChange()
                refreshNowPlayingIfVisibleOrCasting()
                return
            }
            do {
                try await audioEngine.hotSwitchTargetAppAsync(
                    bundleIdentifier: selection.bundleIdentifier,
                    muteLocalAudio: muteLocalAudio
                )
                guard sessionGeneration == capturedGen, l1Engine === engine, isCasting else { return }
                _ = try? await engine.switchSource()
                guard sessionGeneration == capturedGen, l1Engine === engine, isCasting else { return }
                activeSource = selection
                preferences.saveSelectedAudioSource(selection)
                nowPlayingBridge.resetForSourceChange()
                refreshNowPlayingIfVisibleOrCasting()
                isStandbyWaitingForAudio = audioEngine.status().isStandbyWaitingForAudio
                clearError()
                logManager.castOpsLogger.record(
                    "SOURCE hot_switch bundle=\(selection.bundleIdentifier) auto=\(!manual)"
                )
            } catch {
                guard sessionGeneration == capturedGen, l1Engine === engine else { return }
                let tapStatus = audioEngine.status()
                let tapStillAlive = tapStatus.isCapturing || tapStatus.isStandbyWaitingForAudio
                let notice = makeErrorNotice(for: error, speakerIds: selectedSpeakerIds)
                if tapStillAlive {
                    // Rollback restored previous tap: preserve active cast & previous source metadata.
                    errorNotice = notice
                } else {
                    // Fail-closed: tap is no longer active, stop cast cleanly.
                    await stopCastInternal(preservingError: notice)
                }
                logManager.runtimeLogger.warn(
                    tag: "Cast",
                    "Hot-switch failed bundle=\(selection.bundleIdentifier) tapStillAlive=\(tapStillAlive) err=\(error)"
                )
            }
            return
        }

        activeSource = selection
        preferences.saveSelectedAudioSource(selection)
        nowPlayingBridge.resetForSourceChange()
        refreshNowPlayingIfVisibleOrCasting()
        if case .launchAndCast = errorNotice?.action {
            errorNotice = nil
        }
        logManager.castOpsLogger.record("SOURCE selected bundle=\(selection.bundleIdentifier) auto=\(!manual)")
    }

    public func handleAutoDetectedAudioSource(bundleIdentifier: String) async {
        let name = sourceCatalog.displayName(for: bundleIdentifier)
        await selectAudioSource(
            AudioSourceSelection(bundleIdentifier: bundleIdentifier, displayName: name),
            manual: false
        )
    }

    public func setAutoDetectAudioSource(_ enabled: Bool) {
        autoDetectAudioSource = enabled
        preferences.autoDetectAudioSource = enabled
        if enabled {
            autoDetector?.start()
        } else {
            autoDetector?.stop()
        }
    }

    public func setAutoConnectLastSpeakers(_ enabled: Bool) {
        autoConnectLastSpeakers = enabled
        preferences.autoConnectLastSpeakers = enabled
    }

    public func setManualDisconnectPlaybackAction(_ action: PostDisconnectPlaybackAction) {
        manualDisconnectPlaybackAction = action
        preferences.manualDisconnectPlaybackAction = action
    }

    public func setAbnormalDisconnectPlaybackAction(_ action: PostDisconnectPlaybackAction) {
        abnormalDisconnectPlaybackAction = action
        preferences.abnormalDisconnectPlaybackAction = action
    }

    public func addFavoriteSource(bundleIdentifier: String) {
        favoriteSources = preferences.addFavoriteAudioSource(bundleIdentifier: bundleIdentifier, autoDetectEnabled: true)
    }

    public func removeFavoriteSource(bundleIdentifier: String) {
        favoriteSources = preferences.removeFavoriteAudioSource(bundleIdentifier: bundleIdentifier)
    }

    public func setFavoriteAutoDetect(bundleIdentifier: String, enabled: Bool) {
        favoriteSources = preferences.setFavoriteAudioSourceAutoDetect(
            bundleIdentifier: bundleIdentifier,
            enabled: enabled
        )
    }

    public func reorderFavoriteSource(from: String, to: String) {
        favoriteSources = preferences.reorderFavoriteAudioSources(
            fromBundleIdentifier: from,
            toBundleIdentifier: to
        )
    }

    public func setHardwareVolumeKeysEnabled(_ enabled: Bool) -> Bool {
        if enabled {
            let ok = hardwareVolumeKeyInterceptor?.setEnabled(true) ?? false
            hardwareVolumeKeysEnabled = ok
            preferences.hardwareVolumeKeysEnabled = ok
            return ok
        } else {
            hardwareVolumeKeyInterceptor?.setEnabled(false)
            hardwareVolumeKeysEnabled = false
            preferences.hardwareVolumeKeysEnabled = false
            return true
        }
    }

    public func setPopoverVisible(_ visible: Bool) {
        guard isPopoverVisible != visible else { return }
        isPopoverVisible = visible
        updateNowPlayingPollingState()
        if visible {
            autoConnectController.beginFreshStandbySession()
            Task { @MainActor [weak self] in
                await self?.maybeAutoConnectLastSpeakers(afterFirstDiscovery: false)
            }
        }
    }

    private var isUISurfaceVisible: Bool {
        isPopoverVisible
    }

    private func updateNowPlayingPollingState() {
        let shouldPoll = isCasting || isUISurfaceVisible
        if shouldPoll {
            if !nowPlayingBridge.isPollingActive {
                nowPlayingBridge.startPolling(
                    sourceProvider: { [weak self] in self?.activeSource },
                    castingStateProvider: { [weak self] in (self?.isCasting ?? false, self?.isPaused ?? false) }
                )
            }
        } else {
            nowPlayingBridge.stopPolling()
        }
    }

    private func refreshNowPlayingIfVisibleOrCasting() {
        guard isCasting || isUISurfaceVisible else { return }
        let source = activeSource
        let casting = isCasting
        let paused = isPaused
        Task { @MainActor [weak self] in
            await self?.nowPlayingBridge.refreshOnce(
                source: source,
                isCasting: casting,
                isPaused: paused
            )
        }
    }

    public func performMediaPrevious() {
        let outcome = nowPlayingBridge.previousTrack(source: activeSource)
        handleMediaKeyDispatchResult(outcome)
    }

    public func performMediaPlayPause() {
        let isScriptable = activeSource.map {
            NowPlayingParser.isScriptablePlayer(bundleIdentifier: $0.bundleIdentifier)
        } ?? false
        if isScriptable && isActiveSourceRunning {
            let outcome = nowPlayingBridge.playPause(source: activeSource)
            handleMediaKeyDispatchResult(outcome)
        } else if isCasting {
            Task { @MainActor [weak self] in
                await self?.togglePauseResume()
            }
        } else {
            let outcome = nowPlayingBridge.playPause(source: activeSource)
            handleMediaKeyDispatchResult(outcome)
        }
    }

    public func performMediaNext() {
        let outcome = nowPlayingBridge.nextTrack(source: activeSource)
        handleMediaKeyDispatchResult(outcome)
    }

    public func performMediaSeek(toSeconds seconds: Double) {
        nowPlayingBridge.seek(toSeconds: seconds, source: activeSource)
    }

    private func handleMediaKeyDispatchResult(_ outcome: MediaKeyDispatchResult) {
        switch outcome {
        case .dispatched:
            if case .openAccessibilitySettings = errorNotice?.action {
                errorNotice = nil
            }
        case .accessibilityRequired:
            errorNotice = CastErrorNotice(
                message: CozyTingL10n.text(.errAccessibilityMediaKeys, language: appLanguage),
                action: .openAccessibilitySettings
            )
        }
    }

    public func stopBackgroundMonitors() {
        coldRetryTask?.cancel()
        coldRetryTask = nil
        autoDetector?.stop()
        nowPlayingBridge.stopPolling()
        hardwareVolumeKeyInterceptor?.stopTap()
    }

    public func setMuteLocalAudio(_ mute: Bool) {
        let previous = muteLocalAudio
        muteLocalAudio = mute
        preferences.muteLocalAudio = mute
        if isCasting && sourceMode == .app {
            let capturedGen = sessionGeneration
            let engine = l1Engine
            Task { @MainActor [weak self] in
                guard let self else { return }
                do {
                    try await self.audioEngine.setMuteLocalAudioAsync(mute)
                } catch {
                    guard self.sessionGeneration == capturedGen,
                          self.l1Engine === engine,
                          self.isCasting else { return }
                    self.muteLocalAudio = previous
                    self.preferences.muteLocalAudio = previous
                    self.errorNotice = self.makeErrorNotice(for: error, speakerIds: self.selectedSpeakerIds)
                    self.logManager.runtimeLogger.warn(
                        tag: "ProcessTap",
                        "Failed to update muteLocalAudio=\(mute): \(error)"
                    )
                }
            }
        }
    }

    // MARK: - Group Playback Controls

    public func togglePauseResume() async {
        guard isCasting, let engine = l1Engine else { return }
        let capturedGen = sessionGeneration
        do {
            if isPaused {
                externalTakeoverPauseLatched = false
                _ = try await engine.resume()
                guard sessionGeneration == capturedGen, l1Engine === engine, isCasting else { return }
                isPaused = false
                clearTransientCastErrorIfNeeded()
                logManager.castOpsLogger.record("CAST resume")
            } else {
                _ = try await engine.pause()
                guard sessionGeneration == capturedGen, l1Engine === engine, isCasting else { return }
                isPaused = true
                logManager.castOpsLogger.record("CAST pause")
            }
        } catch {
            guard sessionGeneration == capturedGen, l1Engine === engine, isCasting else { return }
            errorNotice = CastErrorNotice(message: formatFriendlyError(error))
        }
    }

    public func setPlaybackDelay(_ newDelayMs: Int) async {
        let clean = max(newDelayMs, 0)
        delayMs = clean
        preferences.delayMs = clean
        logManager.castOpsLogger.record("DELAY set ms=\(clean)")

        guard isCasting, let engine = l1Engine else { return }
        let capturedGen = sessionGeneration
        let resolvedDelay = Int32(LatencyPreset(delayMs: clean).effectiveDelayMs(wifiFrequencyMHz: activeWifiFrequencyMHz))
        do {
            _ = try await engine.setPlaybackDelay(delayMs: clean == 0 ? 0 : resolvedDelay)
        } catch {
            guard sessionGeneration == capturedGen, l1Engine === engine, isCasting else { return }
            errorNotice = CastErrorNotice(message: formatFriendlyError(error))
        }
    }

    // MARK: - Volume Control & High-Volume Guard (L1 Adjudicated)

    public func setMasterVolumeDragging(_ dragging: Bool) {
        isDraggingMasterVolume = dragging
    }

    public func setSpeakerVolumeDragging(speakerID: String, isDragging: Bool) {
        if isDragging {
            draggingSpeakerIds.insert(speakerID)
        } else {
            draggingSpeakerIds.remove(speakerID)
        }
    }

    public func clearVolumeDragging() {
        isDraggingMasterVolume = false
        draggingSpeakerIds.removeAll()
    }

    public func requestMasterVolume(_ targetVolume: Int, confirmed: Bool = false) async {
        let evaluation = VolumeGroupEvaluator.evaluateMasterChange(
            currentMaster: masterVolume,
            targetMaster: targetVolume,
            selectedSpeakerIds: selectedSpeakerIds,
            speakerVolumes: speakerVolumes,
            guardEnabled: volumeGuardEnabled,
            safeLimit: volumeGuardSafeLimit,
            confirmed: confirmed
        )
        switch evaluation {
        case let .requireConfirm(current, target, safeLimit):
            pendingVolumeConfirmation = PendingVolumeConfirmation(
                speakerID: nil,
                currentVolume: current,
                targetVolume: target,
                safeLimit: safeLimit
            )
            return

        case let .allow(clampedMaster, speakerTargets):
            masterVolume = clampedMaster
            preferences.saveMasterVolume(clampedMaster)
            masterMuteState.onVolumeAdjusted(to: clampedMaster)
            refreshMasterMuteIndicator()

            guard isCasting, let engine = l1Engine else { return }
            let now = ProcessInfo.processInfo.systemUptime
            var recordedTargets: [String: Int] = [:]
            for ip in selectedSpeakerIds {
                let nextSpeaker = speakerTargets[ip] ?? clampedMaster
                speakerVolumes[ip] = nextSpeaker
                preferences.saveSpeakerVolume(deviceID: ip, volume: nextSpeaker)
                recordedTargets[ip] = nextSpeaker
            }
            speakerVolumeSync.recordLocalGroupCommand(speakerTargets: recordedTargets, now: now)
            for ip in selectedSpeakerIds {
                let nextSpeaker = recordedTargets[ip] ?? clampedMaster
                _ = try? await engine.setVolume(ip: ip, volume: Int32(nextSpeaker), confirmed: confirmed)
            }
            refreshMasterMuteIndicator()
        }
    }

    public func toggleMasterMute() async {
        let action = masterMuteState.toggle(
            currentMaster: masterVolume,
            selectedSpeakerIds: selectedSpeakerIds,
            speakerVolumes: speakerVolumes,
            guardEnabled: volumeGuardEnabled,
            safeLimit: volumeGuardSafeLimit
        )
        switch action {
        case let .applyMute(targetMaster, speakerTargets, _):
            await applyMasterMuteTargets(
                targetMaster: targetMaster,
                speakerTargets: speakerTargets,
                confirmed: false
            )
        case let .applyUnmute(targetMaster, speakerTargets, confirmed):
            await applyMasterMuteTargets(
                targetMaster: targetMaster,
                speakerTargets: speakerTargets,
                confirmed: confirmed
            )
        case let .requireConfirmUnmute(currentMaster, displayTarget, targetMaster, speakerTargets, safeLimit):
            pendingVolumeConfirmation = PendingVolumeConfirmation(
                speakerID: nil,
                currentVolume: currentMaster,
                targetVolume: displayTarget,
                safeLimit: safeLimit,
                restoreMasterVolume: targetMaster,
                restoreSpeakerVolumes: speakerTargets
            )
        }
    }

    private func applyMasterMuteTargets(
        targetMaster: Int,
        speakerTargets: [String: Int],
        confirmed: Bool
    ) async {
        let clampedMaster = min(max(targetMaster, 0), 100)
        masterVolume = clampedMaster
        preferences.saveMasterVolume(clampedMaster)
        for (ip, vol) in speakerTargets {
            let clamped = min(max(vol, 0), 100)
            speakerVolumes[ip] = clamped
            preferences.saveSpeakerVolume(deviceID: ip, volume: clamped)
        }
        refreshMasterMuteIndicator()

        guard isCasting, let engine = l1Engine else { return }
        let now = ProcessInfo.processInfo.systemUptime
        var recordedTargets: [String: Int] = [:]
        for ip in selectedSpeakerIds {
            recordedTargets[ip] = speakerTargets[ip] ?? clampedMaster
        }
        speakerVolumeSync.recordLocalGroupCommand(speakerTargets: recordedTargets, now: now)
        for ip in selectedSpeakerIds {
            let targetVol = recordedTargets[ip] ?? clampedMaster
            _ = try? await engine.setVolume(ip: ip, volume: Int32(targetVol), confirmed: confirmed)
        }
    }

    private func refreshMasterMuteIndicator() {
        isMasterMuted = masterMuteState.isEffectivelyMuted(
            currentMaster: masterVolume,
            selectedSpeakerIds: selectedSpeakerIds,
            speakerVolumes: speakerVolumes
        )
    }

    public func stepMasterVolume(by delta: Int) async {
        await requestMasterVolume(masterVolume + delta, confirmed: false)
    }

    public func requestSpeakerVolume(speakerID: String, targetVolume: Int, confirmed: Bool = false) async {
        let clamped = min(max(targetVolume, 0), 100)
        let current = speakerVolumes[speakerID] ?? masterVolume
        if !confirmed {
            if let decision = try? CozyTingCoreBridge.evaluateVolumeGuard(
                enabled: volumeGuardEnabled,
                safeLimit: Int32(volumeGuardSafeLimit),
                currentVolume: Int32(current),
                targetVolume: Int32(clamped)
            ), case let .requireConfirm(curr, target, safeLimit) = decision {
                pendingVolumeConfirmation = PendingVolumeConfirmation(
                    speakerID: speakerID,
                    currentVolume: curr,
                    targetVolume: target,
                    safeLimit: safeLimit
                )
                return
            }
        }

        speakerVolumes[speakerID] = clamped
        preferences.saveSpeakerVolume(deviceID: speakerID, volume: clamped)
        masterMuteState.onVolumeAdjusted(to: clamped)
        refreshMasterMuteIndicator()

        guard isCasting, let engine = l1Engine else { return }
        speakerVolumeSync.recordLocalCommand(
            ip: speakerID,
            targetVolume: clamped,
            now: ProcessInfo.processInfo.systemUptime
        )
        _ = try? await engine.setVolume(ip: speakerID, volume: Int32(clamped), confirmed: confirmed)
    }

    public func confirmPendingHighVolume() async {
        guard let pending = pendingVolumeConfirmation else { return }
        pendingVolumeConfirmation = nil
        if let restoreMaster = pending.restoreMasterVolume,
           let restoreSpeakers = pending.restoreSpeakerVolumes {
            let action = masterMuteState.confirmUnmute(
                targetMasterVolume: restoreMaster,
                speakerTargets: restoreSpeakers
            )
            if case let .applyUnmute(targetMaster, speakerTargets, confirmed) = action {
                await applyMasterMuteTargets(
                    targetMaster: targetMaster,
                    speakerTargets: speakerTargets,
                    confirmed: confirmed
                )
            }
            return
        }
        if let speakerID = pending.speakerID {
            await requestSpeakerVolume(
                speakerID: speakerID,
                targetVolume: pending.targetVolume,
                confirmed: true
            )
        } else {
            await requestMasterVolume(pending.targetVolume, confirmed: true)
        }
    }

    public func cancelPendingHighVolume() {
        pendingVolumeConfirmation = nil
    }

    // MARK: - Settings Sync

    public func setVolumeGuard(enabled: Bool, safeLimit: Int) {
        let snapped = VolumeGuardPolicy.snapSafeLimit(safeLimit)
        volumeGuardEnabled = enabled
        volumeGuardSafeLimit = snapped
        preferences.volumeGuardEnabled = enabled
        preferences.volumeGuardSafeLimit = snapped
        CozyTingCoreBridge.setVolumeGuardPolicy(enabled: enabled, safeLimit: Int32(snapped))
    }

    public func setShowAllDiscovered(_ showAll: Bool) {
        showAllDiscovered = showAll
        preferences.showAllDiscovered = showAll
    }

    public func setAuthMode(_ mode: AuthMode) {
        authMode = mode
        preferences.authMode = mode
        CozyTingCoreBridge.setAuthMode(mode)
    }

    public func setRefFunction(_ value: String) {
        let clean = value.trimmingCharacters(in: .whitespacesAndNewlines)
        refFunction = clean
        preferences.refFunction = clean
    }

    public func setSourceMode(_ mode: SourceMode) {
        sourceMode = mode
        preferences.sourceMode = mode
    }

    public func setThemeMode(_ mode: ThemeMode) {
        themeMode = mode
        preferences.themeMode = mode
    }

    public func setAppLanguage(_ language: AppLanguage) {
        appLanguage = language
        preferences.appLanguage = language
    }

    public func attachUpdateService(_ service: UpdateService) {
        self.updateService = service
    }

    public func syncUpdatePresentation(from updateService: UpdateService) async {
        self.updateService = updateService
        availableUpdateBanner = await updateService.activeBannerDecision()
        hasUpdateBadge = await updateService.shouldShowUpdateBadge()
    }

    public func dismissUpdateBanner() async {
        if let tag = availableUpdateBanner?.latestTag {
            if let updateService {
                await updateService.dismissBanner(for: tag)
                await syncUpdatePresentation(from: updateService)
                return
            } else {
                preferences.dismissedUpdateBannerTag = tag
            }
        }
        availableUpdateBanner = nil
    }

    public func skipUpdateVersion(_ tag: String) async {
        if let updateService {
            _ = await updateService.ignoreVersion(tag)
            await syncUpdatePresentation(from: updateService)
        } else {
            preferences.ignoredUpdateTag = tag
            availableUpdateBanner = nil
            hasUpdateBadge = false
        }
    }

    public func dismissUpdateBanner(using updateService: UpdateService) async {
        self.updateService = updateService
        if let tag = availableUpdateBanner?.latestTag {
            await updateService.dismissBanner(for: tag)
        }
        availableUpdateBanner = nil
    }

    public func skipUpdateVersion(_ tag: String, using updateService: UpdateService) async {
        self.updateService = updateService
        _ = await updateService.ignoreVersion(tag)
        availableUpdateBanner = nil
        hasUpdateBadge = false
    }

    // MARK: - Teardown (Strict 4-Step Deadlock-Free Stop)

    public func stopCast(preservingError: CastErrorNotice? = nil) async {
        await enqueueTransition { [weak self] in
            await self?.stopCastInternal(preservingError: preservingError)
        }
    }

    /// Bounded synchronous 4-step teardown invoked from `AppDelegate.applicationWillTerminate` (`P0-3`).
    public func stopCastSyncForTermination() {
        sessionGeneration &+= 1
        connectTask?.cancel()
        connectTask = nil
        statsPollingTask?.cancel()
        statsPollingTask = nil
        stopBackgroundMonitors()

        let hadActiveCast = isCasting || l1Engine != nil

        // Steps 1–2: Flip atomic stopping flag, stop IOProc / Tap / AggregateDevice, drain encoder.
        audioEngine.stopCapture()

        // Step 3: Bounded synchronous L1 teardown (CLOSE(0x0002) / RTSP TEARDOWN) off MainActor.
        if let engine = l1Engine {
            l1Engine = nil
            let completed = engine.stopSync(timeoutSeconds: 1.5)
            if !completed {
                logManager.runtimeLogger.warn(tag: "App", "Bounded L1 stopSync timed out during termination")
            }
        }

        // Step 4: Emergency MuteGuard cleanup & log flush.
        MuteGuard.shared.emergencyTeardownAll()
        if hadActiveCast {
            isCasting = false
            isPaused = false
            externalTakeoverPauseLatched = false
            lastHandledTakeoverEpoch = 0
            isStandbyWaitingForAudio = false
            selectedSpeakerIds = []
            receiverStatsByIP = [:]
            engineStats = nil
            speakerVolumeSync.reset()
            clearVolumeDragging()
            logManager.castOpsLogger.record("CAST stopped")
        }
        logManager.castOpsLogger.flush()
        logManager.runtimeLogger.flush()
    }

    private enum DisconnectPolicyMode: String {
        case none
        case manual
        case abnormal
    }

    private func stopCastIfCurrent(
        generation expectedGeneration: UInt64,
        engine: CozyTingEngine,
        preservingError: CastErrorNotice?,
        policyMode: DisconnectPolicyMode = .none
    ) async {
        await enqueueTransition { [weak self] in
            guard let self,
                  self.sessionGeneration == expectedGeneration,
                  self.l1Engine === engine else {
                return
            }
            await self.stopCastInternal(
                preservingError: preservingError,
                policyMode: policyMode
            )
        }
    }

    private func stopCastInternal(
        preservingError: CastErrorNotice? = nil,
        policyMode: DisconnectPolicyMode = .none
    ) async {
        if isCasting && sourceMode == .app {
            let resolvedPolicy: PostDisconnectPlaybackAction? = switch policyMode {
            case .none: nil
            case .manual: manualDisconnectPlaybackAction
            case .abnormal: abnormalDisconnectPlaybackAction
            }
            if let policy = resolvedPolicy {
                if policy == .pausePlayback {
                    let sourceSnapshot = activeSource
                    let pausedSource = nowPlayingBridge.pauseIfPlaying(source: sourceSnapshot)
                    logManager.castOpsLogger.record(
                        "POST_DISCONNECT_POLICY mode=\(policyMode.rawValue) policy=\(policy.rawValue) sourcePaused=\(pausedSource)"
                    )
                } else {
                    logManager.castOpsLogger.record(
                        "POST_DISCONNECT_POLICY mode=\(policyMode.rawValue) policy=\(policy.rawValue) action=resume_local"
                    )
                }
            }
        }

        sessionGeneration &+= 1
        connectTask?.cancel()
        connectTask = nil
        statsPollingTask?.cancel()
        statsPollingTask = nil

        // Step 1–2: Stop ProcessTapAudioEngine & AAC pipeline off @MainActor first.
        await audioEngine.stopCaptureAsync()

        // Step 3: Stop L1 CozyTingEngine cleanly.
        if let engine = l1Engine {
            l1Engine = nil
            await engine.stop()
        }

        // Step 4: Clear reactive cast state.
        isCasting = false
        isPaused = false
        externalTakeoverPauseLatched = false
        lastHandledTakeoverEpoch = 0
        isStandbyWaitingForAudio = false
        selectedSpeakerIds = []
        receiverStatsByIP = [:]
        engineStats = nil
        speakerVolumeSync.reset()
        clearVolumeDragging()
        errorNotice = preservingError
        let resetDevices = devices.map { d in
            Device(
                id: d.id,
                name: d.name,
                kind: d.kind,
                castable: d.castable,
                selected: d.kind == .thisDevice,
                detail: d.detail,
                protocol: d.protocol,
                nameFromDeviceInfo: d.nameFromDeviceInfo,
                roomName: d.roomName,
                roomInfoQueried: d.roomInfoQueried
            )
        }
        rebuildDeviceList(from: resetDevices)
        refreshMasterMuteIndicator()
        updateNowPlayingPollingState()
        logManager.castOpsLogger.record("CAST stopped")
    }

    // MARK: - Private Route Execution & 1 Hz Polling

    private func executeRouteEffects(_ effects: [RouteEffect]) async {
        for effect in effects {
            switch effect {
            case .stopCastToThisDevice:
                autoConnectController.onManualLocalPlaybackStop()
                await stopCastInternal(policyMode: .manual)
            case .startCast(let speakerIds):
                await startCastSessionInternal(speakerIds: speakerIds)
            case .addSpeaker(let id):
                await addSpeakerInFlight(id: id)
            case .removeSpeaker(let id):
                await removeSpeakerInFlight(id: id)
            case .rejectNonCastable(let id, let reason, let reasonCode, let protocolLabel):
                let localizedReason: String
                switch reasonCode {
                case "not_cast_sink":
                    localizedReason = CozyTingL10n.text(.errRejectNotCastSink, language: appLanguage)
                case "protocol_unsupported":
                    if let proto = protocolLabel, !proto.isEmpty {
                        localizedReason = CozyTingL10n.format(.errRejectProtocolUnsupported, language: appLanguage, proto)
                    } else {
                        localizedReason = CozyTingL10n.text(.errRejectNotCastable, language: appLanguage)
                    }
                case "not_castable":
                    localizedReason = CozyTingL10n.text(.errRejectNotCastable, language: appLanguage)
                default:
                    localizedReason = reason.isEmpty
                        ? CozyTingL10n.text(.errRejectNotCastable, language: appLanguage)
                        : reason
                }
                errorNotice = CastErrorNotice(message: "\(id): \(localizedReason)")
                logManager.runtimeLogger.warn(
                    tag: "Route",
                    "Rejected non-castable device id=\(id) reasonCode=\(reasonCode ?? "") reason=\(reason)"
                )
            }
        }
    }

    private func startCastSessionInternal(speakerIds: [String]) async {
        guard !speakerIds.isEmpty else { return }

        // Stop any stale session first using strict 4-step order.
        if l1Engine != nil {
            await stopCastInternal()
        }

        let isSilent = (sourceMode == .silent)
        if !isSilent && (activeSource == nil || activeSource!.bundleIdentifier.isEmpty) {
            let notice = CastErrorNotice(message: CozyTingL10n.text(.errNoAudioSource, language: appLanguage))
            await stopCastInternal(preservingError: notice)
            return
        }

        sessionGeneration &+= 1
        let capturedGen = sessionGeneration
        let engine = CozyTingEngine(silent: isSilent)
        self.l1Engine = engine
        self.isCasting = true
        self.isPaused = false
        self.externalTakeoverPauseLatched = false
        self.lastHandledTakeoverEpoch = 0
        self.selectedSpeakerIds = speakerIds
        self.lastSelectedSpeakerIds = speakerIds
        self.errorNotice = nil
        preferences.saveLastSelectedSpeakerIds(speakerIds)
        masterMuteState.onCastSpeakersActivated(
            speakerIds: speakerIds,
            currentMaster: masterVolume,
            speakerVolumes: speakerVolumes
        )
        refreshMasterMuteIndicator()
        updateNowPlayingPollingState()

        if !isSilent, let source = activeSource {
            do {
                try await audioEngine.startCaptureAsync(
                    bundleIdentifier: source.bundleIdentifier,
                    muteLocalAudio: muteLocalAudio,
                    onError: { [weak self] err in
                        Task { @MainActor [weak self] in
                            guard let self,
                                  self.isCasting,
                                  self.sessionGeneration == capturedGen,
                                  self.l1Engine === engine else {
                                return
                            }
                            let notice = self.makeErrorNotice(for: err, speakerIds: self.selectedSpeakerIds)
                            self.logManager.runtimeLogger.error(tag: "ProcessTap", "Async capture failed: \(err)")
                            await self.stopCastIfCurrent(
                                generation: capturedGen,
                                engine: engine,
                                preservingError: notice
                            )
                        }
                    }
                ) { frame in
                    engine.pushAac(frame.rawAccessUnit)
                }
                guard sessionGeneration == capturedGen, l1Engine === engine, isCasting else {
                    await audioEngine.stopCaptureAsync()
                    return
                }
                self.isStandbyWaitingForAudio = audioEngine.status().isStandbyWaitingForAudio
            } catch {
                guard sessionGeneration == capturedGen, l1Engine === engine else { return }
                let notice = makeErrorNotice(for: error, speakerIds: speakerIds)
                logManager.runtimeLogger.error(tag: "ProcessTap", "Failed to start capture: \(error)")
                await stopCastInternal(preservingError: notice)
                return
            }
        }

        let initialDelay: Int32 = delayMs == 0
            ? Int32(LatencyPreset.standard.effectiveDelayMs(wifiFrequencyMHz: activeWifiFrequencyMHz))
            : Int32(delayMs)

        // P2-10: Reflect initial unconfirmed high-volume clamp in reactive UI state so sliders match speaker volume.
        if volumeGuardEnabled && masterVolume > volumeGuardSafeLimit {
            masterVolume = volumeGuardSafeLimit
            preferences.saveMasterVolume(volumeGuardSafeLimit)
        }
        let targetVol = Int32(masterVolume)
        let refFunc = refFunction
        // Parity with Android `Build.MODEL`: advertise clean Mac device name on MiPlay control channel,
        // and pass `premute = targetVol` so normal casts (> 0) reuse a single 8899 connection without
        // extra premute-to-0 / CLOSE churn (`core/src/session.rs: needs_separate_premute_session`).
        let sourceName = Host.current().localizedName?.trimmingCharacters(in: .whitespacesAndNewlines)
            .nilIfEmpty ?? "Mac"

        logManager.castOpsLogger.record(
            "CAST start speakers=\(speakerIds.joined(separator: ",")) delay_ms=\(initialDelay) vol=\(targetVol) silent=\(isSilent)"
        )

        let initialVolumeConfirmed = !volumeGuardEnabled || Int(targetVol) <= volumeGuardSafeLimit
        let initialTargets = Dictionary(uniqueKeysWithValues: speakerIds.map { ip in
            (ip, speakerVolumes[ip] ?? Int(targetVol))
        })
        speakerVolumeSync.recordLocalGroupCommand(
            speakerTargets: initialTargets,
            now: ProcessInfo.processInfo.systemUptime
        )
        connectTask = Task { [weak self] in
            do {
                let stats = try await engine.connect(
                    ips: speakerIds,
                    delayMs: initialDelay,
                    premute: targetVol,
                    volumeAfterPlay: targetVol,
                    refFunction: refFunc,
                    sourceName: sourceName,
                    volumeConfirmed: initialVolumeConfirmed
                )
                guard let self,
                      !Task.isCancelled,
                      self.sessionGeneration == capturedGen,
                      self.l1Engine === engine else {
                    return
                }
                self.engineStats = stats
                self.castSuccessCount = self.preferences.incrementCastSuccessCount()
                self.clearTransientCastErrorIfNeeded()
                self.applyReceiverStats(stats.receivers)
                for ip in speakerIds {
                    guard self.sessionGeneration == capturedGen,
                          self.l1Engine === engine else {
                        return
                    }
                    if let saved = self.speakerVolumes[ip], saved != Int(targetVol) {
                        let speakerConfirmed = !self.volumeGuardEnabled || saved <= self.volumeGuardSafeLimit
                        let appliedVol = speakerConfirmed ? saved : self.volumeGuardSafeLimit
                        if appliedVol != saved {
                            self.speakerVolumes[ip] = appliedVol
                            self.preferences.saveSpeakerVolume(deviceID: ip, volume: appliedVol)
                        }
                        self.speakerVolumeSync.recordLocalCommand(
                            ip: ip,
                            targetVolume: appliedVol,
                            now: ProcessInfo.processInfo.systemUptime
                        )
                        _ = try? await engine.setVolume(
                            ip: ip,
                            volume: Int32(appliedVol),
                            confirmed: speakerConfirmed
                        )
                    }
                }
            } catch {
                guard let self,
                      !Task.isCancelled,
                      self.sessionGeneration == capturedGen,
                      self.l1Engine === engine else {
                    return
                }
                let notice = self.makeErrorNotice(for: error, speakerIds: speakerIds)
                self.logManager.runtimeLogger.error(tag: "Cast", "Connect failed: \(error)")
                // Always release Process Tap & MuteGuard when initial connect fails so the user's app is never left muted!
                await self.stopCastIfCurrent(
                    generation: capturedGen,
                    engine: engine,
                    preservingError: notice
                )
            }
        }

        startStatsPolling(engine: engine, generation: capturedGen)
    }

    private func addSpeakerInFlight(id: String) async {
        guard let engine = l1Engine else {
            await startCastSessionInternal(speakerIds: selectedSpeakerIds)
            return
        }
        let capturedGen = sessionGeneration
        externalTakeoverPauseLatched = false
        if isPaused && (engineStats?.isPausedByExternalTakeover == true) {
            isPaused = false
        }
        lastSelectedSpeakerIds = selectedSpeakerIds
        preferences.saveLastSelectedSpeakerIds(selectedSpeakerIds)
        logManager.castOpsLogger.record("CAST add_speaker ip=\(id)")
        do {
            _ = try await engine.addReceiver(ip: id)
            guard sessionGeneration == capturedGen, l1Engine === engine, isCasting else { return }
            clearTransientCastErrorIfNeeded()
            let savedVol = speakerVolumes[id] ?? masterVolume
            let confirmed = !volumeGuardEnabled || savedVol <= volumeGuardSafeLimit
            let appliedVol = confirmed ? savedVol : volumeGuardSafeLimit
            if appliedVol != savedVol {
                speakerVolumes[id] = appliedVol
                preferences.saveSpeakerVolume(deviceID: id, volume: appliedVol)
            }
            speakerVolumeSync.recordLocalCommand(
                ip: id,
                targetVolume: appliedVol,
                now: ProcessInfo.processInfo.systemUptime
            )
            _ = try? await engine.setVolume(
                ip: id,
                volume: Int32(appliedVol),
                confirmed: confirmed
            )
            masterMuteState.onCastSpeakersActivated(
                speakerIds: [id],
                currentMaster: masterVolume,
                speakerVolumes: speakerVolumes
            )
            refreshMasterMuteIndicator()
        } catch {
            guard sessionGeneration == capturedGen, l1Engine === engine else { return }
            errorNotice = makeErrorNotice(for: error, speakerIds: [id])
        }
    }

    private func removeSpeakerInFlight(id: String) async {
        guard let engine = l1Engine else { return }
        let capturedGen = sessionGeneration
        logManager.castOpsLogger.record("CAST remove_speaker ip=\(id)")
        _ = await engine.removeReceiver(ip: id)
        guard sessionGeneration == capturedGen, l1Engine === engine else { return }
        speakerVolumeSync.clearSpeaker(ip: id)
        draggingSpeakerIds.remove(id)
        receiverStatsByIP.removeValue(forKey: id)
        if !selectedSpeakerIds.isEmpty {
            lastSelectedSpeakerIds = selectedSpeakerIds
            preferences.saveLastSelectedSpeakerIds(selectedSpeakerIds)
        }
        refreshMasterMuteIndicator()
    }

    private func startStatsPolling(engine: CozyTingEngine, generation: UInt64) {
        statsPollingTask?.cancel()
        statsPollingTask = Task { [weak self] in
            // Allow `connectTask` to dispatch and register `pending_connecting` before the first poll.
            try? await Task.sleep(for: .milliseconds(150))
            while !Task.isCancelled {
                do {
                    let envelope = try await engine.stats()
                    guard let self,
                          !Task.isCancelled,
                          self.sessionGeneration == generation,
                          self.l1Engine === engine else {
                        return
                    }
                    self.isStandbyWaitingForAudio = self.audioEngine.status().isStandbyWaitingForAudio
                    switch envelope {
                    case .active(let stats):
                        self.engineStats = stats
                        self.isPaused = stats.paused
                        self.syncExternalTakeoverPauseIfNeeded(stats)
                        let aggregate = ReceiverAggregateState.evaluate(
                            isCasting: true,
                            isPaused: stats.paused,
                            externalTakeoverPaused: stats.isPausedByExternalTakeover,
                            receivers: stats.receivers
                        )
                        if aggregate.shouldAutoStopOnAllError {
                            let pauseSelected = self.sourceMode == .app
                                && self.abnormalDisconnectPlaybackAction == .pausePlayback
                            let noticeKey: L10nKey = pauseSelected
                                ? .errAllReceiversDisconnectedPaused
                                : .errAllReceiversDisconnectedLocal
                            let notice = CastErrorNotice(
                                message: CozyTingL10n.text(noticeKey, language: self.appLanguage),
                                action: .none
                            )
                            self.logManager.castOpsLogger.record(
                                "CAST auto_stop_all_receivers_error errors=\(aggregate.errorCount)/\(aggregate.totalCount) policy=\(self.abnormalDisconnectPlaybackAction.rawValue)"
                            )
                            await self.stopCastIfCurrent(
                                generation: generation,
                                engine: engine,
                                preservingError: notice,
                                policyMode: .abnormal
                            )
                            return
                        }
                        self.applyReceiverStats(
                            stats.receivers,
                            externalTakeoverPaused: stats.isPausedByExternalTakeover
                        )
                    case .preSessionQueued(let receivers):
                        self.applyReceiverStats(receivers)
                    case .error(let rawMsg):
                        let trimmed = rawMsg.trimmingCharacters(in: .whitespacesAndNewlines)
                        // Ignore blank or transient pre-session/teardown sentinel errors; authoritative
                        // connect failures are already handled by `connectTask`.
                        guard !trimmed.isEmpty,
                              trimmed != "no session",
                              trimmed != "no engine",
                              trimmed != "stopped" else {
                            break
                        }
                        self.errorNotice = self.makeErrorNotice(
                            for: CoreBridgeError.l1Error(trimmed),
                            speakerIds: self.selectedSpeakerIds
                        )
                    }
                } catch {
                    // Transient poll failure while stopping; loop exits on cancellation.
                }
                try? await Task.sleep(for: .seconds(1))
            }
        }
    }

    private func makeErrorNotice(for error: Error, speakerIds: [String]) -> CastErrorNotice {
        if let tapErr = error as? ProcessTapError {
            switch tapErr {
            case .targetAppNotRunning(let bundleID):
                let appName = sourceCatalog.displayName(for: bundleID)
                return CastErrorNotice(
                    message: CozyTingL10n.format(.errAppNotRunning, language: appLanguage, appName),
                    action: .launchAndCast(bundleIdentifier: bundleID, appName: appName, speakerIds: speakerIds)
                )
            case .permissionDeniedOrTapCreationFailed, .deviceStartFailed:
                return CastErrorNotice(
                    message: CozyTingL10n.text(.errAudioPermission, language: appLanguage),
                    action: .openAudioPermission
                )
            case .invalidBundleIdentifier:
                return CastErrorNotice(message: CozyTingL10n.text(.errNoAudioSource, language: appLanguage))
            case .aggregateDeviceCreationFailed, .streamFormatUnavailable, .ioProcRegistrationFailed:
                return CastErrorNotice(
                    message: CozyTingL10n.text(.errAudioPermission, language: appLanguage),
                    action: .openAudioPermission
                )
            }
        }

        let raw = formatFriendlyError(error).trimmingCharacters(in: .whitespacesAndNewlines)
        if raw.localizedCaseInsensitiveContains("reverse RTSP")
            || raw.localizedCaseInsensitiveContains("timeout: reverse") {
            return CastErrorNotice(
                message: CozyTingL10n.text(.errFirewallBlocked, language: appLanguage),
                action: .openFirewallSettings
            )
        }
        if raw.contains("os error 65") || raw.localizedCaseInsensitiveContains("No route to host") {
            return CastErrorNotice(
                message: CozyTingL10n.text(.errLocalNetwork, language: appLanguage),
                action: .openLocalNetworkSettings
            )
        }
        let detail = raw.isEmpty ? String(describing: error) : raw
        return CastErrorNotice(
            message: CozyTingL10n.format(.errCastFailed, language: appLanguage, detail),
            action: .none
        )
    }

    private func clearTransientCastErrorIfNeeded() {
        guard let notice = errorNotice else { return }
        switch notice.action {
        case .none, .openFirewallSettings, .openLocalNetworkSettings, .retryDiscovery:
            errorNotice = nil
        case .launchAndCast, .openAudioPermission, .openAccessibilitySettings:
            break
        }
    }

    private func formatFriendlyError(_ error: Error) -> String {
        if case CoreBridgeError.l1Error(let msg) = error {
            return msg
        }
        return error.localizedDescription
    }

    private func syncExternalTakeoverPauseIfNeeded(_ stats: EngineStats) {
        guard stats.isPausedByExternalTakeover else {
            externalTakeoverPauseLatched = false
            return
        }
        guard !externalTakeoverPauseLatched else { return }
        if stats.externalTakeoverEpoch > 0 && stats.externalTakeoverEpoch <= lastHandledTakeoverEpoch {
            return
        }
        externalTakeoverPauseLatched = true
        if stats.externalTakeoverEpoch > 0 {
            lastHandledTakeoverEpoch = stats.externalTakeoverEpoch
        }
        isPaused = true
        logManager.castOpsLogger.record(
            "CAST paused_by_external_takeover epoch=\(stats.externalTakeoverEpoch)"
        )
        refreshNowPlayingIfVisibleOrCasting()
    }

    private func applyReceiverStats(
        _ receivers: [ReceiverStats],
        externalTakeoverPaused: Bool = false
    ) {
        var next: [String: ReceiverStats] = [:]
        for r in receivers {
            next[r.ip] = r
        }
        receiverStatsByIP = next
        syncExternalSpeakerVolumes(from: receivers)

        // Detect speaker voice takeover or external MiPlay sender seizing the speaker.
        if let seized = receivers.first(where: { r in
            r.isExternallyTakenOver
                || (r.reconnects >= 1 && r.notifies.contains(where: { $0.contains("seize=2") }))
        }) {
            let speakerName: String = {
                if let dev = devices.first(where: { $0.id == seized.ip }) {
                    return DeviceDisplayFormatter.displayTitle(for: dev)
                }
                return seized.ip
            }()
            let msg = CozyTingL10n.format(.errSpeakerSeized, language: appLanguage, speakerName)
            if errorNotice?.message != msg {
                errorNotice = CastErrorNotice(message: msg, action: .none)
            }
            return
        }

        // If speakers are actively streaming with no errors/seizes, clear any stale connection banner.
        if !externalTakeoverPaused,
           !receivers.isEmpty,
           receivers.allSatisfy({ $0.uiState == .streaming && $0.error == nil && !$0.isExternallyTakenOver }) {
            clearTransientCastErrorIfNeeded()
        }
    }

    private func syncExternalSpeakerVolumes(from receivers: [ReceiverStats]) {
        let result = speakerVolumeSync.reconcile(
            isCasting: isCasting,
            selectedSpeakerIds: selectedSpeakerIds,
            receivers: receivers,
            currentMasterVolume: masterVolume,
            currentSpeakerVolumes: speakerVolumes,
            isDraggingMaster: isDraggingMasterVolume,
            draggingSpeakerIds: draggingSpeakerIds,
            isVolumeConfirmPending: pendingVolumeConfirmation != nil,
            now: ProcessInfo.processInfo.systemUptime
        )
        guard result.hasChanges else { return }

        var peakPositive = 0
        for (id, vol) in result.updatedSpeakerVolumes {
            speakerVolumes[id] = vol
            preferences.saveSpeakerVolume(deviceID: id, volume: vol)
            if vol > peakPositive { peakPositive = vol }
        }
        if let nextMaster = result.newMasterVolume {
            masterVolume = nextMaster
            preferences.saveMasterVolume(nextMaster)
            if nextMaster > peakPositive { peakPositive = nextMaster }
        }
        if peakPositive > 0 {
            masterMuteState.onVolumeAdjusted(to: peakPositive)
        }
        refreshMasterMuteIndicator()
    }

    private func applyRouteState(_ state: RouteState) {
        rebuildDeviceList(from: state.devices)
        selectedSpeakerIds = state.selectedSpeakerIds
    }

    private func rebuildDeviceList(from raw: [Device]) {
        var hasThis = false
        var dedup: [Device] = []
        var seen: Set<String> = []
        for d in raw {
            if d.kind == .thisDevice { hasThis = true }
            if seen.insert(d.id).inserted {
                dedup.append(d)
            }
        }
        if !hasThis {
            dedup.insert(makeThisDevice(selected: selectedSpeakerIds.isEmpty), at: 0)
        }
        devices = dedup
    }

    private func makeThisDevice(selected: Bool) -> Device {
        DeviceDisplayFormatter.makeThisDevice(
            displayName: thisDeviceNameProvider(),
            selected: selected
        )
    }

    private func encodeDevicesJSON(_ list: [Device]) -> String {
        guard let data = try? JSONEncoder().encode(list),
              let json = String(data: data, encoding: .utf8) else {
            return "[]"
        }
        return json
    }
}

private extension String {
    var nilIfEmpty: String? {
        isEmpty ? nil : self
    }
}
