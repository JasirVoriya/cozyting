package com.cozyting.app.update

import java.net.URI

/**
 * 窝爱听（CozyTing）公开仓库与更新检测只读只走 HTTPS 的配置常量。
 *
 * - 更新清单优先走 Cloudflare 边缘（国内更易达），失败再回退 GitHub raw / Releases API；
 * - 客户端零 Token、零遥测；仅用户主动检查更新或下载 APK / 提交反馈时出网。
 */
object UpdateConfig {
    const val PUBLIC_RELEASE_REPO = "JasirVoriya/cozyting"

    /** 主源：Cloudflare Pages 边缘改写后的 update.json（下载链指向同源 /v1/download）。 */
    const val MANIFEST_PRIMARY_URL =
        "https://cozyting.pages.dev/v1/update.json"

    /** 次源：公开仓库 main 根目录静态 JSON（GitHub raw / Fastly）。 */
    const val MANIFEST_SECONDARY_URL =
        "https://raw.githubusercontent.com/JasirVoriya/cozyting/main/update.json"

    /** 兜底源：公开仓库 GitHub Releases 列表 API（返回最近 30 版，支持跨版本区间日志聚合）。 */
    const val RELEASES_FALLBACK_API_URL =
        "https://api.github.com/repos/JasirVoriya/cozyting/releases?per_page=30"

    /** 浏览器打开的公开 Releases 主页。 */
    const val PUBLIC_RELEASES_WEB_URL =
        "https://github.com/JasirVoriya/cozyting/releases"

    /** 官方 QQ 用户群（纯本地静态信息，仅用户主动点击时跳外链或复制群号）。 */
    const val QQ_GROUP_NAME = "窝爱听·CozyTing用户群"
    const val QQ_GROUP_ID = "1135143212"
    const val QQ_GROUP_JOIN_URL = "https://qm.qq.com/q/QzzN3p3neC"
    const val QQ_GROUP_VERIFY_ANSWER = "窝爱听"

    /** 一键反馈网关（用户主动提交；服务端代开 GitHub Issue）。 */
    const val FEEDBACK_API_URL =
        "https://cozyting.pages.dev/v1/feedback"

    /** 自动静默检查最小间隔：24 小时。 */
    const val AUTO_CHECK_COOLDOWN_MS = 24L * 60L * 60L * 1000L

    /** 纯静态 User-Agent（不携带任何设备型号、系统版本、序列号或局域网信息）。 */
    const val USER_AGENT = "CozyTing-Updater"

    const val CONNECT_TIMEOUT_MS = 8_000
    const val READ_TIMEOUT_MS = 12_000
    const val DOWNLOAD_READ_TIMEOUT_MS = 25_000
    const val FEEDBACK_READ_TIMEOUT_MS = 45_000
    const val MAX_REDIRECTS = 5
    const val MAX_MANIFEST_BYTES = 512 * 1024 // 512 KB 上限，防异常响应 OOM
    const val MAX_APK_BYTES = 128L * 1024L * 1024L // 128 MB 安全上限
    /**
     * 反馈附带日志安全上限（字符）。本机轮转合计约 ≤1.1MB，此处留余量；
     * 仅作异常兜底，正常路径与日志页导出共用 [com.cozyting.app.diag.AppLogStore.buildExportText] 全量内容。
     */
    const val MAX_FEEDBACK_LOG_CHARS = 1_500_000

    /** 单次反馈最多附带截图张数（与边缘网关 `MAX_FEEDBACK_MEDIA_ITEMS` 对齐）。 */
    const val MAX_FEEDBACK_MEDIA_ITEMS = 3

    /**
     * 强制 HTTPS 校验：尽管 Manifest 为局域网音箱保留 `usesCleartextTraffic="true"`，
     * 更新元数据与 APK 下载在代码层严格拒绝 `http://` 明文连接。
     */
    fun isAllowedHttpsUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        return runCatching {
            val uri = URI(trimmed)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }
}
