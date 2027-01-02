package com.cozyting.app.compat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi

/**
 * 隔离 Android 16（API 36+）原生 Live Updates（状态栏实时胶囊 / Promoted Ongoing）相关能力，
 * 确保 `minSdk = 29` 与 Lint `NewApi` 零告警，且 Android 10–15 平滑降级为普通前台常驻通知。
 *
 * 合规红线：
 * - 不使用 `RemoteViews`（`setCustomContentView` 等），不使用 `setColorized(true)`；
 * - 独立静默 `IMPORTANCE_DEFAULT` 渠道（无铃声、无震动、无呼吸灯），配合 `setOnlyAlertOnce(true)` 与 `setOngoing(true)`；
 * - 仅在 API 36+ 且用户未在设置页关闭时附加 `EXTRA_REQUEST_PROMOTED_ONGOING` 与超简短胶囊文本 `setShortCriticalText`。
 */
object LiveUpdateNotificationCompat {
    const val MIN_LIVE_UPDATE_SDK = 36

    /** Android 16 Live Updates 标准请求键（与 NotificationCompat.setRequestPromotedOngoing 一致）。 */
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    /** 状态栏胶囊短文本推荐上限（过长会被系统截断）。 */
    const val MAX_SHORT_CRITICAL_TEXT_LENGTH = 8

    fun isSupported(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= MIN_LIVE_UPDATE_SDK

    fun shouldUseLiveUpdates(
        userEnabled: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = userEnabled && isSupported(sdkInt)

    /**
     * 创建满足 Android 16 Live Updates 要求的静默通知渠道（importance >= IMPORTANCE_DEFAULT，
     * 显式关闭声音、震动、呼吸灯与桌面角标）。
     */
    fun createSilentLiveChannel(
        channelId: String,
        name: CharSequence,
        description: String,
    ): NotificationChannel = NotificationChannel(
        channelId,
        name,
        NotificationManager.IMPORTANCE_DEFAULT,
    ).apply {
        this.description = description
        setSound(null, null)
        enableVibration(false)
        enableLights(false)
        setShowBadge(false)
    }

    /** 清理并限制胶囊短文本长度，避免空白或超长字符串导致状态栏胶囊显示异常。 */
    fun sanitizeShortCriticalText(raw: String?): String? {
        val cleaned = raw
            ?.replace(Regex("""\s+"""), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        if (cleaned.length <= MAX_SHORT_CRITICAL_TEXT_LENGTH) return cleaned
        return cleaned.take(MAX_SHORT_CRITICAL_TEXT_LENGTH - 1) + "…"
    }

    /**
     * 当且仅当 API 36+ 且用户开启时，为已满足 ongoing / 非 RemoteViews / 非 colorized 规范的通知请求
     * Live Updates 提升并写入状态栏短文本；其他情况保持原样降级。
     *
     * @return 是否已附加 Live Updates 提升请求。
     */
    fun applyLiveUpdate(
        builder: Notification.Builder,
        enabled: Boolean,
        shortCriticalText: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
        shortCriticalTextApplier: ((Notification.Builder, String) -> Unit)? = null,
    ): Boolean {
        if (!shouldUseLiveUpdates(userEnabled = enabled, sdkInt = sdkInt)) {
            return false
        }
        builder.addExtras(
            Bundle().apply {
                putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            },
        )
        val sanitized = sanitizeShortCriticalText(shortCriticalText)
        if (sanitized != null) {
            when {
                shortCriticalTextApplier != null -> shortCriticalTextApplier(builder, sanitized)
                Build.VERSION.SDK_INT >= MIN_LIVE_UPDATE_SDK -> Api36.setShortCriticalText(builder, sanitized)
            }
        }
        return true
    }

    fun canPostPromotedNotifications(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (!isSupported(sdkInt) || Build.VERSION.SDK_INT < MIN_LIVE_UPDATE_SDK) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return Api36.canPostPromotedNotifications(nm)
    }

    fun hasPromotableCharacteristics(
        notification: Notification,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (!isSupported(sdkInt) || Build.VERSION.SDK_INT < MIN_LIVE_UPDATE_SDK) return false
        return Api36.hasPromotableCharacteristics(notification)
    }

    @RequiresApi(36)
    private object Api36 {
        fun setShortCriticalText(builder: Notification.Builder, text: String) {
            runCatching { builder.setShortCriticalText(text) }
        }

        fun canPostPromotedNotifications(nm: NotificationManager): Boolean =
            runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)

        fun hasPromotableCharacteristics(notification: Notification): Boolean =
            runCatching { notification.hasPromotableCharacteristics() }.getOrDefault(false)
    }
}
