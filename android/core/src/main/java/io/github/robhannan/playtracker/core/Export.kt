// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core

import org.json.JSONException
import org.json.JSONObject
import java.io.OutputStream
import java.security.MessageDigest

/** One stored observation exactly as the table holds it (kind as text, payload as text), for backup (WP10). */
class StoredRow(
    val id: Long, val source: String, val kind: String, val observedAt: String,
    val sourceGameId: String?, val title: String?, val platform: String?, val payload: String, val dedupeKey: String?,
)

/** The ids and estimated line sizes (bytes) of the rows after an id, in id order: all [Export.page] needs to cut a page before streaming it. */
class RowSizes(val ids: LongArray, val bytes: IntArray)

/** What the backup route reads: core/db/Db.kt implements it over SQLite, tests over a list. */
interface ExportSource {
    /** Up to [n] rows with id > [since], in id order: id and the size of the row's text columns in bytes. */
    fun sizes(since: Long, n: Int): RowSizes

    /** Rows with [since] < id <= [upTo], in id order, one at a time from a cursor (nothing is collected). */
    fun forEachRow(since: Long, upTo: Long, each: (StoredRow) -> Unit)
}

/** A page of the export: [count] rows up to and including [lastId]; [write] streams them as JSON Lines. */
class ExportPage(val count: Int, val lastId: Long, val more: Boolean, val write: (OutputStream) -> Unit)

/**
 * `GET /v1/export?since=<id>&limit=<n>` (WP10 backup): every observation with id > since, in id order, one JSON object per line holding all
 * of the row: id, source, kind, observed_at, source_game_id, title, platform, payload (as an object) and dedupe_key (null as null).
 * A page is cut by row count and by an estimated byte size (text columns plus [ROW_OVERHEAD] a row; JSON escaping can add a little, so the cap is
 * approximate), always with at least one row. The cut is decided from ids and sizes first, so the rows can then be streamed one at a time.
 */
object Export {
    const val MAX_ROWS = 5000
    const val MAX_BYTES = 2L * 1024 * 1024
    const val ROW_OVERHEAD = 160

    fun line(r: StoredRow): String {
        val o = JSONObject()
        o.put("id", r.id)
        o.put("source", r.source)
        o.put("kind", r.kind)
        o.put("observed_at", r.observedAt)
        o.put("source_game_id", r.sourceGameId ?: JSONObject.NULL)
        o.put("title", r.title ?: JSONObject.NULL)
        o.put("platform", r.platform ?: JSONObject.NULL)
        o.put("payload", try { JSONObject(r.payload) } catch (e: JSONException) { r.payload })
        o.put("dedupe_key", r.dedupeKey ?: JSONObject.NULL)
        return o.toString()
    }

    fun page(src: ExportSource, since: Long, limit: Int, maxBytes: Long = MAX_BYTES): ExportPage {
        val lim = limit.coerceIn(1, MAX_ROWS)
        val s = src.sizes(since, lim + 1)
        var count = 0
        var bytes = 0L
        while (count < s.ids.size && count < lim) {
            val b = s.bytes[count] + ROW_OVERHEAD
            if (count > 0 && bytes + b > maxBytes) break
            bytes += b
            count++
        }
        val last = if (count == 0) since else s.ids[count - 1]
        return ExportPage(count, last, s.ids.size > count) { out ->
            if (count > 0) src.forEachRow(since, last) { out.write((line(it) + "\n").toByteArray(Charsets.UTF_8)) }
        }
    }

    /** A stable key for a restored row that was stored without one, so running a restore twice stores it once. */
    fun restoreKey(o: Observation): String {
        val text = listOf(o.source, o.kind.wire, o.observedAt, o.sourceGameId ?: "", o.title ?: "", o.platform ?: "", o.payload.toString()).joinToString("\u001F")
        return "restore:" + MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
