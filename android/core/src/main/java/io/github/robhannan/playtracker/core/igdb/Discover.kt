// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.igdb

import io.github.robhannan.playtracker.core.prefs.GamePrefs
import io.github.robhannan.playtracker.core.report.WantToPlay
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneOffset

/** The user's ratings stay local. Only game ids and public developer names enter catalogue queries. */
data class Taste(val info: IgdbInfo, val prefs: GamePrefs) {
    val weight = when {
        prefs.favourite -> 4
        prefs.rating == 5 -> 3
        prefs.rating == 4 -> 2
        prefs.rating in 1..2 -> -2
        else -> 0
    }

    fun affinity(game: Discovery): Int {
        val other = game.info
        return (if (info.similar.any { it.id == game.id }) 12 else 0) +
            (if (info.series.any { it in other.series }) 9 else 0) +
            (if (info.developers.any { it in other.developers }) 6 else 0) +
            info.genres.count { it in other.genres } * 2 + info.themes.count { it in other.themes }
    }
}

data class Discovery(val id: Long, val info: IgdbInfo, val cover: String?, val backdrop: String?, val platforms: List<Int>, val releases: List<Int> = platforms) {
    val choice get() = WantToPlay(info.name, true, id, cover, info.releaseDate?.year)
    val score get() = info.criticScore ?: info.userScore
}

data class Suggestion(val game: Discovery, val reason: Taste?, val points: Int)

object Discover {
    const val RESERVE_BYTES = 90_000L
    internal const val FIELDS = "name,cover.image_id,screenshots.image_id,first_release_date,platforms,release_dates.platform,release_dates.date,genres.name,themes.name," +
        "involved_companies.company.name,involved_companies.developer,franchises.name,collections.name,rating,rating_count,aggregated_rating,summary,url"

    // Separate, bounded batches. Completed shelves survive interruptions and are skipped on retry.
    fun refresh(cache: JSONObject, day: LocalDate, platforms: Set<Int>, tastes: List<Taste>, ask: (String, String) -> String?) {
        val today = day.toString()
        val start = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        if (cache.optString("day") == today) return
        val common = "game_type = (0,4,8,9) & version_parent = null & cover != null" +
            if (platforms.isEmpty()) "" else " & platforms = (${platforms.joinToString(",")})"
        val feeds = cache.optJSONObject("feeds") ?: JSONObject().also { cache.put("feeds", it) }
        var complete = true
        fun fetch(key: String, where: String, limit: Int, sort: String = "") {
            if (feeds.optJSONObject(key)?.optString("day") == today) return
            val query = "fields $FIELDS; where $common & $where; $sort limit $limit;"
            val rows = ask("games", query)?.let(IgdbParse::games)
            if (rows == null) { complete = false; return }
            val items = JSONArray()
            for (g in rows.take(limit)) items.put(trim(g))
            feeds.put(key, JSONObject().put("day", today).put("items", items))
        }
        val history = cache.optJSONObject("history") ?: JSONObject().also { cache.put("history", it) }
        if (!history.has(today)) {
            val chart = ask("popularity_primitives", "fields game_id,value; where popularity_type = 1; sort value desc; limit 100;")
                ?.let { runCatching { JSONArray(it) }.getOrNull() }
            val ids = chart?.let { a -> List(a.length()) { a.optJSONObject(it)?.optLong("game_id") }.filterNotNull()
                .mapNotNull(IgdbId::fromLong).distinct().take(100) }.orEmpty()
            if (ids.isNotEmpty()) history.put(today, JSONArray(ids)) else complete = false
        }
        history.keys().asSequence().toList().filter { it < day.minusDays(31).toString() }.forEach { history.remove(it) }
        val popular = ranks(cache, day)
        if (popular.isNotEmpty()) fetch("popular", "id = (${popular.keys.take(32).joinToString(",")})", 32)
        fetch("recent", "first_release_date >= ${start - 29 * 86400} & first_release_date < ${start + 86400}", 18, "sort total_rating_count desc;")
        fetch("soon", "first_release_date >= ${start + 86400} & first_release_date < ${start + 181 * 86400}", 18, "sort hypes desc;")
        val liked = tastes.filter { it.weight > 0 }.sortedByDescending { it.weight }
        val related = liked.flatMap { it.info.similar }.groupingBy { it.id }.eachCount().entries.sortedByDescending { it.value }.take(32)
        if (related.isNotEmpty()) fetch("similar", "id = (${related.joinToString(",") { it.key.toString() }})", 32)
        val studios = liked.flatMap { it.info.developers }.distinct().take(6)
        if (studios.isNotEmpty()) fetch("studio", "involved_companies.company.name = (${studios.joinToString(",") { IgdbApi.quote(it) }})", 16, "sort rating_count desc;")
        fetch("gems", "rating >= 80 & rating_count >= 10 & rating_count < 100 & first_release_date <= $start", 14, "sort rating desc;")
        if (complete) cache.put("day", today)
    }

    fun ranks(cache: JSONObject, day: LocalDate): Map<Long, Int> {
        val ids = cache.optJSONObject("history")?.optJSONArray(day.toString()) ?: return emptyMap()
        return (0 until ids.length()).associate { ids.optLong(it) to it + 1 }
    }

    fun games(cache: JSONObject, platforms: Set<Int>): List<Discovery> {
        val feeds = cache.optJSONObject("feeds") ?: return emptyList()
        return feeds.keys().asSequence().sortedByDescending { feeds.optJSONObject(it)?.optString("day") }.flatMap { key ->
            val items = feeds.optJSONObject(key)?.optJSONArray("items") ?: JSONArray()
            (0 until items.length()).asSequence().mapNotNull { items.optJSONObject(it) }
        }.mapNotNull { game(it, platforms) }.distinctBy { it.id }.toList()
    }

    fun searchResults(body: String) = IgdbParse.games(body)?.take(10)?.mapNotNull { game(trim(it), emptySet()) }?.distinctBy { it.id }

    private fun trim(g: JSONObject): JSONObject {
        val meta = IgdbMeta.trim(g, null)
        val shot = g.optJSONArray("screenshots")?.optJSONObject(0)?.optString("image_id")
        return meta.put("id", g.optLong("id")).put("cover", IgdbMeta.coverId(g))
            .put("shot", shot?.takeIf(IgdbMeta.imageId::matches)).put("platforms", g.optJSONArray("platforms"))
    }

    private fun game(row: JSONObject, platforms: Set<Int>): Discovery? {
        val id = IgdbId.fromLong(row.optLong("id")) ?: return null
        val info = IgdbMeta.parse(row.toString()) ?: return null
        if (info.name.isBlank() || info.name.length > WantToPlay.MAX_TITLE || info.name.any { it.isISOControl() }) return null
        val ids = row.optJSONArray("platforms") ?: JSONArray()
        val releases = List(ids.length()) { ids.optInt(it) }.distinct()
        val available = releases.filter { platforms.isEmpty() || it in platforms }
        if (platforms.isNotEmpty() && available.isEmpty()) return null
        val release = info.releases.firstOrNull { it.first in available }?.second ?: info.released
        if (release != null && release !in -2208988800L..32503680000L) return null
        return Discovery(id, info.copy(released = release), row.optString("cover").takeIf(IgdbMeta.imageId::matches),
            row.optString("shot").takeIf(IgdbMeta.imageId::matches), available, releases)
    }

    fun rank(games: List<Discovery>, tastes: List<Taste>): List<Suggestion> = games.map { game ->
        var best = 0
        var reason: Taste? = null
        var total = 0
        for (taste in tastes) {
            val points = taste.weight * taste.affinity(game)
            total += points
            if (points > best) { best = points; reason = taste }
        }
        Suggestion(game, reason, total + ((game.score ?: 70) - 70) / 5)
    }.sortedByDescending { it.points }
}
