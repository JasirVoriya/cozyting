package com.cozyting.app.update

import com.cozyting.app.diag.DeviceEnvInfo
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * 用户主动反馈上报客户端：仅 POST 到 Cloudflare 边缘网关，不落本地账号体系。
 * 设备字段与 [DeviceEnvInfo] 对齐，供 Issue 正文展示商品名与 OEM ROM。
 */
object FeedbackClient {

    data class Payload(
        val category: String,
        val description: String,
        val env: DeviceEnvInfo,
        val logs: String?,
    )

    sealed class Result {
        data class Ok(val issueNumber: Int?, val htmlUrl: String?) : Result()
        data class Err(val message: String) : Result()
    }

    fun submit(payload: Payload): Result {
        if (!UpdateConfig.isAllowedHttpsUrl(UpdateConfig.FEEDBACK_API_URL)) {
            return Result.Err("invalid feedback url")
        }
        val env = payload.env
        val body = JSONObject()
            .put("category", payload.category)
            .put("description", payload.description.trim())
            .put("platform", "android")
            .put("app_version", env.appVersion)
            .put("app_version_code", env.appVersionCode)
            .put("device_name", env.displayDeviceName)
            .put("market_name", env.marketName)
            .put("brand", env.brand)
            .put("manufacturer", env.manufacturer)
            .put("model", env.modelCode)
            .put("device_model", env.displayDeviceName) // 兼容旧 Worker 标题字段
            .put("oem_rom", env.oemRomLabel)
            .put("build_display", env.buildDisplay)
            .put("android_release", env.androidRelease)
            .put("android_sdk", env.androidSdk)
            .put("logs", payload.logs?.take(UpdateConfig.MAX_FEEDBACK_LOG_CHARS) ?: JSONObject.NULL)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(UpdateConfig.FEEDBACK_API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = UpdateConfig.CONNECT_TIMEOUT_MS
                readTimeout = UpdateConfig.FEEDBACK_READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", UpdateConfig.USER_AGENT)
                setFixedLengthStreamingMode(body.size)
            }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { inp ->
                BufferedReader(InputStreamReader(inp, StandardCharsets.UTF_8)).readText()
            }.orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).optString("error").ifBlank { text } }
                    .getOrDefault(text)
                    .ifBlank { "HTTP $code" }
                return Result.Err(msg)
            }
            val json = JSONObject(text)
            Result.Ok(
                issueNumber = json.optInt("number").takeIf { it > 0 },
                htmlUrl = json.optString("html_url").takeIf { it.isNotBlank() },
            )
        } catch (e: Exception) {
            Result.Err(e.message ?: "network error")
        } finally {
            conn?.disconnect()
        }
    }
}
