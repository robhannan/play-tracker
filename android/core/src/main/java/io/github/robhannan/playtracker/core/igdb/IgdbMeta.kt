// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.igdb

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** An IGDB game another game points to (a similar game, a DLC or expansion). */
/**
 * [released]: its first release, epoch seconds (DLC and expansions only; null when IGDB has none or the details predate VERSION 2). [cover]: its box art's IGDB
 * image id (DLC and expansions only; null when IGDB has none or the details predate VERSION 3).
 */
data class IgdbRelated(val id: Long, val name: String, val released: Long? = null, val cover: String? = null)

data class IgdbTrailer(val videoId: String, val name: String)

/** What the page shows of one IGDB game, read back from the trimmed JSON of `igdb_meta`. Every part may be missing. */
data class IgdbInfo(
    val name: String,
    val summary: String?,
    /** First release date, UTC epoch seconds. */
    val released: Long?,
    /** Release date per IGDB platform id (the earliest each), by date. */
    val releases: List<Pair<Int, Long>>,
    val genres: List<String>, val themes: List<String>, val modes: List<String>, val perspectives: List<String>,
    val developers: List<String>, val publishers: List<String>, val series: List<String>,
    val criticScore: Int?, val criticCount: Int?, val userScore: Int?, val userCount: Int?,
    val igdbUrl: String?, val officialUrl: String?, val steamUrl: String?, val wikiUrl: String?,
    val trailers: List<IgdbTrailer>, val similar: List<IgdbRelated>, val addons: List<IgdbRelated>,
    val ttb: IgdbTtb?,
) {
    /** True when there is anything to show besides a name (an id IGDB no longer has is stored as `{}`). */
    val hasContent: Boolean get() = summary != null || released != null || genres.isNotEmpty() || themes.isNotEmpty() || modes.isNotEmpty() || perspectives.isNotEmpty() ||
        developers.isNotEmpty() || publishers.isNotEmpty() || series.isNotEmpty() || criticScore != null || userScore != null || ttb != null || igdbUrl != null ||
        officialUrl != null || steamUrl != null || wikiUrl != null || trailers.isNotEmpty() || similar.isNotEmpty() || addons.isNotEmpty()

    val releaseDate: LocalDate? get() = released?.let { Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC).toLocalDate() }
}

/** The two columns of `igdb_meta` the Games list reads without parsing JSON: genre names and the first release date. */
data class IgdbBrief(val genres: List<String>, val released: String?)

/**
 * Trimming IGDB's answer for one game to what the page uses, and reading it back. The stored JSON uses short keys and is capped (lists, text lengths), so one game
 * is about 1 to 2 KB; the answer it comes from is about 6 KB (pretty-printed) and is never stored. URLs are kept only when they are http(s) addresses.
 */
object IgdbMeta {
    val imageId = Regex("[A-Za-z0-9_-]{1,64}")
    fun coverId(game: JSONObject): String? = (game.optJSONObject("cover")?.opt("image_id") as? String)?.takeIf(imageId::matches)

    /** 2: add-ons carry their release date (`dlc` entries `[id, name, date]`). Details stored by an older version are fetched again ([Db]). */
    const val VERSION = 3
    const val MAX_SUMMARY = 1200
    private const val MAX_NAME = 90
    private const val MAX_URL = 300

    private fun clip(s: String, n: Int): String = if (s.length <= n) s else s.take(n - 1).trimEnd() + "…"

    private fun names(o: JSONObject, key: String, max: Int, sub: String? = null): List<String> {
        val a = o.optJSONArray(key) ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until a.length()) {
            val item = a.opt(i)
            val n = when (item) { is JSONObject -> if (sub == null) item.optString("name") else item.optJSONObject(sub)?.optString("name"); else -> null }
            n?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(clip(it, MAX_NAME)) }
            if (out.size >= max) break
        }
        return out.toList()
    }

    private fun related(o: JSONObject, key: String): List<IgdbRelated> {
        val a = o.optJSONArray(key) ?: return emptyList()
        return List(a.length()) { a.optJSONObject(it) }.mapNotNull { r ->
            val id = r?.optLong("id", 0L) ?: 0L
            val n = r?.optString("name")?.trim().orEmpty()
            val released = (r?.opt("first_release_date") as? Number)?.toLong()?.takeIf { it > 0 }
            if (id > 0 && n.isNotEmpty()) IgdbRelated(id, clip(n, MAX_NAME), released, r?.let(::coverId)) else null
        }
    }

    private fun url(s: String?): String? =
        s?.trim()?.takeIf { it.length <= MAX_URL && (it.startsWith("https://") || it.startsWith("http://")) && it.none { c -> c.isWhitespace() || c == '"' || c == '<' || c == '>' } }

    private fun score(o: JSONObject, k: String): Int? = (o.opt(k) as? Number)?.toDouble()?.takeIf { it in 0.0..100.0 }?.let { Math.round(it).toInt() }
    private fun count(o: JSONObject, k: String): Int? = (o.opt(k) as? Number)?.toInt()?.takeIf { it > 0 }

    private val VIDEO_ID = Regex("[A-Za-z0-9_-]{5,20}")

    /** [g] is one element of the `games` answer, [ttb] the game's time to beat if there is one. */
    fun trim(g: JSONObject, ttb: IgdbTtb?): JSONObject {
        val o = JSONObject().put("v", VERSION)
        (g.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { o.put("n", clip(it, MAX_NAME)) }
        (g.opt("summary") as? String)?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }?.let { o.put("s", clip(it, MAX_SUMMARY)) }
        (g.opt("first_release_date") as? Number)?.toLong()?.let { o.put("r", it) }
        // The earliest release date per platform, at most 12 platforms, in date order.
        val per = LinkedHashMap<Int, Long>()
        g.optJSONArray("release_dates")?.let { a ->
            for (i in 0 until a.length()) {
                val d = a.optJSONObject(i) ?: continue
                val p = d.optInt("platform", -1); val t = (d.opt("date") as? Number)?.toLong() ?: continue
                if (p < 0 || p !in IgdbPlatforms.NAMES) continue
                if (per[p] == null || t < per[p]!!) per[p] = t
            }
        }
        if (per.isNotEmpty()) o.put("rd", JSONArray().also { arr -> per.entries.sortedBy { it.value }.take(12).forEach { arr.put(JSONArray().put(it.key).put(it.value)) } })
        fun list(k: String, v: List<String>) { if (v.isNotEmpty()) o.put(k, JSONArray(v)) }
        list("g", names(g, "genres", 6)); list("t", names(g, "themes", 6)); list("m", names(g, "game_modes", 6)); list("pp", names(g, "player_perspectives", 4))
        val dev = LinkedHashSet<String>(); val pub = LinkedHashSet<String>()
        g.optJSONArray("involved_companies")?.let { a ->
            for (i in 0 until a.length()) {
                val c = a.optJSONObject(i) ?: continue
                val n = c.optJSONObject("company")?.optString("name")?.trim().orEmpty().ifEmpty { continue }
                if (c.optBoolean("developer", false) && dev.size < 4) dev.add(clip(n, MAX_NAME))
                if (c.optBoolean("publisher", false) && pub.size < 4) pub.add(clip(n, MAX_NAME))
            }
        }
        list("dev", dev.toList()); list("pub", pub.toList())
        list("fr", (names(g, "franchises", 3) + names(g, "collections", 3)).distinct().take(3))
        score(g, "aggregated_rating")?.let { o.put("ar", it) }; count(g, "aggregated_rating_count")?.let { o.put("arc", it) }
        score(g, "rating")?.let { o.put("ur", it) }; count(g, "rating_count")?.let { o.put("urc", it) }
        url(g.optString("url"))?.takeIf { it.startsWith("https://www.igdb.com/") }?.let { o.put("u", it) }
        // Websites by type (`/v4/website_types`): 1 official, 13 Steam, 3 Wikipedia.
        g.optJSONArray("websites")?.let { a ->
            val seen = HashSet<Int>()
            for (i in 0 until a.length()) {
                val w = a.optJSONObject(i) ?: continue
                val key = when (w.optInt("type", -1)) { 1 -> "wo"; 13 -> "ws"; 3 -> "ww"; else -> continue }
                if (!seen.add(w.optInt("type"))) continue
                url(w.optString("url"))?.let { o.put(key, it) }
            }
        }
        g.optJSONArray("videos")?.let { a ->
            val vs = JSONArray()
            for (i in 0 until a.length()) {
                val v = a.optJSONObject(i) ?: continue
                val id = v.optString("video_id")
                if (!VIDEO_ID.matches(id) || vs.length() >= 3) continue
                vs.put(JSONArray().put(id).put(clip(v.optString("name").ifBlank { "Trailer" }, 60)))
            }
            if (vs.length() > 0) o.put("yt", vs)
        }
        // Each is [id, name, released?, cover?]; a cover with no date keeps the date's place with a 0
        fun pair(r: IgdbRelated) = JSONArray().put(r.id).put(r.name).also { p ->
            if (r.released != null || r.cover != null) p.put(r.released ?: 0L)
            r.cover?.let(p::put)
        }
        fun rel(k: String, items: List<IgdbRelated>) { if (items.isNotEmpty()) o.put(k, JSONArray().also { a -> items.forEach { a.put(pair(it)) } }) }
        rel("sim", related(g, "similar_games").take(8))
        rel("dlc", (related(g, "expansions") + related(g, "dlcs")).distinctBy { it.id }.take(20))
        if (ttb != null && (ttb.hastily != null || ttb.normally != null || ttb.completely != null)) {
            o.put("ttb", JSONObject().also { t ->
                ttb.hastily?.let { t.put("h", it) }; ttb.normally?.let { t.put("n", it) }; ttb.completely?.let { t.put("c", it) }; ttb.count?.let { t.put("k", it) }
            })
        }
        return o
    }

    private fun strings(o: JSONObject, k: String): List<String> = o.optJSONArray(k)?.let { a -> List(a.length()) { a.optString(it) }.filter { it.isNotEmpty() } } ?: emptyList()

    private fun relatedOf(o: JSONObject, k: String): List<IgdbRelated> = o.optJSONArray(k)?.let { a ->
        List(a.length()) { a.optJSONArray(it) }.mapNotNull { p -> if (p == null) null else IgdbRelated(p.optLong(0, 0L), p.optString(1), p.optLong(2, 0L).takeIf { it > 0 }, p.optString(3).takeIf(imageId::matches)).takeIf { it.id > 0 && it.name.isNotEmpty() } }
    } ?: emptyList()

    /** Reads a stored JSON; null when it is not JSON or has no name. A `{}` (IGDB had no such game) gives null too. */
    fun parse(json: String?): IgdbInfo? {
        val o = try { JSONObject(json ?: return null) } catch (e: JSONException) { return null }
        val name = o.optString("n").takeIf { it.isNotEmpty() } ?: return null
        val ttb = o.optJSONObject("ttb")?.let { t ->
            fun v(k: String) = if (t.has(k)) t.optInt(k).takeIf { it > 0 } else null
            IgdbTtb(v("h"), v("n"), v("c"), v("k"))
        }
        fun i(k: String) = if (o.has(k)) o.optInt(k) else null
        return IgdbInfo(
            name, o.optString("s").takeIf { it.isNotEmpty() }, if (o.has("r")) o.optLong("r") else null,
            o.optJSONArray("rd")?.let { a -> List(a.length()) { a.optJSONArray(it) }.mapNotNull { p -> p?.let { it.optInt(0, -1) to it.optLong(1, 0L) }?.takeIf { it.first >= 0 && it.second != 0L } } } ?: emptyList(),
            strings(o, "g"), strings(o, "t"), strings(o, "m"), strings(o, "pp"), strings(o, "dev"), strings(o, "pub"), strings(o, "fr"),
            i("ar"), i("arc"), i("ur"), i("urc"),
            o.optString("u").takeIf { it.isNotEmpty() }, o.optString("wo").takeIf { it.isNotEmpty() }, o.optString("ws").takeIf { it.isNotEmpty() }, o.optString("ww").takeIf { it.isNotEmpty() },
            o.optJSONArray("yt")?.let { a -> List(a.length()) { a.optJSONArray(it) }.mapNotNull { p -> p?.let { IgdbTrailer(it.optString(0), it.optString(1)) }?.takeIf { it.videoId.isNotEmpty() } } } ?: emptyList(),
            relatedOf(o, "sim"), relatedOf(o, "dlc"), ttb,
        )
    }

    /** What `igdb_meta.genres` holds: the genre names joined with `|`; null when there are none. */
    fun genresColumn(info: JSONObject): String? = strings(info, "g").takeIf { it.isNotEmpty() }?.joinToString("|")

    /** The first release date as `YYYY-MM-DD` (UTC), for the sort; null when unknown. */
    fun releasedColumn(info: JSONObject): String? =
        if (info.has("r")) Instant.ofEpochSecond(info.optLong("r")).atZone(ZoneOffset.UTC).toLocalDate().toString() else null

    fun brief(genres: String?, released: String?): IgdbBrief =
        IgdbBrief(genres?.split('|')?.filter { it.isNotEmpty() } ?: emptyList(), released?.takeIf { it.length == 10 })
}
