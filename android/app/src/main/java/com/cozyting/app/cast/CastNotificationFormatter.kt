package com.cozyting.app.cast

import android.content.Context
import com.cozyting.app.R
import com.cozyting.app.capture.CaptureScopeMode
import org.json.JSONObject

/**
 * 投送前台常驻通知文案格式化器（纯逻辑，零 Android Framework 依赖，供单测直接覆盖）。
 *
 * 设计原则（方案 2）：
 * - 标题直指状态与音源名（如「正在投送 · 汽水音乐」），不再暴露「无感/选定 App/配置延迟/E2E估」等工程术语；
 * - 锁屏/收起态严格单行定长：1 台直接显示真实音箱名；≥ 2 台统一用简洁计数（如「2 台设备同步播放」），
 *   仅在存在重连或断开设备时聚合提醒异常数量；
 * - 下拉展开态（BigTextStyle）列出具体设备清单，异常设备置顶，最多显示 5 台并折叠余量。
 */
object CastNotificationFormatter {
    const val MAX_EXPANDED_DEVICES = 5

    enum class ReceiverStatus(val sortPriority: Int, val labelZh: String) {
        ERROR(0, "已断开"),
        RECONNECTING(1, "重连中"),
        CONNECTING(2, "连接中"),
        PAUSED(3, "已暂停"),
        PLAYING(4, "播放中"),
    }

    data class Strings(
        val silentPaused: String,
        val silentConnecting: String,
        val silentPlaying: String,
        val globalMedia: String,
        val fallbackAudio: String,
        val titlePaused: (String) -> String,
        val titleConnecting: (String) -> String,
        val titleCasting: (String) -> String,
        val preparing: String,
        val singleError: (String) -> String,
        val singleReconnecting: (String) -> String,
        val singleConnecting: (String) -> String,
        val multiConnecting: (Int) -> String,
        val multiPaused: (Int) -> String,
        val multiSynced: (Int) -> String,
        val multiAbnormal: (Int, String) -> String,
        val partReconnecting: (Int) -> String,
        val partError: (Int) -> String,
        val partConnecting: (Int) -> String,
        val statusLabel: (ReceiverStatus) -> String,
        val moreDevices: (Int) -> String,
        val collapsedWithTapHint: (String) -> String = { "$it · 点击打开控制卡" },
    ) {
        companion object {
            val DEFAULT_ZH = Strings(
                silentPaused = "已暂停 · 静音测试",
                silentConnecting = "正在连接 · 静音测试",
                silentPlaying = "静音测试中",
                globalMedia = "全局媒体",
                fallbackAudio = "音频",
                titlePaused = { "已暂停投送 · $it" },
                titleConnecting = { "正在连接 · $it" },
                titleCasting = { "正在投送 · $it" },
                preparing = "准备中…",
                singleError = { "$it · 已断开" },
                singleReconnecting = { "$it · 重连中" },
                singleConnecting = { "$it · 连接中" },
                multiConnecting = { "正在连接 $it 台设备" },
                multiPaused = { "$it 台设备" },
                multiSynced = { "$it 台设备同步播放" },
                multiAbnormal = { total, parts -> "$total 台设备 · $parts" },
                partReconnecting = { "${it} 台重连中" },
                partError = { "${it} 台已断开" },
                partConnecting = { "${it} 台连接中" },
                statusLabel = { it.labelZh },
                moreDevices = { "…等共 $it 台设备" },
                collapsedWithTapHint = { "$it · 点击打开控制卡" },
            )

            fun fromContext(context: Context): Strings = Strings(
                silentPaused = context.getString(R.string.cast_notif_silent_paused),
                silentConnecting = context.getString(R.string.cast_notif_silent_connecting),
                silentPlaying = context.getString(R.string.cast_notif_silent_playing),
                globalMedia = context.getString(R.string.cast_notif_global_media),
                fallbackAudio = context.getString(R.string.cast_notif_fallback_audio),
                titlePaused = { context.getString(R.string.cast_notif_title_paused, it) },
                titleConnecting = { context.getString(R.string.cast_notif_title_connecting, it) },
                titleCasting = { context.getString(R.string.cast_notif_title_casting, it) },
                preparing = context.getString(R.string.cast_notif_preparing),
                singleError = { context.getString(R.string.cast_notif_single_error, it) },
                singleReconnecting = { context.getString(R.string.cast_notif_single_reconnecting, it) },
                singleConnecting = { context.getString(R.string.cast_notif_single_connecting, it) },
                multiConnecting = { context.getString(R.string.cast_notif_multi_connecting, it) },
                multiPaused = { context.getString(R.string.cast_notif_multi_paused, it) },
                multiSynced = { context.getString(R.string.cast_notif_multi_synced, it) },
                multiAbnormal = { total, parts -> context.getString(R.string.cast_notif_multi_abnormal, total, parts) },
                partReconnecting = { context.getString(R.string.cast_notif_part_reconnecting, it) },
                partError = { context.getString(R.string.cast_notif_part_error, it) },
                partConnecting = { context.getString(R.string.cast_notif_part_connecting, it) },
                statusLabel = { st ->
                    when (st) {
                        ReceiverStatus.ERROR -> context.getString(R.string.cast_notif_status_error)
                        ReceiverStatus.RECONNECTING -> context.getString(R.string.cast_notif_status_reconnecting)
                        ReceiverStatus.CONNECTING -> context.getString(R.string.cast_notif_status_connecting)
                        ReceiverStatus.PAUSED -> context.getString(R.string.cast_notif_status_paused)
                        ReceiverStatus.PLAYING -> context.getString(R.string.cast_notif_status_playing)
                    }
                },
                moreDevices = { context.getString(R.string.cast_notif_more_devices, it) },
                collapsedWithTapHint = { context.getString(R.string.cast_notif_tap_to_control, it) },
            )
        }
    }

    data class ReceiverSnapshot(
        val ip: String,
        val displayName: String,
        val status: ReceiverStatus,
    )

    data class NotificationCopy(
        val title: String,
        val collapsedText: String,
        val expandedText: String?,
    )

    data class DisconnectAlertStrings(
        val title: String,
        val singlePaused: (String) -> String,
        val multiPaused: (Int) -> String,
        val genericPaused: String,
        val singleLocal: (String) -> String,
        val multiLocal: (Int) -> String,
        val genericLocal: String,
    ) {
        companion object {
            val DEFAULT_ZH = DisconnectAlertStrings(
                title = "音箱连接异常，已停止投送",
                singlePaused = { "$it 已断开，已释放手机静音并暂停播放 · 点击快速重连" },
                multiPaused = { "$it 台音箱已断开，已释放手机静音并暂停播放 · 点击快速重连" },
                genericPaused = "音箱连接异常，已释放手机静音并暂停播放 · 点击快速重连",
                singleLocal = { "$it 已断开，已切回本机播放 · 点击快速重连" },
                multiLocal = { "$it 台音箱已断开，已切回本机播放 · 点击快速重连" },
                genericLocal = "音箱连接异常，已切回本机播放 · 点击快速重连",
            )

            fun fromContext(context: Context): DisconnectAlertStrings = DisconnectAlertStrings(
                title = context.getString(R.string.cast_alert_disconnect_title),
                singlePaused = { context.getString(R.string.cast_alert_disconnect_single_paused, it) },
                multiPaused = { context.getString(R.string.cast_alert_disconnect_multi_paused, it) },
                genericPaused = context.getString(R.string.cast_alert_disconnect_generic_paused),
                singleLocal = { context.getString(R.string.cast_alert_disconnect_single_local, it) },
                multiLocal = { context.getString(R.string.cast_alert_disconnect_multi_local, it) },
                genericLocal = context.getString(R.string.cast_alert_disconnect_generic_local),
            )
        }
    }

    data class DisconnectAlertCopy(
        val title: String,
        val body: String,
    )

    /**
     * 格式化「全员连接异常自动停投」一次性横幅提醒通知文案（仅在全员异常自动收口时调用，绝不用于手动停投）。
     */
    fun formatDisconnectAlert(
        statsJson: String,
        fallbackIps: List<String> = emptyList(),
        deviceNamesByIp: Map<String, String> = emptyMap(),
        playbackPaused: Boolean,
        strings: DisconnectAlertStrings = DisconnectAlertStrings.DEFAULT_ZH,
    ): DisconnectAlertCopy {
        val receivers = parseReceivers(statsJson, fallbackIps, deviceNamesByIp, paused = false)
        val body = when {
            receivers.size == 1 -> {
                val name = receivers.first().displayName
                if (playbackPaused) strings.singlePaused(name) else strings.singleLocal(name)
            }
            receivers.size >= 2 -> {
                if (playbackPaused) strings.multiPaused(receivers.size) else strings.multiLocal(receivers.size)
            }
            else -> {
                if (playbackPaused) strings.genericPaused else strings.genericLocal
            }
        }
        return DisconnectAlertCopy(title = strings.title, body = body)
    }

    data class CapsuleStrings(
        val paused: String,
        val connecting: String,
        val reconnecting: String,
        val mutedSingle: String,
        val mutedMulti: (Int) -> String,
        val multiVolume: (Int, Int) -> String,
    ) {
        companion object {
            val DEFAULT_ZH = CapsuleStrings(
                paused = "已暂停",
                connecting = "连接中",
                reconnecting = "重连中",
                mutedSingle = "静音",
                mutedMulti = { "${it}台·静音" },
                multiVolume = { count, vol -> "${count}台·${vol}%" },
            )

            fun fromContext(context: Context): CapsuleStrings = CapsuleStrings(
                paused = context.getString(R.string.cast_capsule_paused),
                connecting = context.getString(R.string.cast_capsule_connecting),
                reconnecting = context.getString(R.string.cast_capsule_reconnecting),
                mutedSingle = context.getString(R.string.cast_capsule_muted_single),
                mutedMulti = { count -> context.getString(R.string.cast_capsule_muted_multi, count) },
                multiVolume = { count, vol -> context.getString(R.string.cast_capsule_multi_volume, count, vol) },
            )
        }
    }

    /**
     * 格式化 Android 16 状态栏实时胶囊超简短文本（如 `35%` / `2台·35%` / `静音` / `已暂停`），
     * 严控字数以适配顶部胶囊空间，不暴露工程术语。
     */
    fun formatCapsuleText(
        paused: Boolean,
        statsJson: String,
        fallbackIps: List<String> = emptyList(),
        volumePercent: Int,
        isMuted: Boolean = false,
        strings: CapsuleStrings = CapsuleStrings.DEFAULT_ZH,
    ): String {
        val receivers = parseReceivers(statsJson, fallbackIps, emptyMap(), paused)
        val count = receivers.size.coerceAtLeast(1)
        val allConnecting = receivers.isNotEmpty() && receivers.all { it.status == ReceiverStatus.CONNECTING }
        val anyReconnecting = receivers.any { it.status == ReceiverStatus.RECONNECTING }
        val clampedVol = volumePercent.coerceIn(0, 100)
        val effectiveMuted = isMuted || clampedVol == 0
        return when {
            paused -> strings.paused
            allConnecting -> strings.connecting
            anyReconnecting -> strings.reconnecting
            effectiveMuted && count >= 2 -> strings.mutedMulti(count)
            effectiveMuted -> strings.mutedSingle
            count >= 2 -> strings.multiVolume(count, clampedVol)
            else -> "${clampedVol}%"
        }
    }

    fun format(
        source: String,
        scopeMode: CaptureScopeMode,
        targetLabel: String,
        targetPackage: String,
        paused: Boolean,
        statsJson: String,
        fallbackIps: List<String> = emptyList(),
        deviceNamesByIp: Map<String, String> = emptyMap(),
        strings: Strings = Strings.DEFAULT_ZH,
        trackTitle: String? = null,
        trackArtist: String? = null,
    ): NotificationCopy {
        val receivers = parseReceivers(statsJson, fallbackIps, deviceNamesByIp, paused)
        val allConnecting = receivers.isNotEmpty() && receivers.all { it.status == ReceiverStatus.CONNECTING }

        val title = formatTitle(
            source = source,
            scopeMode = scopeMode,
            targetLabel = targetLabel,
            targetPackage = targetPackage,
            paused = paused,
            allConnecting = allConnecting,
            strings = strings,
            trackTitle = trackTitle,
            trackArtist = trackArtist,
        )
        val collapsed = formatCollapsed(receivers, paused, allConnecting, strings)
        val expanded = formatExpanded(receivers, strings)
        return NotificationCopy(
            title = title,
            collapsedText = collapsed,
            expandedText = expanded,
        )
    }

    private fun formatTitle(
        source: String,
        scopeMode: CaptureScopeMode,
        targetLabel: String,
        targetPackage: String,
        paused: Boolean,
        allConnecting: Boolean,
        strings: Strings,
        trackTitle: String? = null,
        trackArtist: String? = null,
    ): String {
        if (source != "app") {
            return when {
                paused -> strings.silentPaused
                allConnecting -> strings.silentConnecting
                else -> strings.silentPlaying
            }
        }
        val cleanTrack = trackTitle?.trim().orEmpty()
        if (!paused && !allConnecting && cleanTrack.isNotEmpty()) {
            val cleanArtist = trackArtist?.trim().orEmpty()
            return if (cleanArtist.isNotEmpty()) "$cleanTrack · $cleanArtist" else cleanTrack
        }
        val sourceName = when {
            scopeMode == CaptureScopeMode.GLOBAL_MEDIA -> strings.globalMedia
            targetLabel.isNotBlank() -> targetLabel.trim()
            targetPackage.isNotBlank() -> targetPackage.substringAfterLast('.').ifBlank { targetPackage }
            else -> strings.fallbackAudio
        }
        return when {
            paused -> strings.titlePaused(sourceName)
            allConnecting -> strings.titleConnecting(sourceName)
            else -> strings.titleCasting(sourceName)
        }
    }

    private fun formatCollapsed(
        receivers: List<ReceiverSnapshot>,
        paused: Boolean,
        allConnecting: Boolean,
        strings: Strings,
    ): String {
        if (receivers.isEmpty()) return strings.preparing
        if (receivers.size == 1) {
            val only = receivers.first()
            val base = when (only.status) {
                ReceiverStatus.ERROR -> strings.singleError(only.displayName)
                ReceiverStatus.RECONNECTING -> strings.singleReconnecting(only.displayName)
                ReceiverStatus.CONNECTING -> strings.singleConnecting(only.displayName)
                ReceiverStatus.PAUSED, ReceiverStatus.PLAYING -> only.displayName
            }
            return strings.collapsedWithTapHint(base)
        }
        val total = receivers.size
        val errorCount = receivers.count { it.status == ReceiverStatus.ERROR }
        val reconnectingCount = receivers.count { it.status == ReceiverStatus.RECONNECTING }
        val connectingCount = receivers.count { it.status == ReceiverStatus.CONNECTING }

        val abnormalParts = buildList {
            if (reconnectingCount > 0) add(strings.partReconnecting(reconnectingCount))
            if (errorCount > 0) add(strings.partError(errorCount))
        }
        if (abnormalParts.size > 1) {
            return strings.multiAbnormal(total, abnormalParts.joinToString(" · "))
        }
        val base = when {
            allConnecting -> strings.multiConnecting(total)
            abnormalParts.isNotEmpty() -> strings.multiAbnormal(total, abnormalParts.joinToString(" · "))
            paused -> strings.multiPaused(total)
            connectingCount > 0 -> strings.multiAbnormal(total, strings.partConnecting(connectingCount))
            else -> strings.multiSynced(total)
        }
        return strings.collapsedWithTapHint(base)
    }

    private fun formatExpanded(receivers: List<ReceiverSnapshot>, strings: Strings): String? {
        if (receivers.size < 2) return null
        val ordered = receivers.sortedBy { it.status.sortPriority }
        val lines = ordered.take(MAX_EXPANDED_DEVICES).map { item ->
            "• ${item.displayName} · ${strings.statusLabel(item.status)}"
        }
        return if (ordered.size > MAX_EXPANDED_DEVICES) {
            (lines + strings.moreDevices(ordered.size)).joinToString("\n")
        } else {
            lines.joinToString("\n")
        }
    }

    private fun parseReceivers(
        statsJson: String,
        fallbackIps: List<String>,
        deviceNamesByIp: Map<String, String>,
        paused: Boolean,
    ): List<ReceiverSnapshot> {
        val parsed = runCatching {
            if (statsJson.isBlank()) return@runCatching emptyList<ReceiverSnapshot>()
            val root = JSONObject(statsJson)
            val arr = root.optJSONArray("receivers") ?: return@runCatching emptyList<ReceiverSnapshot>()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val ip = obj.optString("ip").trim()
                    if (ip.isEmpty()) continue
                    val status = resolveStatus(obj, paused)
                    val displayName = resolveDisplayName(ip, deviceNamesByIp)
                    add(ReceiverSnapshot(ip = ip, displayName = displayName, status = status))
                }
            }
        }.getOrDefault(emptyList())

        if (parsed.isNotEmpty()) return parsed

        return fallbackIps
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { ip ->
                ReceiverSnapshot(
                    ip = ip,
                    displayName = resolveDisplayName(ip, deviceNamesByIp),
                    status = if (paused) ReceiverStatus.PAUSED else ReceiverStatus.CONNECTING,
                )
            }
    }

    private fun resolveDisplayName(ip: String, deviceNamesByIp: Map<String, String>): String {
        val cached = deviceNamesByIp[ip]?.trim().orEmpty()
        return if (cached.isNotEmpty()) cached else ip
    }

    private fun resolveStatus(receiver: JSONObject, paused: Boolean): ReceiverStatus {
        val phase = receiver.optString("phase", "").trim().lowercase()
        val externalTakeover = receiver.optBoolean("external_takeover", false) || phase == "taken_over"
        if (externalTakeover) {
            return if (paused) ReceiverStatus.PAUSED else ReceiverStatus.ERROR
        }
        val uiState = receiver.optString("ui_state", "").trim().lowercase()
        if (uiState.isNotEmpty()) {
            return when (uiState) {
                "error" -> ReceiverStatus.ERROR
                "reconnecting" -> ReceiverStatus.RECONNECTING
                "connecting" -> ReceiverStatus.CONNECTING
                "streaming" -> if (paused || receiver.optInt("state", -1) == 3) {
                    ReceiverStatus.PAUSED
                } else {
                    ReceiverStatus.PLAYING
                }
                else -> if (paused) ReceiverStatus.PAUSED else ReceiverStatus.CONNECTING
            }
        }

        val hasError = !receiver.isNull("error") && receiver.optString("error").isNotBlank()
        val state = receiver.optInt("state", -1)
        return when {
            phase == "reconnecting" -> ReceiverStatus.RECONNECTING
            hasError || phase == "failed" || phase == "error" -> ReceiverStatus.ERROR
            phase == "connecting" || phase == "starting" -> ReceiverStatus.CONNECTING
            paused || state == 3 -> ReceiverStatus.PAUSED
            state == 2 || phase == "streaming" || phase == "playing" -> ReceiverStatus.PLAYING
            else -> ReceiverStatus.CONNECTING
        }
    }
}
