// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.art.ArtCand
import io.github.robhannan.playtracker.core.art.ArtHint
import io.github.robhannan.playtracker.core.art.ArtSet
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** One game's play on one date, summed over the console's players. [seconds] is in the API's unit (see [NintendoParse.UNIT_SECONDS]). */
data class NintendoPlay(val applicationId: String, val title: String?, val date: String, val seconds: Long, val imageUri: String? = null)

/** One console's parsed daily summaries, with the platform it maps to ('switch2' or 'switch'). */
data class NintendoDevicePlays(val platform: String, val plays: List<NintendoPlay>)

/**
 * Nintendo Parental Controls daily summaries (no Android imports). Shape, from pynintendoparental and a live response (WP4):
 * `GET /v2/actions/playSummary/fetchDailySummaries?deviceId=…` -> `{ "dailySummaries": [ { "date": "2026-12-15", "result": "CALCULATING"|…,
 * "playingTime": n, "miscTime": n, "exceededTime", "disabledTime", "players": [ { "profile": {…}, "playingTime": n,
 * "playedGames": [ { "meta": { "applicationId": "…", "title": "…", … }, "playingTime": n } ] } ] } ], … }`. The older API called
 * `players` `devicePlayers` and `playedGames` `playedApps` with `applicationId`/`title` flat; both are accepted. Dates are local dates in
 * the X-Moon-TimeZone sent ([io.github.robhannan.playtracker.core.LocalZone]) and used as given. Games are summed across players (one console, one game, one day).
 * Time that belongs to no listed game (`miscTime`, a day's entry without games) is not play of a game and is ignored.
 *
 * Unit: minutes, as pynintendoparental (the maintained library) documents; the user's decision 2026-12-15, until a real session
 * shows otherwise (nxapi divides by 60, i.e. seconds: if so, set [UNIT_SECONDS] to 60, one place). Minutes are floored
 * and a game-day under one minute is not emitted (a 0-minute row would show as "0 m").
 *
 * State: `{"days": {"<platform>|<date>": {"<applicationId>": minutes}}}`; only growth is emitted, a fall keeps the higher value.
 */
object NintendoParse {
    const val SOURCE = "nintendo"
    const val UNIT_SECONDS = 1L  // API time units per minute (minutes; 60 if the API turns out to report seconds)
    const val KEEP_DAYS = 120L

    private val DATE = Regex("""^\d{4}-\d{2}-\d{2}$""")

    /** 'switch2' for platformGeneration P01 (and anything newer than P00); 'switch' otherwise. */
    fun platformOf(generation: String?): String {
        val n = generation?.trim()?.uppercase()?.removePrefix("P")?.toIntOrNull() ?: return "switch"
        return if (n >= 1) "switch2" else "switch"
    }

    /** `{ownedDevices:[{device:{id, platformGeneration, …}, deviceId?, …}]}` -> (id, platform) pairs; devices without an id are skipped. */
    fun parseDevices(body: String): List<Pair<String, String>> {
        val root = obj(body)
        val arr = root.optJSONArray("ownedDevices") ?: root.optJSONArray("items") ?: throw IllegalArgumentException("no ownedDevices array")
        val out = ArrayList<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val d = o.optJSONObject("device") ?: o
            val id = d.optString("id", "").ifEmpty { o.optString("deviceId", "") }
            if (id.isEmpty()) continue
            out.add(id to platformOf(d.optString("platformGeneration", "")))
        }
        return out
    }

    fun parseDaily(body: String): List<NintendoPlay> {
        val root = obj(body)
        val days = root.optJSONArray("dailySummaries") ?: root.optJSONArray("items") ?: throw IllegalArgumentException("no dailySummaries array")
        val sums = LinkedHashMap<Pair<String, String>, Long>()   // (date, app) -> seconds
        val titles = HashMap<String, String>()
        val images = HashMap<String, String>()
        for (i in 0 until days.length()) {
            val day = days.optJSONObject(i) ?: continue
            val date = day.optString("date", "")
            if (!DATE.matches(date) || !validDate(date)) continue
            val players = day.optJSONArray("players") ?: day.optJSONArray("devicePlayers") ?: JSONArray()
            for (p in 0 until players.length()) {
                val player = players.optJSONObject(p) ?: continue
                val games = player.optJSONArray("playedGames") ?: player.optJSONArray("playedApps") ?: continue
                for (g in 0 until games.length()) {
                    val game = games.optJSONObject(g) ?: continue
                    val meta = game.optJSONObject("meta")
                    val id = (meta?.optString("applicationId", "") ?: "").ifEmpty { game.optString("applicationId", "") }
                    if (id.isEmpty()) continue
                    val t = (game.opt("playingTime") as? Number)?.toLong() ?: continue
                    if (t <= 0) continue
                    sums.merge(date to id, t, Long::plus)
                    val title = (meta?.optString("title", "") ?: "").ifEmpty { game.optString("title", "") }
                    if (title.isNotEmpty()) titles[id] = title
                    (meta?.optString("imageUri", "") ?: "").ifEmpty { null }?.let { images[id] = it }
                }
            }
        }
        return sums.map { (k, v) -> NintendoPlay(k.second, titles[k.second], k.first, v, images[k.second]) }
    }

    /**
     * One `daily` observation per (game, date) whose minutes grew since [state] (first sight with minutes >= 1 emits), and the new state.
     * Consoles of the same platform add up. Never emits for under a minute or a fall.
     */
    fun diff(devices: List<NintendoDevicePlays>, state: JSONObject?, observedAt: Instant): Pair<List<Observation>, JSONObject> {
        val prev = state?.optJSONObject("days")
        val next = JSONObject()
        val cutoff = observedAt.atZone(java.time.ZoneOffset.UTC).toLocalDate().minusDays(KEEP_DAYS).toString()
        prev?.keys()?.forEach { k -> if (k.substringAfter('|') >= cutoff) next.put(k, JSONObject(prev.getJSONObject(k).toString())) }
        // platform|date -> app -> (seconds, title)
        val sums = LinkedHashMap<String, LinkedHashMap<String, Pair<Long, String?>>>()
        for (d in devices) for (p in d.plays) {
            val m = sums.getOrPut("${d.platform}|${p.date}") { LinkedHashMap() }
            val old = m[p.applicationId]
            m[p.applicationId] = ((old?.first ?: 0L) + p.seconds) to (p.title ?: old?.second)
        }
        val out = ArrayList<Observation>()
        val at = observedAt.iso()
        for ((key, apps) in sums.toSortedMap()) {
            val platform = key.substringBefore('|')
            val date = key.substringAfter('|')
            val day = next.optJSONObject(key) ?: JSONObject().also { next.put(key, it) }
            for ((app, st) in apps.toSortedMap()) {
                val minutes = (st.first / UNIT_SECONDS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                if (minutes < 1) continue
                val before = day.optInt(app, 0)
                if (minutes <= before) continue
                day.put(app, minutes)
                out.add(
                    Observation(
                        source = SOURCE, kind = Kind.DAILY, observedAt = at, sourceGameId = app, title = st.second, platform = platform,
                        payload = JSONObject().put("date", date).put("minutes", minutes),
                        dedupeKey = "nintendo:$app:$date:$minutes",
                    ),
                )
            }
        }
        return out to JSONObject().put("days", next)
    }

    /** One poster-slot hint per game seen playing: `meta.imageUri` (not yet seen on a real game; assumed a public CDN square icon; the downloaded size corrects the shape). */
    fun artHints(devices: List<NintendoDevicePlays>): List<ArtHint> =
        devices.flatMap { d -> d.plays.mapNotNull { p -> p.imageUri?.let { ArtSet(poster = ArtCand(it, ArtShape.SQUARE)).hints(SOURCE, p.applicationId) } } }.flatten()

    /** Error classes from a failed moon response body: `update_required` when Nintendo wants a newer app version/build. */
    fun isUpdateRequired(body: String?): Boolean = body != null && body.contains("update_required")

    private fun validDate(s: String) = try { LocalDate.parse(s); true } catch (e: DateTimeParseException) { false }

    private fun obj(body: String): JSONObject = try { JSONObject(body) } catch (e: JSONException) { throw IllegalArgumentException("not JSON") }
}
