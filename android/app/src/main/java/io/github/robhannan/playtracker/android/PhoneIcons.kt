package io.github.robhannan.playtracker.android

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.robhannan.playtracker.core.report.KeyRef
import java.io.ByteArrayOutputStream

/** Local artwork only. Never exported, and the overview reads package names without loading any image bytes. */
object PhoneIcons {
    fun store(db: SQLiteDatabase, pkg: String, bytes: ByteArray): Boolean {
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
        db.execSQL("INSERT OR REPLACE INTO android_icons(package, png) VALUES(?, ?)", arrayOf(pkg, png.toByteArray()))
        return true
    }

    fun read(db: SQLiteDatabase, pkg: String): ByteArray? =
        db.rawQuery("SELECT png FROM android_icons WHERE package = ?", arrayOf(pkg)).use { if (it.moveToFirst()) it.getBlob(0) else null }

    fun packages(db: SQLiteDatabase, gameId: Int?): Map<Int, String> {
        val where = if (gameId == null) "" else " AND a.game_id = $gameId"
        return buildMap {
            db.rawQuery(
                "SELECT a.game_id, MIN(i.package) FROM android_icons i JOIN game_aliases a ON a.source_game_id = i.package " +
                    "WHERE a.source = 'android'$where GROUP BY a.game_id", null,
            ).use { c -> while (c.moveToNext()) put(c.getInt(0), c.getString(1)) }
        }
    }
}
