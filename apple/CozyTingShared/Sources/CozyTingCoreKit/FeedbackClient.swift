import Foundation

/// 用户主动反馈：仅 POST 到 Cloudflare 边缘网关，代开公开 GitHub Issue。
public enum FeedbackClient {
    public enum Result: Sendable, Equatable {
        case ok(issueNumber: Int?, htmlURL: URL?)
        case err(message: String)
    }

    public static let feedbackAPIURL = URL(string: "https://api.cozyting.workers.dev/v1/feedback")!
    /// 与 Android `UpdateConfig.MAX_FEEDBACK_LOG_CHARS` / Worker `MAX_FEEDBACK_LOGS` 对齐；本机轮转全量兜底。
    public static let maxLogChars = 1_500_000

    public static func submit(
        category: String,
        description: String,
        platform: String,
        deviceName: String,
        model: String,
        oemRom: String,
        osRelease: String,
        appVersion: String,
        logs: String?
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

        guard let body = try? JSONSerialization.data(withJSONObject: payload) else {
            return .err(message: "invalid payload")
        }

        var request = URLRequest(url: feedbackAPIURL)
        request.httpMethod = "POST"
        request.timeoutInterval = 20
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
            return .ok(issueNumber: number, htmlURL: html)
        } catch {
            return .err(message: error.localizedDescription)
        }
    }
}
