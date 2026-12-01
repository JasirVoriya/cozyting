import Foundation

/// 用户主动反馈：仅 POST 到 Cloudflare 边缘网关，代开公开 GitHub Issue。
/// 网关以 `feedback_id` 建一包资源（meta / logs / media），并与 GitHub Issue 双向可追溯。
public enum FeedbackClient {
    public struct MediaItem: Sendable, Equatable {
        public let contentType: String
        public let dataBase64: String

        public init(contentType: String, dataBase64: String) {
            self.contentType = contentType
            self.dataBase64 = dataBase64
        }
    }

    public enum Result: Sendable, Equatable {
        case ok(
            issueNumber: Int?,
            htmlURL: URL?,
            feedbackId: String?,
            packURL: URL?,
            logsURL: URL?
        )
        case err(message: String)
    }

    public static let feedbackAPIURL = URL(string: "https://api.cozyting.workers.dev/v1/feedback")!
    /// 与 Android `UpdateConfig.MAX_FEEDBACK_LOG_CHARS` / Worker `MAX_FEEDBACK_LOGS` 对齐；本机轮转全量兜底。
    public static let maxLogChars = 1_500_000
    /// 与 Worker `MAX_FEEDBACK_MEDIA_ITEMS` 对齐。
    public static let maxMediaItems = 3

    public static func submit(
        category: String,
        description: String,
        platform: String,
        deviceName: String,
        model: String,
        oemRom: String,
        osRelease: String,
        appVersion: String,
        logs: String?,
        media: [MediaItem] = []
    ) async -> Result {
        guard UpdateConfig.isAllowedHTTPSURL(feedbackAPIURL) else {
            return .err(message: "invalid feedback url")
        }

        var payload: [String: Any] = [
            "category": category,
            "description": description,
            "platform": platform,
            "app_version": appVersion,
            "device_name": deviceName,
            "device_model": deviceName,
            "model": model,
            "oem_rom": oemRom,
            "android_release": osRelease, // Worker 字段名沿用；macOS 填入系统版本字符串
            "android_sdk": 0,
        ]
        if let logs, !logs.isEmpty {
            payload["logs"] = String(logs.prefix(maxLogChars))
        }
        if !media.isEmpty {
            payload["media"] = media.prefix(maxMediaItems).map { item in
                [
                    "content_type": item.contentType,
                    "data_base64": item.dataBase64,
                ]
            }
        }

        guard let body = try? JSONSerialization.data(withJSONObject: payload) else {
            return .err(message: "invalid payload")
        }

        var request = URLRequest(url: feedbackAPIURL)
        request.httpMethod = "POST"
        request.timeoutInterval = 45
        request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue(UpdateConfig.userAgent, forHTTPHeaderField: "User-Agent")
        request.httpBody = body

        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            let code = (response as? HTTPURLResponse)?.statusCode ?? -1
            let text = String(data: data, encoding: .utf8) ?? ""
            guard (200...299).contains(code) else {
                if let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                   let err = obj["error"] as? String, !err.isEmpty {
                    return .err(message: err)
                }
                return .err(message: text.isEmpty ? "HTTP \(code)" : text)
            }
            let obj = (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
            let number = obj["number"] as? Int
            let html = (obj["html_url"] as? String).flatMap(URL.init(string:))
            let feedbackId = obj["feedback_id"] as? String
            let packURL = (obj["pack_url"] as? String).flatMap(URL.init(string:))
            let logsURL = (obj["logs_url"] as? String).flatMap(URL.init(string:))
            return .ok(
                issueNumber: number,
                htmlURL: html,
                feedbackId: feedbackId,
                packURL: packURL,
                logsURL: logsURL
            )
        } catch {
            return .err(message: error.localizedDescription)
        }
    }
}
