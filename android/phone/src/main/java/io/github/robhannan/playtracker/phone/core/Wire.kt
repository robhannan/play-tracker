package io.github.robhannan.playtracker.phone.core

import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The body of `POST /v1/observations` (4.4) for closed sessions, written by hand in a fixed key order so the exact text is tested on both sides
 * (`PhoneAppTest.PHONE_BATCH` in the SHIELD app). Each session is one observation: source `android`, kind `session`, `observed_at` = end,
 * `source_game_id` the package name, `title` the app label, platform `android`, payload `{start, end}`, `dedupe_key` `android:<id>`. Times are
 * whole-second UTC (`…Z`); strings are clipped to the receiver's 512 characters.
 */
object Wire {
    const val SOURCE = "android"
    const val PLATFORM = "android"
    const val MAX_FIELD = 512
    /** Sessions per request (the receiver takes up to 5000 and 1 MB; one session is about 330 bytes). */
    const val CHUNK = 1000

    fun iso(ms: Long): String = Instant.ofEpochMilli(ms).truncatedTo(ChronoUnit.SECONDS).toString()

    fun observation(s: ClosedSession): String {
        val sb = StringBuilder()
        sb.append("{\"source\":").append(str(SOURCE))
            .append(",\"kind\":\"session\"")
            .append(",\"observed_at\":").append(str(iso(s.endMs)))
            .append(",\"source_game_id\":").append(str(clip(s.game.id)))
            .append(",\"title\":").append(str(clip(s.game.title)))
            .append(",\"platform\":").append(str(PLATFORM))
            .append(",\"payload\":{\"start\":").append(str(iso(s.startMs))).append(",\"end\":").append(str(iso(s.endMs))).append('}')
            .append(",\"dedupe_key\":").append(str(clip("android:" + s.id)))
            .append('}')
        return sb.toString()
    }

    fun batch(sessions: List<ClosedSession>): String = sessions.joinToString(",", "[", "]") { observation(it) }

    /** `{"stored": n, "duplicates": m}` from a 200, or null when the body is not that (the spool is then kept). */
    fun parseResponse(body: String): Pair<Int, Int>? = try {
        val o = JSONObject(body)
        val s = o.opt("stored") as? Number
        val d = o.opt("duplicates") as? Number
        if (s == null || d == null) null else s.toInt() to d.toInt()
    } catch (e: JSONException) {
        null
    }

    /** At most [MAX_FIELD] UTF-16 units, never cutting a surrogate pair in half. */
    fun clip(s: String): String {
        if (s.length <= MAX_FIELD) return s
        val end = if (Character.isHighSurrogate(s[MAX_FIELD - 1])) MAX_FIELD - 1 else MAX_FIELD
        return s.substring(0, end)
    }

    /** A JSON string literal. */
    fun str(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' || c == ' ' || c == ' ' -> sb.append("\\u").append(String.format("%04x", c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }
}
