import CozyTingCoreKit
import Foundation
#if os(macOS)
import AppKit
#elseif os(iOS)
import UIKit
#endif

/// 反馈截图压缩：多档缩边 + JPEG 质量回退，对齐边缘网关单张约 450KB 上限。
enum FeedbackMediaCodec {
    static let maxItems = FeedbackClient.maxMediaItems
    static let maxBytes = 450 * 1024
    private static let edgeSteps: [CGFloat] = [1600, 1280, 1024, 800, 640]

    static func encodeImageData(_ data: Data) -> FeedbackClient.MediaItem? {
        #if os(macOS)
        guard let image = NSImage(data: data) else { return nil }
        guard let cgImage = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
            return nil
        }
        return encodeCGImage(cgImage)
        #elseif os(iOS)
        guard let image = UIImage(data: data) else { return nil }
        guard let cgImage = image.cgImage else { return nil }
        return encodeCGImage(cgImage)
        #else
        return nil
        #endif
    }

    private static func encodeCGImage(_ image: CGImage) -> FeedbackClient.MediaItem? {
        for edge in edgeSteps {
            let scaled = scaleCGImage(image, maxEdge: edge)
            if let item = jpegItem(from: scaled) {
                return item
            }
        }
        return nil
    }

    private static func scaleCGImage(_ image: CGImage, maxEdge: CGFloat) -> CGImage {
        let width = CGFloat(image.width)
        let height = CGFloat(image.height)
        let longest = max(width, height)
        guard longest > maxEdge else { return image }
        let ratio = maxEdge / longest
        let tw = max(1, Int((width * ratio).rounded()))
        let th = max(1, Int((height * ratio).rounded()))
        guard let ctx = CGContext(
            data: nil,
            width: tw,
            height: th,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else {
            return image
        }
        ctx.interpolationQuality = .high
        ctx.draw(image, in: CGRect(x: 0, y: 0, width: tw, height: th))
        return ctx.makeImage() ?? image
    }

    private static func jpegItem(from image: CGImage) -> FeedbackClient.MediaItem? {
        #if os(macOS)
        let rep = NSBitmapImageRep(cgImage: image)
        var quality: CGFloat = 0.88
        while quality >= 0.28 {
            guard let data = rep.representation(
                using: .jpeg,
                properties: [.compressionFactor: quality]
            ) else {
                break
            }
            if data.count <= maxBytes {
                return FeedbackClient.MediaItem(
                    contentType: "image/jpeg",
                    dataBase64: data.base64EncodedString()
                )
            }
            quality -= 0.08
        }
        return nil
        #elseif os(iOS)
        let ui = UIImage(cgImage: image)
        var quality: CGFloat = 0.88
        while quality >= 0.28 {
            guard let data = ui.jpegData(compressionQuality: quality) else { break }
            if data.count <= maxBytes {
                return FeedbackClient.MediaItem(
                    contentType: "image/jpeg",
                    dataBase64: data.base64EncodedString()
                )
            }
            quality -= 0.08
        }
        return nil
        #else
        return nil
        #endif
    }
}
