package io.github.robhannan.playtracker.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import io.github.robhannan.playtracker.core.art.ArtMath
import io.github.robhannan.playtracker.core.art.ArtRole
import java.io.ByteArrayOutputStream

/**
 * Decodes a downloaded image (sampled, so a large one never costs full size), shrinks it to the role's width and encodes it again: JPEG for
 * posters and backdrops, PNG for logos so the transparency stays. Doubles as the check that the bytes are an image at all. Bitmaps are recycled.
 */
object ArtImage {
    class Out(val bytes: ByteArray, val width: Int, val height: Int)

    private const val MAX_PIXELS = 40_000_000L

    fun process(src: ByteArray, role: ArtRole): Out? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(src, 0, src.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w < 16 || h < 16 || w.toLong() * h > MAX_PIXELS) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = ArtMath.sampleSize(w, role.maxWidth)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var decoded: Bitmap? = BitmapFactory.decodeByteArray(src, 0, src.size, opts) ?: return null
        var scaled: Bitmap? = null
        var flat: Bitmap? = null
        try {
            val (tw, th) = ArtMath.target(decoded!!.width, decoded.height, role.maxWidth)
            scaled = if (tw == decoded.width) decoded else Bitmap.createScaledBitmap(decoded, tw, th, true)
            var out = scaled!!
            if (role != ArtRole.LOGO && out.hasAlpha()) {
                flat = Bitmap.createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888)
                Canvas(flat).apply { drawColor(Color.BLACK); drawBitmap(out, 0f, 0f, null) }
                out = flat
            }
            val buf = ByteArrayOutputStream(32 * 1024)
            val fmt = if (role == ArtRole.LOGO) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            if (!out.compress(fmt, role.quality, buf)) return null
            return Out(buf.toByteArray(), out.width, out.height)
        } finally {
            flat?.recycle()
            if (scaled != null && scaled !== decoded) scaled.recycle()
            decoded?.recycle()
            decoded = null
        }
    }
}
