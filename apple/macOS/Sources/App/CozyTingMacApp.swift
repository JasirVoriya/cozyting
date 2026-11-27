import CozyTingCoreKit
import CozyTingDesignKit
import SwiftUI

@main
struct CozyTingMacApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        // Menu-bar-only lifecycle (Menu Bar Popover + standalone Settings & Update windows)
        // is managed through a single unified NSWindowController layer in `AppDelegate`,
        // keeping the app strictly `.accessory` (zero Dock icon) under LSUIElement.
        Settings {
            SettingsWindowView(
                coordinator: appDelegate.castCoordinator,
                updateService: appDelegate.updateService,
                onAppearanceChanged: { mode in
                    appDelegate.applyAppAppearance(mode)
                },
                onLanguageChanged: { lang in
                    appDelegate.refreshWindowTitles(for: lang)
                },
                onOpenUpdateDetail: { decision in
                    appDelegate.openUpdateWindow(decision: decision)
                }
            )
        }
        .commands {
            CommandGroup(replacing: .appSettings) {
                Button(CozyTingL10n.text(.menuSettings, language: appDelegate.castCoordinator.appLanguage)) {
                    appDelegate.openSettingsWindow()
                }
                .keyboardShortcut(",", modifiers: .command)
            }
        }
    }
}
