// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.db

/** Local artwork only (`android_icons`, schema v18). Never exported, and the overview reads package names without loading any image bytes. */
object PhoneIconRows {
    /** Stores a checked, re-encoded PNG (android/PhoneIcons.kt does the checking). */
    fun save(db: SqlDb, pkg: String, png: ByteArray) {
        db.execSQL("INSERT OR REPLACE INTO android_icons(package, png) VALUES(?, ?)", arrayOf<Any?>(pkg, png))
    }

    fun read(db: SqlDb, pkg: String): ByteArray? =
        db.rawQuery("SELECT png FROM android_icons WHERE package = ?", arrayOf(pkg)).use { if (it.moveToFirst()) it.getBlob(0) else null }

    fun packages(db: SqlDb, gameId: Int?): Map<Int, String> {
        val where = if (gameId == null) "" else " AND a.game_id = $gameId"
        return buildMap {
            db.rawQuery(
                "SELECT a.game_id, MIN(i.package) FROM android_icons i JOIN game_aliases a ON a.source_game_id = i.package " +
                    "WHERE a.source = 'android'$where GROUP BY a.game_id", null,
            ).use { c -> while (c.moveToNext()) put(c.getInt(0), c.getString(1)) }
        }
    }
}
