import CoreAudio
import Foundation

/// Shared, event-driven Core Audio HAL process output monitor (`P1-1`).
///
/// Replaces independent `350ms` + `1000ms` full-tree HAL polling across `AudioSourceAutoDetector`
/// and `NowPlayingBridge` with a single reference-counted HAL listener set:
/// - `kAudioHardwarePropertyProcessObjectList` on `kAudioObjectSystemObject`
/// - `kAudioProcessPropertyIsRunningOutput` on active non-self `AudioObjectID`s
/// - 120 ms coalesced debounce & cached `activeOutputBundleIdentifiers` snapshot
///
/// When zero observers are registered, all HAL listeners are removed so background `.accessory`
/// idle CPU stays near 0%.
public final class AudioProcessMonitor: @unchecked Sendable {
    public static let shared = AudioProcessMonitor()

    private let stateLock = NSLock()
    private let halQueue = DispatchQueue(label: "com.cozyting.macos.audio-process-monitor", qos: .utility)

    private var observers: [UUID: @Sendable (Set<String>) -> Void] = [:]
    private var cachedActiveOutputBundles: Set<String> = []
    private var lastRefreshUptime: TimeInterval = -.infinity

    // Protected strictly on `halQueue`:
    private var isHALListening = false
    private var processListListenerBlock: AudioObjectPropertyListenerBlock?
    private var processOutputListeners: [AudioObjectID: AudioObjectPropertyListenerBlock] = [:]
    private var pendingCoalescedRefresh: DispatchWorkItem?

    public init() {}

    deinit {
        stopHALListenersSync()
    }

    /// Registers an observer that receives coalesced `activeOutputBundleIdentifiers` updates.
    /// Installs Core Audio HAL listeners automatically on the first active observer.
    @discardableResult
    public func addObserver(_ handler: @escaping @Sendable (Set<String>) -> Void) -> UUID {
        let id = UUID()
        let shouldStart: Bool = stateLock.withLock {
            let wasEmpty = observers.isEmpty
            observers[id] = handler
            return wasEmpty
        }
        if shouldStart {
            halQueue.async { [weak self] in
                self?.startHALListenersOnQueue()
            }
        } else {
            let cached = stateLock.withLock { cachedActiveOutputBundles }
            handler(cached)
        }
        return id
    }

    /// Unregisters an observer and tears down all HAL listeners when the last observer leaves.
    public func removeObserver(_ id: UUID) {
        let shouldStop: Bool = stateLock.withLock {
            observers.removeValue(forKey: id)
            return observers.isEmpty
        }
        if shouldStop {
            halQueue.async { [weak self] in
                self?.stopHALListenersOnQueue()
            }
        }
    }

    /// Returns the cached set of outputting bundle identifiers when HAL listeners are active,
    /// or refreshes on demand if the cache is stale (maxAgeSeconds) and no listeners are running.
    public func currentActiveOutputBundleIdentifiers(maxAgeSeconds: TimeInterval = 0.75) -> Set<String> {
        let snapshot: (bundles: Set<String>, age: TimeInterval, hasObservers: Bool) = stateLock.withLock {
            let now = ProcessInfo.processInfo.systemUptime
            return (cachedActiveOutputBundles, now - lastRefreshUptime, !observers.isEmpty)
        }
        if snapshot.hasObservers && snapshot.age < 10.0 {
            return snapshot.bundles
        }
        if snapshot.age >= 0 && snapshot.age <= maxAgeSeconds {
            return snapshot.bundles
        }
        return halQueue.sync {
            refreshSnapshotOnQueue(notifyObservers: false)
        }
    }

    public func isBundleOutputtingAudio(_ bundleIdentifier: String) -> Bool {
        let clean = bundleIdentifier.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return false }
        return currentActiveOutputBundleIdentifiers().contains {
            $0.caseInsensitiveCompare(clean) == .orderedSame
        }
    }

    // MARK: - Core Audio HAL Listener Management (`halQueue`)

    private func startHALListenersOnQueue() {
        let hasObservers = stateLock.withLock { !observers.isEmpty }
        guard hasObservers, !isHALListening else { return }
        isHALListening = true

        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyProcessObjectList,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let block: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            self?.scheduleCoalescedRefreshOnQueue()
        }
        let status = AudioObjectAddPropertyListenerBlock(
            AudioObjectID(kAudioObjectSystemObject),
            &address,
            halQueue,
            block
        )
        if status == noErr {
            processListListenerBlock = block
        }

        _ = refreshSnapshotOnQueue(notifyObservers: true)
    }

    private func stopHALListenersOnQueue() {
        let hasObservers = stateLock.withLock { !observers.isEmpty }
        guard !hasObservers else { return }

        pendingCoalescedRefresh?.cancel()
        pendingCoalescedRefresh = nil

        if let block = processListListenerBlock {
            var address = AudioObjectPropertyAddress(
                mSelector: kAudioHardwarePropertyProcessObjectList,
                mScope: kAudioObjectPropertyScopeGlobal,
                mElement: kAudioObjectPropertyElementMain
            )
            _ = AudioObjectRemovePropertyListenerBlock(
                AudioObjectID(kAudioObjectSystemObject),
                &address,
                halQueue,
                block
            )
            processListListenerBlock = nil
        }

        for (objID, block) in processOutputListeners {
            removeOutputListenerOnQueue(objectID: objID, block: block)
        }
        processOutputListeners.removeAll()
        isHALListening = false

        stateLock.withLock {
            cachedActiveOutputBundles.removeAll()
            lastRefreshUptime = -.infinity
        }
    }

    private func stopHALListenersSync() {
        halQueue.sync {
            pendingCoalescedRefresh?.cancel()
            pendingCoalescedRefresh = nil
            if let block = processListListenerBlock {
                var address = AudioObjectPropertyAddress(
                    mSelector: kAudioHardwarePropertyProcessObjectList,
                    mScope: kAudioObjectPropertyScopeGlobal,
                    mElement: kAudioObjectPropertyElementMain
                )
                _ = AudioObjectRemovePropertyListenerBlock(
                    AudioObjectID(kAudioObjectSystemObject),
                    &address,
                    halQueue,
                    block
                )
                processListListenerBlock = nil
            }
            for (objID, block) in processOutputListeners {
                removeOutputListenerOnQueue(objectID: objID, block: block)
            }
            processOutputListeners.removeAll()
            isHALListening = false
        }
    }

    private func scheduleCoalescedRefreshOnQueue() {
        pendingCoalescedRefresh?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.isHALListening else { return }
            _ = self.refreshSnapshotOnQueue(notifyObservers: true)
        }
        pendingCoalescedRefresh = work
        halQueue.asyncAfter(deadline: .now() + .milliseconds(120), execute: work)
    }

    @discardableResult
    private func refreshSnapshotOnQueue(notifyObservers: Bool) -> Set<String> {
        let processes = ProcessTreeResolver.listAudioProcesses()
        let activeBundles = ProcessTreeResolver.activeOutputBundleIdentifiers(from: processes)
        let now = ProcessInfo.processInfo.systemUptime

        if isHALListening {
            syncPerProcessListenersOnQueue(processes: processes)
        }

        let handlers: [@Sendable (Set<String>) -> Void] = stateLock.withLock {
            cachedActiveOutputBundles = activeBundles
            lastRefreshUptime = now
            return notifyObservers ? Array(observers.values) : []
        }

        for handler in handlers {
            handler(activeBundles)
        }
        return activeBundles
    }

    private func syncPerProcessListenersOnQueue(processes: [AudioProcessInfo]) {
        let selfPID = ProcessInfo.processInfo.processIdentifier
        let activeIDs = Set(
            processes
                .filter { $0.pid != selfPID && $0.objectID != kAudioObjectUnknown }
                .map(\.objectID)
        )

        for (objID, block) in processOutputListeners where !activeIDs.contains(objID) {
            removeOutputListenerOnQueue(objectID: objID, block: block)
            processOutputListeners.removeValue(forKey: objID)
        }

        for objID in activeIDs where processOutputListeners[objID] == nil {
            var address = AudioObjectPropertyAddress(
                mSelector: kAudioProcessPropertyIsRunningOutput,
                mScope: kAudioObjectPropertyScopeGlobal,
                mElement: kAudioObjectPropertyElementMain
            )
            let block: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
                self?.scheduleCoalescedRefreshOnQueue()
            }
            if AudioObjectAddPropertyListenerBlock(objID, &address, halQueue, block) == noErr {
                processOutputListeners[objID] = block
            }
        }
    }

    private func removeOutputListenerOnQueue(
        objectID: AudioObjectID,
        block: @escaping AudioObjectPropertyListenerBlock
    ) {
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioProcessPropertyIsRunningOutput,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        _ = AudioObjectRemovePropertyListenerBlock(objectID, &address, halQueue, block)
    }
}
