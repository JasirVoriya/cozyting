import AppKit
import CozyTingCoreKit
import CozyTingDesignKit
import SwiftUI

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate {
    let preferences = PreferencesStore()
    let logManager = CozyTingLogManager()
    private(set) lazy var castCoordinator = CastCoordinator(
        preferences: preferences,
        logManager: logManager
    )
    private(set) lazy var updateService = UpdateService(preferences: preferences)

    private var menuBarController: MenuBarStatusController?
    private var settingsWindowController: NSWindowController?
    private var updateWindowController: NSWindowController?
    private var qqGroupWindowController: NSWindowController?

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)
        MuteGuard.shared.installTerminationHooks()
        logManager.initializeCoreLog()
        CozyTingCoreBridge.setVolumeGuardPolicy(
            enabled: preferences.volumeGuardEnabled,
            safeLimit: Int32(preferences.volumeGuardSafeLimit)
        )
        CozyTingCoreBridge.setAuthMode(preferences.authMode)
        applyAppAppearance(preferences.themeMode)
        castCoordinator.attachUpdateService(updateService)

        menuBarController = MenuBarStatusController(
            castCoordinator: castCoordinator,
            onOpenSettings: { [weak self] in
                self?.openSettingsWindow()
            },
            onOpenQQGroup: { [weak self] in
                self?.openQQGroupWindow()
            },
            onOpenUpdateDetail: { [weak self] decision in
                self?.openUpdateWindow(decision: decision)
            }
        )

        logManager.runtimeLogger.info(tag: "App", "CozyTingMac launched (Menu Bar Utility · Frosted Glass)")
        castCoordinator.refreshWifiFrequency()

        // Present the menu bar popover on manual launch so users immediately see where CozyTing lives.
        menuBarController?.showPopoverAfterLaunch()

        Task { [weak self] in
            guard let self else { return }
            await self.castCoordinator.discoverDevices(manual: false)
            _ = await self.updateService.maybeAutoCheck()
            await self.castCoordinator.syncUpdatePresentation(from: self.updateService)
        }
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        menuBarController?.showPopover()
        return false
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
    }

    func applicationWillTerminate(_ notification: Notification) {
        castCoordinator.stopCastSyncForTermination()
        menuBarController?.invalidate()
        logManager.runtimeLogger.info(tag: "App", "CozyTingMac terminating (4-step teardown complete)")
        logManager.runtimeLogger.flush()
    }

    func applyAppAppearance(_ mode: ThemeMode) {
        switch mode {
        case .system:
            NSApp.appearance = nil
        case .light:
            NSApp.appearance = NSAppearance(named: .aqua)
        case .dark:
            NSApp.appearance = NSAppearance(named: .darkAqua)
        }
    }

    func openSettingsWindow(openQQGroup: Bool = false) {
        NSApp.activate(ignoringOtherApps: true)

        if let existing = settingsWindowController?.window {
            existing.title = CozyTingL10n.text(.settingsTitle, language: castCoordinator.appLanguage)
            if existing.isMiniaturized {
                existing.deminiaturize(nil)
            }
            existing.makeKeyAndOrderFront(nil)
            if openQQGroup {
                NotificationCenter.default.post(name: .cozyTingOpenQQGroupSheet, object: nil)
            }
            return
        }

        let content = SettingsWindowView(
            coordinator: castCoordinator,
            updateService: updateService,
            openQQGroupOnAppear: openQQGroup,
            onAppearanceChanged: { [weak self] mode in
                self?.applyAppAppearance(mode)
            },
            onLanguageChanged: { [weak self] lang in
                self?.refreshWindowTitles(for: lang)
            },
            onOpenUpdateDetail: { [weak self] decision in
                self?.openUpdateWindow(decision: decision)
            }
        )
        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 540, height: 640),
            styleMask: [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView],
            backing: .buffered,
            defer: false
        )
        let hosting = NSHostingController(rootView: content)
        hosting.sizingOptions = [.minSize]
        window.title = CozyTingL10n.text(.settingsTitle, language: castCoordinator.appLanguage)
        window.titlebarAppearsTransparent = true
        window.isOpaque = false
        window.backgroundColor = .clear
        window.contentViewController = hosting
        window.setContentSize(NSSize(width: 540, height: 640))
        window.contentMinSize = NSSize(width: 500, height: 520)
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.center()
        let controller = NSWindowController(window: window)
        settingsWindowController = controller
        controller.showWindow(nil)
        window.makeKeyAndOrderFront(nil)
    }

    func openUpdateWindow(decision: UpdateDecision) {
        NSApp.activate(ignoringOtherApps: true)

        let title = CozyTingL10n.text(.updateDialogTitle, language: castCoordinator.appLanguage)
        let content = UpdateDetailWindowContainerView(
            coordinator: castCoordinator,
            decision: decision,
            onSkipVersion: { [weak self] tag in
                guard let self else { return }
                Task { @MainActor in
                    await self.castCoordinator.skipUpdateVersion(tag)
                    self.updateWindowController?.close()
                }
            },
            onDismiss: { [weak self] in
                self?.updateWindowController?.close()
            },
            onOpenQQGroup: { [weak self] in
                self?.openQQGroupWindow()
            }
        )

        if let existing = updateWindowController?.window {
            let hosting = NSHostingController(rootView: content)
            hosting.sizingOptions = [.minSize]
            existing.title = title
            existing.contentViewController = hosting
            if existing.isMiniaturized {
                existing.deminiaturize(nil)
            }
            existing.makeKeyAndOrderFront(nil)
            return
        }

        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 460, height: 470),
            styleMask: [.titled, .closable, .fullSizeContentView],
            backing: .buffered,
            defer: false
        )
        let hosting = NSHostingController(rootView: content)
        hosting.sizingOptions = [.minSize]
        window.title = title
        window.titleVisibility = .hidden
        window.titlebarAppearsTransparent = true
        window.isMovableByWindowBackground = true
        window.isOpaque = false
        window.backgroundColor = .clear
        window.contentViewController = hosting
        window.setContentSize(NSSize(width: 460, height: 470))
        window.contentMinSize = NSSize(width: 420, height: 360)
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.center()
        let controller = NSWindowController(window: window)
        updateWindowController = controller
        controller.showWindow(nil)
        window.makeKeyAndOrderFront(nil)
    }

    func openQQGroupWindow() {
        NSApp.activate(ignoringOtherApps: true)

        let title = CozyTingL10n.text(.qqGroupDialogTitle, language: castCoordinator.appLanguage)
        let content = QQGroupWindowContainerView(
            coordinator: castCoordinator,
            onDismiss: { [weak self] in
                self?.qqGroupWindowController?.close()
            }
        )

        if let existing = qqGroupWindowController?.window {
            let hosting = NSHostingController(rootView: content)
            hosting.sizingOptions = [.minSize]
            existing.title = title
            existing.contentViewController = hosting
            if existing.isMiniaturized {
                existing.deminiaturize(nil)
            }
            existing.makeKeyAndOrderFront(nil)
            return
        }

        let window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 416, height: 500),
            styleMask: [.titled, .closable, .fullSizeContentView],
            backing: .buffered,
            defer: false
        )
        let hosting = NSHostingController(rootView: content)
        hosting.sizingOptions = [.minSize]
        window.title = title
        window.titleVisibility = .hidden
        window.titlebarAppearsTransparent = true
        window.isMovableByWindowBackground = true
        window.isOpaque = false
        window.backgroundColor = .clear
        window.contentViewController = hosting
        window.setContentSize(NSSize(width: 416, height: 500))
        window.contentMinSize = NSSize(width: 400, height: 420)
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.center()
        let controller = NSWindowController(window: window)
        qqGroupWindowController = controller
        controller.showWindow(nil)
        window.makeKeyAndOrderFront(nil)
    }

    func refreshWindowTitles(for language: AppLanguage) {
        settingsWindowController?.window?.title = CozyTingL10n.text(.settingsTitle, language: language)
        updateWindowController?.window?.title = CozyTingL10n.text(.updateDialogTitle, language: language)
        qqGroupWindowController?.window?.title = CozyTingL10n.text(.qqGroupDialogTitle, language: language)
    }
}

/// Standalone translucent window wrapper for `CozyQQGroupSheetView`, avoiding SwiftUI `.sheet`
/// clipping or transient dismissal inside `NSPopover`.
private struct QQGroupWindowContainerView: View {
    @Bindable var coordinator: CastCoordinator
    let onDismiss: () -> Void

    @Environment(\.colorScheme) private var systemColorScheme

    private var effectiveScheme: ColorScheme {
        PlatformAdapters.preferredColorScheme(for: coordinator.themeMode) ?? systemColorScheme
    }

    private var palette: DesignTokens.ThemePalette {
        DesignTokens.ThemePalette.palette(for: effectiveScheme)
    }

    private var qrImage: Image? {
        guard let url = Bundle.main.url(forResource: "qq-group-qr", withExtension: "png"),
              let nsImage = NSImage(contentsOf: url) else {
            return nil
        }
        return Image(nsImage: nsImage)
    }

    var body: some View {
        ZStack {
            VisualEffectBackground(
                material: .underWindowBackground,
                blendingMode: .behindWindow,
                state: .followsWindowActiveState
            )
            .ignoresSafeArea()

            CozyQQGroupSheetView(
                language: coordinator.appLanguage,
                palette: palette,
                qrImage: qrImage,
                onOpenJoinURL: {
                    NSWorkspace.shared.open(UpdateConfig.qqGroupJoinURL)
                },
                onSaveQR: {
                    guard let src = Bundle.main.url(forResource: "qq-group-qr", withExtension: "png"),
                          let downloads = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first else {
                        return
                    }
                    let dst = downloads.appendingPathComponent("cozyting-qq-group-qr.png")
                    try? FileManager.default.removeItem(at: dst)
                    if (try? FileManager.default.copyItem(at: src, to: dst)) != nil {
                        NSWorkspace.shared.activateFileViewerSelecting([dst])
                    }
                },
                onUserInteraction: {
                    coordinator.recordQQGroupInteraction()
                },
                preferences: coordinator.preferences,
                onClose: onDismiss
            )
            .padding(.top, 12)
        }
        .frame(minWidth: 400, idealWidth: 416)
        .preferredColorScheme(PlatformAdapters.preferredColorScheme(for: coordinator.themeMode))
    }
}

/// Standalone translucent window wrapper for `CozyUpdateDetailSheetView`, avoiding SwiftUI `.sheet`
/// clipping or transient dismissal inside `NSPopover`.
private struct UpdateDetailWindowContainerView: View {
    @Bindable var coordinator: CastCoordinator
    let decision: UpdateDecision
    let onSkipVersion: (String) -> Void
    let onDismiss: () -> Void
    let onOpenQQGroup: () -> Void

    @Environment(\.colorScheme) private var systemColorScheme

    private var effectiveScheme: ColorScheme {
        PlatformAdapters.preferredColorScheme(for: coordinator.themeMode) ?? systemColorScheme
    }

    private var palette: DesignTokens.ThemePalette {
        DesignTokens.ThemePalette.palette(for: effectiveScheme)
    }

    var body: some View {
        ZStack {
            VisualEffectBackground(
                material: .underWindowBackground,
                blendingMode: .behindWindow,
                state: .followsWindowActiveState
            )
            .ignoresSafeArea()

            CozyUpdateDetailSheetView(
                decision: decision,
                language: coordinator.appLanguage,
                palette: palette,
                onOpenReleasePage: { url in NSWorkspace.shared.open(url) },
                onOpenDownloadedDMG: { url in
                    NSWorkspace.shared.activateFileViewerSelecting([url])
                },
                onSkipVersion: { onSkipVersion(decision.latestTag) },
                onDismiss: onDismiss,
                onOpenQQGroup: onOpenQQGroup
            )
            .padding(.top, 12)
        }
        .frame(minWidth: 420, idealWidth: 460)
        .preferredColorScheme(PlatformAdapters.preferredColorScheme(for: coordinator.themeMode))
    }
}
