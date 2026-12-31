import AppKit
import CozyTingCoreKit
import CozyTingDesignKit
import Observation
import SwiftUI

/// Native `NSStatusItem` + `NSPopover` controller for macOS 14.2+.
///
/// Delivers `docs/MACOS_CLIENT_DESIGN.md` §2.1:
/// - Left-click toggles the `356pt` frosted-glass Style B popover directly above any Space/fullscreen app.
/// - Right-click opens a native context menu (Pause/Resume, Switch to Mac, Settings, Quit).
/// - Scroll-wheel over the status bar icon adjusts master volume by ±5% with zero Accessibility permissions.
@MainActor
public final class MenuBarStatusController: NSObject, NSPopoverDelegate {
    private let castCoordinator: CastCoordinator
    private let onOpenSettings: () -> Void
    private let onOpenQQGroup: (() -> Void)?
    private let onOpenUpdateDetail: (UpdateDecision) -> Void

    private var statusItem: NSStatusItem?
    private let popover = NSPopover()
    nonisolated(unsafe) private var scrollMonitor: Any?
    private var isInvalidated: Bool = false

    public init(
        castCoordinator: CastCoordinator,
        onOpenSettings: @escaping () -> Void,
        onOpenQQGroup: (() -> Void)? = nil,
        onOpenUpdateDetail: @escaping (UpdateDecision) -> Void
    ) {
        self.castCoordinator = castCoordinator
        self.onOpenSettings = onOpenSettings
        self.onOpenQQGroup = onOpenQQGroup
        self.onOpenUpdateDetail = onOpenUpdateDetail
        super.init()
        setupStatusItem()
        setupPopover()
        installScrollWheelMonitor()
        startObservingStatusIcon()
    }

    deinit {
        if let monitor = scrollMonitor {
            NSEvent.removeMonitor(monitor)
        }
    }

    public func invalidate() {
        isInvalidated = true
        if let monitor = scrollMonitor {
            NSEvent.removeMonitor(monitor)
            scrollMonitor = nil
        }
        popover.performClose(nil)
    }

    public func closePopover() {
        popover.performClose(nil)
    }

    /// Shows the control popover anchored to the menu bar icon (idempotent if already open).
    public func showPopover() {
        guard !isInvalidated, let button = statusItem?.button, button.window != nil else { return }
        if popover.isShown {
            NSApp.activate(ignoringOtherApps: true)
            popover.contentViewController?.view.window?.makeKeyAndOrderFront(nil)
            return
        }
        presentPopover(relativeTo: button)
    }

    /// Presents the popover shortly after launch once `NSStatusBar` finishes laying out the status item window.
    public func showPopoverAfterLaunch() {
        Task { @MainActor [weak self] in
            guard let self, !self.isInvalidated else { return }
            for _ in 0..<8 {
                if self.statusItem?.button?.window != nil {
                    self.showPopover()
                    return
                }
                try? await Task.sleep(for: .milliseconds(60))
            }
            self.showPopover()
        }
    }

    public func refreshStatusIcon() {
        guard let button = statusItem?.button else { return }
        let lang = castCoordinator.appLanguage
        let appName = BrandStrings.appDisplayName(for: lang)
        let aggregate = castCoordinator.receiverAggregateState
        let activeVisual = castCoordinator.isCasting && aggregate.status != .allError
        button.image = PlatformAdapters.makeMenuBarBrandTemplateImage(active: activeVisual)
        switch aggregate.status {
        case .idle:
            button.toolTip = appName
        case .allError:
            button.toolTip = "\(appName) · \(CozyTingL10n.text(.statusError, language: lang))"
        case .paused:
            let count = max(aggregate.totalCount, castCoordinator.selectedSpeakerIds.count)
            button.toolTip = "\(appName) · \(CozyTingL10n.format(.statusPausedCount, language: lang, count))"
        case .partialError:
            let count = max(aggregate.totalCount, castCoordinator.selectedSpeakerIds.count)
            button.toolTip = "\(appName) · \(CozyTingL10n.format(.statusPartialErrorCount, language: lang, aggregate.errorCount, count))"
        case .reconnecting:
            let count = max(aggregate.totalCount, castCoordinator.selectedSpeakerIds.count)
            button.toolTip = "\(appName) · \(CozyTingL10n.format(.statusReconnectingCount, language: lang, count))"
        case .casting:
            let count = max(aggregate.totalCount, castCoordinator.selectedSpeakerIds.count)
            button.toolTip = "\(appName) · \(CozyTingL10n.format(.statusCastingCount, language: lang, count))"
        }
    }

    private func setupStatusItem() {
        // Reserve a 32pt horizontal slot so macOS's circular click highlight (~26-28pt)
        // never bleeds into or overlaps neighboring menu bar icons.
        let item = NSStatusBar.system.statusItem(withLength: 32)
        if let button = item.button {
            button.image = PlatformAdapters.makeMenuBarBrandTemplateImage(active: false)
            button.imagePosition = .imageOnly
            button.imageScaling = .scaleNone
            button.target = self
            button.action = #selector(handleStatusItemClick(_:))
            button.sendAction(on: [.leftMouseUp, .rightMouseUp])
        }
        statusItem = item
    }

    private func setupPopover() {
        popover.behavior = .transient
        popover.animates = true
        popover.delegate = self
        let rootView = PopoverControlCardView(
            coordinator: castCoordinator,
            onOpenSettings: { [weak self] in
                self?.closePopover()
                self?.onOpenSettings()
            },
            onOpenUpdateDetail: { [weak self] decision in
                self?.closePopover()
                self?.onOpenUpdateDetail(decision)
            },
            onOpenQQGroup: onOpenQQGroup == nil ? nil : { [weak self] in
                self?.closePopover()
                self?.onOpenQQGroup?()
            }
        )
        let hosting = NSHostingController(rootView: rootView)
        hosting.sizingOptions = [.preferredContentSize]
        popover.contentViewController = hosting
    }

    @objc private func handleStatusItemClick(_ sender: NSStatusBarButton) {
        guard let event = NSApp.currentEvent else {
            togglePopover(relativeTo: sender)
            return
        }
        if event.type == .rightMouseUp || (event.type == .leftMouseUp && event.modifierFlags.contains(.control)) {
            if popover.isShown {
                popover.performClose(nil)
            }
            showContextMenu(for: sender)
        } else {
            togglePopover(relativeTo: sender)
        }
    }

    private func togglePopover(relativeTo button: NSStatusBarButton) {
        if popover.isShown {
            popover.performClose(nil)
        } else {
            presentPopover(relativeTo: button)
        }
    }

    private func presentPopover(relativeTo button: NSStatusBarButton) {
        NSApp.activate(ignoringOtherApps: true)
        castCoordinator.sourceCatalog.refreshCatalog()
        popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
        popover.contentViewController?.view.window?.makeKey()
        popover.contentViewController?.view.window?.makeFirstResponder(nil)
        Task { [weak self] in
            await self?.castCoordinator.discoverDevicesIfStale(minInterval: 30)
        }
    }

    // MARK: - NSPopoverDelegate

    public func popoverWillShow(_ notification: Notification) {
        castCoordinator.setPopoverVisible(true)
    }

    public func popoverDidShow(_ notification: Notification) {
        popover.contentViewController?.view.window?.makeFirstResponder(nil)
    }

    public func popoverDidClose(_ notification: Notification) {
        castCoordinator.setPopoverVisible(false)
    }

    private func showContextMenu(for button: NSStatusBarButton) {
        let menu = NSMenu()
        let lang = castCoordinator.appLanguage
        let appName = BrandStrings.appDisplayName(for: lang)

        if castCoordinator.isCasting {
            let pauseTitle = CozyTingL10n.text(
                castCoordinator.isPaused ? .menuResumeCast : .menuPauseCast,
                language: lang
            )
            let pauseItem = NSMenuItem(title: pauseTitle, action: #selector(menuTogglePause), keyEquivalent: "")
            pauseItem.target = self
            menu.addItem(pauseItem)

            let stopItem = NSMenuItem(
                title: CozyTingL10n.text(.menuSwitchBackToMac, language: lang),
                action: #selector(menuStopCast),
                keyEquivalent: ""
            )
            stopItem.target = self
            menu.addItem(stopItem)
            menu.addItem(.separator())
        }

        let settingsItem = NSMenuItem(
            title: CozyTingL10n.text(.menuSettings, language: lang),
            action: #selector(menuOpenSettings),
            keyEquivalent: ","
        )
        settingsItem.target = self
        menu.addItem(settingsItem)

        if onOpenQQGroup != nil {
            let qqItem = NSMenuItem(
                title: CozyTingL10n.text(.menuQqGroup, language: lang),
                action: #selector(menuOpenQQGroup),
                keyEquivalent: ""
            )
            qqItem.target = self
            menu.addItem(qqItem)
        }

        menu.addItem(.separator())

        let quitItem = NSMenuItem(
            title: CozyTingL10n.format(.menuQuitApp, language: lang, appName),
            action: #selector(menuQuit),
            keyEquivalent: "q"
        )
        quitItem.target = self
        menu.addItem(quitItem)

        menu.popUp(positioning: nil, at: NSPoint(x: 0, y: button.bounds.height + 4), in: button)
    }

    private func installScrollWheelMonitor() {
        scrollMonitor = NSEvent.addLocalMonitorForEvents(matching: .scrollWheel) { [weak self] event in
            guard let self,
                  let button = self.statusItem?.button,
                  let btnWindow = button.window,
                  event.window === btnWindow else {
                return event
            }
            let dy = event.scrollingDeltaY
            if abs(dy) > 0.5 {
                let delta = dy > 0 ? 5 : -5
                Task { @MainActor [weak self] in
                    await self?.castCoordinator.stepMasterVolume(by: delta)
                }
            }
            return event
        }
    }

    private func startObservingStatusIcon() {
        guard !isInvalidated else { return }
        withObservationTracking {
            _ = castCoordinator.isCasting
            _ = castCoordinator.isPaused
            _ = castCoordinator.selectedSpeakerIds.count
            _ = castCoordinator.receiverStatsByIP
            _ = castCoordinator.engineStats
            _ = castCoordinator.appLanguage
            refreshStatusIcon()
        } onChange: { [weak self] in
            Task { @MainActor [weak self] in
                self?.startObservingStatusIcon()
            }
        }
    }

    @objc private func menuTogglePause() {
        Task { await castCoordinator.togglePauseResume() }
    }

    @objc private func menuStopCast() {
        Task { await castCoordinator.selectThisDevice() }
    }

    @objc private func menuOpenSettings() {
        onOpenSettings()
    }

    @objc private func menuOpenQQGroup() {
        onOpenQQGroup?()
    }

    @objc private func menuQuit() {
        NSApp.terminate(nil)
    }
}
