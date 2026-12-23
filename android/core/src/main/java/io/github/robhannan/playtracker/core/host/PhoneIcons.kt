// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.db.PhoneIconRows
import io.github.robhannan.playtracker.core.db.ReportQueries
import io.github.robhannan.playtracker.core.db.SqlDb
import io.github.robhannan.playtracker.core.report.KeyRef

/** The phone's game icons (`POST /v1/android-icon/…`): checked and re-encoded by the platform's decoder ([Host.reencodeIcon]), then stored by [PhoneIconRows]. */
object PhoneIcons {
    fun store(c: Host, pkg: String, bytes: ByteArray): Boolean =
        store(c.db.writableDatabase, pkg, bytes, c::reencodeIcon)

    fun store(db: SqlDb, pkg: String, bytes: ByteArray, reencode: (ByteArray) -> ByteArray?): Boolean {
        // A hidden game has no derived alias. Accept its icon so the phone does not retry it every hour.
        val key = KeyRef("android", pkg)
        if (!ReportQueries.isKnownKey(db, key) && ReportQueries.hiddenGames(db).none { key in it.keys }) return false
        val png = reencode(bytes) ?: return false
        PhoneIconRows.save(db, pkg, png)
        return true
    }
}
