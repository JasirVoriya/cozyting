package com.cozyting.app

import android.content.Context
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.cozyting.app.cast.CastReceiverAggregate
import com.cozyting.app.compat.AcceptanceAudioDefaults
import com.cozyting.app.compat.QuickSettingsTileCompat
import com.cozyting.app.ui.AppLocaleManager
import com.cozyting.app.ui.PrefsCastSettingsStore

/**
 * 系统控制中心快捷设置磁贴（Quick Settings Tile）：
 * - 空闲或全员连接异常自动收口后为 `STATE_INACTIVE`（暗显）；
 * - 正常投送为 `STATE_ACTIVE`（`%d 台 · %d%%` / `%d 台 · 已暂停` / 重连中 / 部分异常）；
 * - 若服务尚未停投收口而全部接收端已处于 `error`，强制切为 `STATE_INACTIVE` 并显示异常副标题，
 *   绝不与正常投送混淆；
 * - 点击后收起系统栏并在当前应用上方弹出轻量悬浮控制卡 [QuickCastPanelActivity]。
 */
class CastTileService : TileService() {

    internal data class TileStrings(
        val label: String,
        val idle: String,
        val castingFmt: (Int, Int) -> String,
        val pausedFmt: (Int) -> String,
        val reconnectingFmt: (Int) -> String,
        val partialErrorFmt: (Int, Int) -> String,
        val allError: String,
    ) {
        companion object {
            fun fromContext(context: Context): TileStrings = TileStrings(
                label = context.getString(R.string.qs_tile_label),
                idle = context.getString(R.string.qs_tile_sub_idle),
                castingFmt = { count, vol -> context.getString(R.string.qs_tile_sub_casting_fmt, count, vol) },
                pausedFmt = { count -> context.getString(R.string.qs_tile_sub_paused_fmt, count) },
                reconnectingFmt = { count -> context.getString(R.string.qs_tile_sub_reconnecting_fmt, count) },
                partialErrorFmt = { count, errCount ->
                    context.getString(R.string.qs_tile_sub_partial_error_fmt, count, errCount)
                },
                allError = context.getString(R.string.qs_tile_sub_all_error),
            )
        }
    }

    internal data class TilePresentation(
        val state: Int,
        val label: String,
        val subtitle: String,
        val aggregateStatus: CastReceiverAggregate.Status,
    )

    companion object {
        internal fun resolveTilePresentation(
            running: Boolean,
            paused: Boolean,
            statsJson: String,
            activeReceiverCount: Int,
            masterVolume: Int,
            strings: TileStrings,
        ): TilePresentation {
            val aggregate = CastReceiverAggregate.evaluate(
                running = running,
                paused = paused,
                statsJson = statsJson,
            )
            if (!running) {
                return TilePresentation(
                    state = Tile.STATE_INACTIVE,
                    label = strings.label,
                    subtitle = strings.idle,
                    aggregateStatus = CastReceiverAggregate.Status.IDLE,
                )
            }
            val count = maxOf(aggregate.totalCount, activeReceiverCount).coerceAtLeast(1)
            return when (aggregate.status) {
                CastReceiverAggregate.Status.IDLE -> TilePresentation(
                    state = Tile.STATE_INACTIVE,
                    label = strings.label,
                    subtitle = strings.idle,
                    aggregateStatus = CastReceiverAggregate.Status.IDLE,
                )
                CastReceiverAggregate.Status.ALL_ERROR -> TilePresentation(
                    state = Tile.STATE_INACTIVE,
                    label = strings.label,
                    subtitle = strings.allError,
                    aggregateStatus = CastReceiverAggregate.Status.ALL_ERROR,
                )
                CastReceiverAggregate.Status.PAUSED -> TilePresentation(
                    state = Tile.STATE_ACTIVE,
                    label = strings.label,
                    subtitle = strings.pausedFmt(count),
                    aggregateStatus = CastReceiverAggregate.Status.PAUSED,
                )
                CastReceiverAggregate.Status.PARTIAL_ERROR -> TilePresentation(
                    state = Tile.STATE_ACTIVE,
                    label = strings.label,
                    subtitle = strings.partialErrorFmt(count, aggregate.errorCount),
                    aggregateStatus = CastReceiverAggregate.Status.PARTIAL_ERROR,
                )
                CastReceiverAggregate.Status.RECONNECTING -> TilePresentation(
                    state = Tile.STATE_ACTIVE,
                    label = strings.label,
                    subtitle = strings.reconnectingFmt(count),
                    aggregateStatus = CastReceiverAggregate.Status.RECONNECTING,
                )
                CastReceiverAggregate.Status.CASTING -> TilePresentation(
                    state = Tile.STATE_ACTIVE,
                    label = strings.label,
                    subtitle = strings.castingFmt(count, masterVolume),
                    aggregateStatus = CastReceiverAggregate.Status.CASTING,
                )
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        PrefsCastSettingsStore(this).qsTileAdded = true
        refreshTile()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        PrefsCastSettingsStore(this).qsTileAdded = true
        refreshTile()
    }

    override fun onTileRemoved() {
        super.onTileRemoved()
        PrefsCastSettingsStore(this).qsTileAdded = false
    }

    override fun onClick() {
        super.onClick()
        val panelIntent = QuickCastPanelActivity.createLaunchIntent(this)
        val launch = {
            QuickSettingsTileCompat.startActivityAndCollapse(this, panelIntent)
        }
        if (isLocked) {
            unlockAndRun(launch)
        } else {
            launch()
        }
    }

    internal fun refreshTile() {
        val tile = qsTile ?: return
        val locCtx = AppLocaleManager.localizedContext(this)
        val defaultVol = AcceptanceAudioDefaults.speakerPremutePercent(BuildConfig.IS_ACCEPTANCE)
        val masterVol = PrefsCastSettingsStore(this).loadMasterVolume(defaultVol)
        val presentation = resolveTilePresentation(
            running = CastService.running.get(),
            paused = CastService.paused,
            statsJson = CastService.lastStats,
            activeReceiverCount = CastService.activeReceiverIps().size,
            masterVolume = masterVol,
            strings = TileStrings.fromContext(locCtx),
        )

        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_miplay)
        tile.label = presentation.label
        tile.state = presentation.state
        tile.subtitle = presentation.subtitle
        tile.updateTile()
    }
}
