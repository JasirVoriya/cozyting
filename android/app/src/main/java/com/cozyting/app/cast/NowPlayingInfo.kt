package com.cozyting.app.cast

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import com.cozyting.app.R

/**
 * 正在播放信息。字段为 null/空 = 未从 MediaSession 取得，UI 必须诚实占位，禁止伪造曲名封面。
 */
data class NowPlayingInfo(
    val title: String?,
    val artist: String?,
    val durationMs: Long?,
    val positionMs: Long?,
    val isPlaying: Boolean?,
    val artwork: Bitmap?,
    val sourcePackage: String?,
    val available: Boolean,
    val placeholderReasonZh: String,
) {
    companion object {
        fun unavailable(reason: String) = NowPlayingInfo(
            title = null,
            artist = null,
            durationMs = null,
            positionMs = null,
            isPlaying = null,
            artwork = null,
            sourcePackage = null,
            available = false,
            placeholderReasonZh = reason,
        )

        fun displayTitle(info: NowPlayingInfo): String =
            info.title?.takeIf { it.isNotBlank() } ?: "未知标题"

        fun displayTitle(context: Context, info: NowPlayingInfo): String =
            info.title?.takeIf { it.isNotBlank() } ?: context.getString(R.string.main_unknown_title)

        fun displayArtist(info: NowPlayingInfo): String =
            info.artist?.takeIf { it.isNotBlank() }
                ?: if (info.available) "未知艺人" else info.placeholderReasonZh

        fun displayArtist(context: Context, info: NowPlayingInfo): String =
            info.artist?.takeIf { it.isNotBlank() }
                ?: if (info.available) context.getString(R.string.main_unknown_artist) else info.placeholderReasonZh

        fun formatTime(ms: Long?): String {
            if (ms == null || ms < 0) return "—:—"
            val totalSec = (ms / 1000).toInt()
            val m = totalSec / 60
            val s = totalSec % 60
            return "%02d:%02d".format(m, s)
        }

        /**
         * 轻量确定性专辑封面内容指纹：仅基于尺寸、像素格式与均匀采样像素的 FNV-1a 哈希，
         * 绝不使用每次 Binder 反序列化都会递增的 `Bitmap.generationId`。
         */
        fun artworkSignature(bitmap: Bitmap?): String {
            if (bitmap == null || bitmap.isRecycled) return ""
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return ""
            val config = bitmap.config
            val configName = config?.name ?: "UNKNOWN"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && config == Bitmap.Config.HARDWARE) {
                return "${w}x${h}:$configName:hw"
            }
            val pixelHash = runCatching {
                val cols = minOf(w, ARTWORK_HASH_SAMPLE_GRID)
                val rows = minOf(h, ARTWORK_HASH_SAMPLE_GRID)
                var hash = FNV_OFFSET_BASIS_64
                for (r in 0 until rows) {
                    val y = if (rows == 1) 0 else (r * (h - 1)) / (rows - 1)
                    for (c in 0 until cols) {
                        val x = if (cols == 1) 0 else (c * (w - 1)) / (cols - 1)
                        val pixel = bitmap.getPixel(x, y)
                        hash = (hash xor (pixel.toLong() and 0xffffffffL)) * FNV_PRIME_64
                    }
                }
                java.lang.Long.toHexString(hash)
            }.getOrDefault("err")
            return "${w}x${h}:$configName:$pixelHash"
        }

        private const val ARTWORK_HASH_SAMPLE_GRID = 16
        private const val FNV_OFFSET_BASIS_64 = -3750763034362895579L
        private const val FNV_PRIME_64 = 1099511628211L
    }
}
