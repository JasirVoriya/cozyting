package com.cozyting.app.cast

import org.json.JSONObject

/**
 * 投送会话接收端聚合状态裁决器（纯逻辑，零 Android Framework 依赖）。
 *
 * 作为 `CastService`（全员异常自动停投 + 控制中心磁贴过渡刷新）与 `CastTileService`（磁贴状态与副标题渲染）
 * 的单一事实来源，确保以下边界严格一致：
 * - 排除 `#168` 已处理的外部接管（`external_takeover` / `phase="taken_over"` / `external_takeover_paused`）；
 * - 排除部分异常（只要仍有至少 1 台接收端处于 streaming / connecting / reconnecting / paused 正常态，不触发全员停投）；
 * - 全员进入重连熔断 `error` 时精确识别 `ALL_ERROR` 并驱动自动停投收口与磁贴降为 `STATE_INACTIVE`。
 */
object CastReceiverAggregate {

    enum class Status {
        IDLE,
        CASTING,
        PAUSED,
        RECONNECTING,
        PARTIAL_ERROR,
        ALL_ERROR,
    }

    data class Snapshot(
        val status: Status,
        val totalCount: Int = 0,
        val streamingCount: Int = 0,
        val connectingCount: Int = 0,
        val reconnectingCount: Int = 0,
        val pausedReceiverCount: Int = 0,
        val errorCount: Int = 0,
        val externalTakeoverCount: Int = 0,
        val externalTakeoverPaused: Boolean = false,
    ) {
        /** 仍在工作或尝试恢复的接收端数（非熔断错误、非外部接管）。 */
        val healthyOrRecoveringCount: Int
            get() = streamingCount + connectingCount + reconnectingCount + pausedReceiverCount

        /**
         * 是否满足「全员连接异常自动停投」触发条件：
         * - 不属于外部接管全员暂停（由 #168 处理）；
         * - 至少存在 1 台非外部接管的熔断异常接收端；
         * - 没有任何处于正常播放/暂停/连接中/重连中的活跃接收端。
         */
        val shouldAutoStopOnAllError: Boolean
            get() = !externalTakeoverPaused &&
                totalCount > 0 &&
                errorCount > 0 &&
                healthyOrRecoveringCount == 0

        /** 用于防抖判断聚合状态是否发生需要刷新磁贴的跃迁。 */
        fun transitionKey(paused: Boolean): String =
            "${status.name}|$totalCount|$errorCount|$reconnectingCount|$paused"
    }

    fun evaluate(
        running: Boolean,
        paused: Boolean,
        statsJson: String,
    ): Snapshot {
        if (!running) {
            return Snapshot(status = Status.IDLE)
        }
        if (statsJson.isBlank()) {
            return Snapshot(status = if (paused) Status.PAUSED else Status.CASTING)
        }

        val parsed = runCatching {
            val root = JSONObject(statsJson)
            val corePaused = root.optBoolean("paused", false)
            val pauseReason = root.optString("pause_reason", "").trim()
            val externalTakeoverPaused = (corePaused || paused) && (
                root.optBoolean("external_takeover_paused", false) ||
                    pauseReason.equals("external_takeover", ignoreCase = true)
                )
            val arr = root.optJSONArray("receivers")
            if (arr == null || arr.length() == 0) {
                return@runCatching Snapshot(
                    status = if (paused || externalTakeoverPaused) Status.PAUSED else Status.CASTING,
                    externalTakeoverPaused = externalTakeoverPaused,
                )
            }

            var total = 0
            var streaming = 0
            var connecting = 0
            var reconnecting = 0
            var pausedCount = 0
            var errors = 0
            var externalTakeovers = 0

            for (i in 0 until arr.length()) {
                val rec = arr.optJSONObject(i) ?: continue
                val ip = rec.optString("ip").trim()
                if (ip.isEmpty()) continue
                total++

                val phase = rec.optString("phase", "").trim().lowercase()
                val isTakeover = rec.optBoolean("external_takeover", false) || phase == "taken_over"
                if (isTakeover) {
                    externalTakeovers++
                    continue
                }

                val uiState = rec.optString("ui_state", "").trim().lowercase()
                val state = rec.optInt("state", -1)
                val hasErrorText = !rec.isNull("error") && rec.optString("error").isNotBlank()

                when {
                    uiState == "error" -> errors++
                    uiState == "reconnecting" -> reconnecting++
                    uiState == "connecting" -> connecting++
                    uiState == "streaming" -> {
                        if (paused || state == 3) pausedCount++ else streaming++
                    }
                    uiState.isNotEmpty() -> {
                        if (paused) pausedCount++ else connecting++
                    }
                    phase == "reconnecting" -> reconnecting++
                    phase == "failed" || phase == "error" || hasErrorText -> errors++
                    phase == "connecting" || phase == "starting" -> connecting++
                    paused || state == 3 -> pausedCount++
                    state == 2 || phase == "streaming" || phase == "playing" -> streaming++
                    else -> connecting++
                }
            }

            val healthyOrRecovering = streaming + connecting + reconnecting + pausedCount
            val effectiveAllError = !externalTakeoverPaused &&
                total > 0 &&
                errors > 0 &&
                healthyOrRecovering == 0

            val status = when {
                externalTakeoverPaused -> Status.PAUSED
                effectiveAllError -> Status.ALL_ERROR
                paused -> Status.PAUSED
                errors > 0 -> Status.PARTIAL_ERROR
                reconnecting > 0 -> Status.RECONNECTING
                else -> Status.CASTING
            }

            Snapshot(
                status = status,
                totalCount = total,
                streamingCount = streaming,
                connectingCount = connecting,
                reconnectingCount = reconnecting,
                pausedReceiverCount = pausedCount,
                errorCount = errors,
                externalTakeoverCount = externalTakeovers,
                externalTakeoverPaused = externalTakeoverPaused,
            )
        }.getOrNull()

        return parsed ?: Snapshot(status = if (paused) Status.PAUSED else Status.CASTING)
    }
}
