import CozyTingCoreKit
import SwiftUI

public enum FrostedSurfaceStyle: Sendable {
    case sheet
    case popover
}

public extension View {
    /// Disables system focus rings on macOS 14+ and iOS 17+ while keeping iOS 16 compatibility.
    @ViewBuilder
    func cozyFocusEffectDisabled() -> some View {
        if #available(macOS 14.0, iOS 17.0, *) {
            self.focusEffectDisabled()
        } else {
            self
        }
    }
}

#if os(macOS)
import AppKit

public typealias PlatformColor = NSColor
public typealias PlatformImage = NSImage

private struct MacFrostedVisualEffectView: NSViewRepresentable {
    let material: NSVisualEffectView.Material
    let blendingMode: NSVisualEffectView.BlendingMode
    let state: NSVisualEffectView.State

    func makeNSView(context: Context) -> NSVisualEffectView {
        let view = NSVisualEffectView()
        view.material = material
        view.blendingMode = blendingMode
        view.state = state
        return view
    }

    func updateNSView(_ nsView: NSVisualEffectView, context: Context) {
        nsView.material = material
        nsView.blendingMode = blendingMode
        nsView.state = state
    }
}

public struct PlatformFrostedBackground: View {
    public let style: FrostedSurfaceStyle

    public init(style: FrostedSurfaceStyle = .sheet) {
        self.style = style
    }

    public var body: some View {
        switch style {
        case .sheet:
            MacFrostedVisualEffectView(
                material: .popover,
                blendingMode: .withinWindow,
                state: .active
            )
            .ignoresSafeArea()
        case .popover:
            MacFrostedVisualEffectView(
                material: .popover,
                blendingMode: .behindWindow,
                state: .active
            )
            .ignoresSafeArea()
        }
    }
}

public enum PlatformAdapters {
    public static func copyToPasteboard(_ text: String) {
        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.setString(text, forType: .string)
    }

    public static func templateImage(from image: NSImage) -> Image {
        image.isTemplate = true
        return Image(nsImage: image)
    }

    public static func preferredColorScheme(for themeMode: ThemeMode) -> ColorScheme? {
        switch themeMode {
        case .system: return nil
        case .light: return .light
        case .dark: return .dark
        }
    }

    /// Renders the F2 monochrome brand mark as a crisp macOS menu bar Template `NSImage` (18×18 pt).
    public static func makeMenuBarBrandTemplateImage(active: Bool) -> NSImage {
        let size = NSSize(width: 18, height: 18)
        let image = NSImage(size: size, flipped: true) { rect in
            let cgPath = CozyHouseBrandShape().path(in: rect).cgPath
            guard let ctx = NSGraphicsContext.current?.cgContext else { return false }
            ctx.saveGState()
            ctx.setFillColor(NSColor.black.cgColor)
            ctx.addPath(cgPath)
            ctx.fillPath(using: .evenOdd)

            if active {
                // Subtle solid status dot in bottom-right corner when actively casting.
                let dotRect = CGRect(x: rect.maxX - 4.5, y: rect.maxY - 4.5, width: 4.0, height: 4.0)
                ctx.fillEllipse(in: dotRect)
            }
            ctx.restoreGState()
            return true
        }
        image.isTemplate = true
        return image
    }
}
#elseif os(iOS)
import UIKit

public typealias PlatformColor = UIColor
public typealias PlatformImage = UIImage

public enum PlatformAdapters {
    public static func copyToPasteboard(_ text: String) {
        UIPasteboard.general.string = text
    }

    public static func templateImage(from image: UIImage) -> Image {
        Image(uiImage: image.withRenderingMode(.alwaysTemplate))
    }

    public static func preferredColorScheme(for themeMode: ThemeMode) -> ColorScheme? {
        switch themeMode {
        case .system: return nil
        case .light: return .light
        case .dark: return .dark
        }
    }
}

public struct PlatformFrostedBackground: View {
    public let style: FrostedSurfaceStyle

    public init(style: FrostedSurfaceStyle = .sheet) {
        self.style = style
    }

    public var body: some View {
        switch style {
        case .sheet:
            Rectangle()
                .fill(.regularMaterial)
                .ignoresSafeArea()
        case .popover:
            Rectangle()
                .fill(.ultraThinMaterial)
                .ignoresSafeArea()
        }
    }
}
#endif
