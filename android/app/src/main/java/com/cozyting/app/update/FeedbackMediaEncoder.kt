package com.cozyting.app.update

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 反馈截图压缩：缩边 + JPEG 质量回退，对齐边缘网关单张约 450KB 上限。
 */
object FeedbackMediaEncoder {
    private const val MAX_EDGE_PX = 1600
    private const val MAX_BYTES = 450 * 1024

    fun encode(context: Context, uri: Uri): FeedbackClient.MediaItem? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        var w = bounds.outWidth
        var h = bounds.outHeight
        while (max(w / sample, h / sample) > MAX_EDGE_PX * 2) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return null

        val scaled = scaleToMaxEdge(decoded, MAX_EDGE_PX)
        if (scaled !== decoded) {
            decoded.recycle()
        }

        return try {
            val jpeg = compressJpeg(scaled, MAX_BYTES) ?: return null
            FeedbackClient.MediaItem(
                contentType = "image/jpeg",
                dataBase64 = Base64.encodeToString(jpeg, Base64.NO_WRAP),
            )
        } finally {
            scaled.recycle()
        }
    }

    private fun scaleToMaxEdge(src: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxEdge) return src
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val tw = max(1, (src.width * ratio).roundToInt())
        val th = max(1, (src.height * ratio).roundToInt())
        return Bitmap.createScaledBitmap(src, tw, th, true)
    }

    private fun compressJpeg(bitmap: Bitmap, maxBytes: Int): ByteArray? {
        var quality = 88
        var best: ByteArray? = null
        while (quality >= 45) {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                return best
            }
            val bytes = out.toByteArray()
            best = bytes
            if (bytes.size <= maxBytes) return bytes
            quality -= 8
        }
        return best?.takeIf { it.size <= maxBytes }
    }
}
