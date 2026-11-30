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

    /// Renders the full F2 monochrome brand mark as a crisp macOS menu bar Template `NSImage` (20×20 pt).
    /// Paired with a widened `NSStatusItem` slot (`32 pt`) so the system click-highlight circle has
    /// comfortable separation from neighboring status items while keeping the full logo bold inside the circle.
    public static func makeMenuBarBrandTemplateImage(active: Bool) -> NSImage {
        let size = NSSize(width: 20, height: 20)
        let image = NSImage(size: size, flipped: true) { rect in
            let iconSide: CGFloat = 19.2
            let iconRect = CGRect(
                x: (rect.width - iconSide) * 0.5,
                y: (rect.height - iconSide) * 0.5,
                width: iconSide,
                height: iconSide
            )
            let cgPath = CozyHouseBrandShape().path(in: iconRect).cgPath
            guard let ctx = NSGraphicsContext.current?.cgContext else { return false }
            ctx.saveGState()
            ctx.setFillColor(NSColor.black.cgColor)
            ctx.addPath(cgPath)
            ctx.fillPath(using: .evenOdd)

            if active {
                // Crisp casting badge dot with a clear knockout halo at bottom-right,
                // staying strictly inside the system circular highlight without fusing into the house corner.
                let dotCenter = CGPoint(x: rect.minX + 16.4, y: rect.minY + 15.8)
                let haloRadius: CGFloat = 2.45
                let dotRadius: CGFloat = 1.65

                ctx.setBlendMode(.clear)
                ctx.fillEllipse(in: CGRect(
                    x: dotCenter.x - haloRadius,
                    y: dotCenter.y - haloRadius,
                    width: haloRadius * 2,
                    height: haloRadius * 2
                ))

                ctx.setBlendMode(.normal)
                ctx.setFillColor(NSColor.black.cgColor)
                ctx.fillEllipse(in: CGRect(
                    x: dotCenter.x - dotRadius,
                    y: dotCenter.y - dotRadius,
                    width: dotRadius * 2,
                    height: dotRadius * 2
                ))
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
