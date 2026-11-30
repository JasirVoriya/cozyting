import CryptoKit
import Foundation

public enum DMGDownloadError: Error, Sendable, Equatable {
    case nonHTTPSURL(String)
    case httpStatus(Int)
    case missingExpectedChecksum
    case checksumMismatch(expected: String, actual: String)
    case fileWriteFailed(String)
}

/// HTTPS-only streaming DMG downloader & `CryptoKit.SHA256` verifier (`M9`).
public enum DMGDownloader {
    /// Computes lowercase hex SHA-256 of a file using streaming 64 KB chunks.
    public static func sha256Hex(ofFile url: URL) throws -> String {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var hasher = SHA256()
        while true {
            let chunk = handle.readData(ofLength: 64 * 1024)
            if chunk.isEmpty { break }
            hasher.update(data: chunk)
        }
        let digest = hasher.finalize()
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    /// Computes lowercase hex SHA-256 of in-memory data.
    public static func sha256Hex(of data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    /// Parses standard `SHA256SUMS.txt` lines (`<64-hex>  <filename>`) into `[filename: sha256]`.
    public static func parseSHA256Sums(_ text: String) -> [String: String] {
        var map: [String: String] = [:]
        for rawLine in text.components(separatedBy: .newlines) {
            let parts = rawLine.trimmingCharacters(in: .whitespaces).split(whereSeparator: \.isWhitespace)
            guard parts.count >= 2 else { continue }
            let digest = String(parts[0]).lowercased()
            let filename = String(parts[parts.count - 1]).trimmingCharacters(in: CharacterSet(charactersIn: "*"))
            if digest.count == 64 && digest.allSatisfy({ $0.isHexDigit }) && !filename.isEmpty {
                map[filename] = digest
            }
        }
        return map
    }

    /// Downloads an HTTPS DMG asset into `destinationDirectory`, enforces SHA-256 verification
    /// (from manifest `expectedSHA256` or HTTPS `sha256SumsURL`), and returns the verified local URL.
    public static func downloadAndVerify(
        downloadURLString: String,
        assetName: String,
        expectedSHA256: String,
        sha256SumsURLString: String,
        destinationDirectory: URL = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory,
        transport: any UpdateHTTPTransport = URLSessionUpdateTransport(),
        onProgress: (@Sendable (Double) -> Void)? = nil
    ) async throws -> URL {
        guard UpdateConfig.isAllowedHTTPSURL(downloadURLString),
              let url = URL(string: downloadURLString) else {
            throw DMGDownloadError.nonHTTPSURL(downloadURLString)
        }

        // 1. Resolve authoritative 64-hex SHA-256 first (fail-closed if unavailable).
        var expected = expectedSHA256.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if expected.count != 64,
           UpdateConfig.isAllowedHTTPSURL(sha256SumsURLString),
           let sumsURL = URL(string: sha256SumsURLString) {
            let resp = try await transport.getText(
                url: sumsURL,
                etag: nil,
                accept: "text/plain",
                maxBytes: 128 * 1024
            )
            if case .ok(let body, _) = resp {
                let parsed = parseSHA256Sums(body)
                expected = parsed[assetName] ?? parsed[url.lastPathComponent] ?? ""
            }
        }
        guard expected.count == 64 && expected.allSatisfy({ $0.isHexDigit }) else {
            throw DMGDownloadError.missingExpectedChecksum
        }

        // 2. Chunked download over HTTPS with redirect guard.
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 20
        cfg.timeoutIntervalForResource = 600
        let safeFileName = assetName.isEmpty ? url.lastPathComponent : assetName
        let tempURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("cozyting-dl-\(UUID().uuidString)-\(safeFileName)")
        let delegate = DMGDownloadTaskDelegate(
            maxRedirects: UpdateConfig.maxRedirects,
            tempURL: tempURL,
            onProgress: onProgress
        )
        let session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }

        var req = URLRequest(url: url)
        req.setValue(UpdateConfig.userAgent, forHTTPHeaderField: "User-Agent")

        let downloadedTempURL = try await delegate.runDownload(session: session, request: req)

        // 3. Streaming 64 KB chunked SHA-256 verification.
        let actual: String
        do {
            actual = try sha256Hex(ofFile: downloadedTempURL)
        } catch {
            try? FileManager.default.removeItem(at: downloadedTempURL)
            throw DMGDownloadError.fileWriteFailed(error.localizedDescription)
        }

        guard actual == expected else {
            try? FileManager.default.removeItem(at: downloadedTempURL)
            throw DMGDownloadError.checksumMismatch(expected: expected, actual: actual)
        }

        let finalURL = destinationDirectory.appendingPathComponent(safeFileName)
        do {
            try FileManager.default.createDirectory(at: destinationDirectory, withIntermediateDirectories: true)
            if FileManager.default.fileExists(atPath: finalURL.path) {
                try FileManager.default.removeItem(at: finalURL)
            }
            try FileManager.default.moveItem(at: downloadedTempURL, to: finalURL)
            onProgress?(1.0)
            return finalURL
        } catch {
            try? FileManager.default.removeItem(at: downloadedTempURL)
            throw DMGDownloadError.fileWriteFailed(error.localizedDescription)
        }
    }
}

private final class DMGDownloadTaskDelegate: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
    private let maxRedirects: Int
    private let tempURL: URL
    private let onProgress: (@Sendable (Double) -> Void)?
    private let lock = NSLock()
    private var redirectCount = 0
    private var rejectedError: UpdateTransportError?
    private var statusError: DMGDownloadError?
    private var fileError: DMGDownloadError?
    private var didMoveTempFile = false
    private var continuation: CheckedContinuation<URL, Error>?

    init(
        maxRedirects: Int,
        tempURL: URL,
        onProgress: (@Sendable (Double) -> Void)?
    ) {
        self.maxRedirects = maxRedirects
        self.tempURL = tempURL
        self.onProgress = onProgress
    }

    func runDownload(session: URLSession, request: URLRequest) async throws -> URL {
        let task = session.downloadTask(with: request)
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                lock.withLock {
                    self.continuation = continuation
                }
                task.resume()
            }
        } onCancel: {
            task.cancel()
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let targetURL = request.url, UpdateConfig.isAllowedHTTPSURL(targetURL) else {
            let blocked = request.url?.absoluteString ?? ""
            lock.withLock {
                rejectedError = .nonHTTPSURL(blocked)
            }
            completionHandler(nil)
            return
        }

        let countAfterIncrement: Int = lock.withLock {
            redirectCount += 1
            return redirectCount
        }
        if countAfterIncrement > maxRedirects {
            lock.withLock {
                rejectedError = .tooManyRedirects(countAfterIncrement)
            }
            completionHandler(nil)
            return
        }

        var sanitized = request
        sanitized.setValue(UpdateConfig.userAgent, forHTTPHeaderField: "User-Agent")
        completionHandler(sanitized)
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        if totalBytesExpectedToWrite > 0 {
            let fraction = min(max(Double(totalBytesWritten) / Double(totalBytesExpectedToWrite), 0), 1)
            onProgress?(fraction)
        }
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        guard let http = downloadTask.response as? HTTPURLResponse else {
            lock.withLock { statusError = .httpStatus(0) }
            return
        }
        guard (200...299).contains(http.statusCode) else {
            lock.withLock { statusError = .httpStatus(http.statusCode) }
            return
        }

        do {
            if FileManager.default.fileExists(atPath: tempURL.path) {
                try FileManager.default.removeItem(at: tempURL)
            }
            try FileManager.default.moveItem(at: location, to: tempURL)
            lock.withLock { didMoveTempFile = true }
        } catch {
            lock.withLock { fileError = .fileWriteFailed(error.localizedDescription) }
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didCompleteWithError error: Error?
    ) {
        let state: (
            cont: CheckedContinuation<URL, Error>?,
            redirectErr: UpdateTransportError?,
            statusErr: DMGDownloadError?,
            fileErr: DMGDownloadError?,
            moved: Bool
        ) = lock.withLock {
            let c = continuation
            continuation = nil
            return (c, rejectedError, statusError, fileError, didMoveTempFile)
        }
        guard let cont = state.cont else { return }

        if let redirectErr = state.redirectErr {
            try? FileManager.default.removeItem(at: tempURL)
            cont.resume(throwing: redirectErr)
            return
        }
        if let statusErr = state.statusErr {
            try? FileManager.default.removeItem(at: tempURL)
            cont.resume(throwing: statusErr)
            return
        }
        if let fileErr = state.fileErr {
            try? FileManager.default.removeItem(at: tempURL)
            cont.resume(throwing: fileErr)
            return
        }
        if let error {
            try? FileManager.default.removeItem(at: tempURL)
            cont.resume(throwing: error)
            return
        }
        guard state.moved else {
            cont.resume(throwing: DMGDownloadError.fileWriteFailed("Download finished without temporary file"))
            return
        }
        cont.resume(returning: tempURL)
    }
}
