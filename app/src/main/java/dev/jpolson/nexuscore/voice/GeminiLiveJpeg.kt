package dev.jpolson.nexuscore.voice

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * Live vision JPEG scaling/compression, isolated from WebSocket session control.
 */
object GeminiLiveJpeg {
    fun compressUnderLimit(
        source: Bitmap,
        maxBytes: Int,
        maxLongEdgePx: Int
    ): ByteArray? {
        val scaled = scaleLongEdge(source, maxLongEdgePx)
        val out = ByteArrayOutputStream()
        try {
            val qualities = intArrayOf(78, 64, 50, 38, 28, 20)
            for (q in qualities) {
                out.reset()
                scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
                if (out.size() < maxBytes) {
                    return out.toByteArray()
                }
            }
            val smaller = scaleLongEdge(scaled, 480)
            out.reset()
            smaller.compress(Bitmap.CompressFormat.JPEG, 24, out)
            if (smaller !== scaled) smaller.recycle()
            return if (out.size() < maxBytes) out.toByteArray() else null
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }

    fun scaleLongEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = max(w, h)
        if (longest <= maxEdge || longest <= 0) return bitmap
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val newW = (w * ratio).toInt().coerceAtLeast(1)
        val newH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }
}
