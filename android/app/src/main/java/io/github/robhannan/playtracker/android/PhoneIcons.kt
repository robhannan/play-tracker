package io.github.robhannan.playtracker.android

import io.github.robhannan.playtracker.core.db.SqlDb
import io.github.robhannan.playtracker.core.db.PhoneIconRows
import io.github.robhannan.playtracker.core.db.ReportQueries
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.robhannan.playtracker.core.report.KeyRef
import java.io.ByteArrayOutputStream

/** The phone's game icons (`POST /v1/android-icon/…`): checked and re-encoded with Android's decoder, then stored by [PhoneIconRows]. */
object PhoneIcons {
    fun store(db: SqlDb, pkg: String, bytes: ByteArray): Boolean {
        // A hidden game has no derived alias. Accept its icon so the phone does not retry it every hour.
        val key = KeyRef("android", pkg)
        if (!ReportQueries.isKnownKey(db, key) && ReportQueries.hiddenGames(db).none { key in it.keys }) return false
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outMimeType != "image/png" || opts.outWidth != 144 || opts.outHeight != 144) return false
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        val png = ByteArrayOutputStream()
        try {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)) return false
        } finally {
            bitmap.recycle()
        }
        PhoneIconRows.save(db, pkg, png.toByteArray())
        return true
    }
}
