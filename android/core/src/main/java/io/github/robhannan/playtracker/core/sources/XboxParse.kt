// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.art.ArtCand
import io.github.robhannan.playtracker.core.art.ArtHint
import io.github.robhannan.playtracker.core.art.ArtSet
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeParseException

/** One title of the account's Xbox title history. [lastPlayed] is epoch seconds. */
data class XboxTitle(val id: String, val name: String?, val lastPlayed: Long, val platform: String = XboxParse.PLATFORM, val art: ArtSet = ArtSet(),
    /** The title history's `achievement` block (see [io.github.robhannan.playtracker.core.ach.XboxAch]); null when absent. */
    val ach: io.github.robhannan.playtracker.core.ach.XboxAchievement? = null,
    /** `devices` lists Xbox360 / lists XboxOne or XboxSeries: picks the achievements endpoint of the unlock-dates fetch (see `ach/XboxDates.kt`). */
    val legacy360: Boolean = false, val modernDevices: Boolean = false,
    val edition: XboxEdition? = null,
)

/**
 * Xbox via OpenXBL (no Android imports). Shapes, from a live spike (WP3):
 * `GET /api/v2/player/titleHistory` -> `{"code":200,"content":{"xuid":…,"titles":[{"titleId":"1711563707","name":…,"type":"Game",
 * "devices":["PC","XboxOne","XboxSeries"],"titleHistory":{"lastTimePlayed":"2026-06-06T20:21:41.5620969Z",…},…}]}}`
 * (7 fractional digits; `Instant.parse` takes them) and
 * `GET /api/v2/achievements/stats/{titleId}` -> `{"content":{"statlistscollection":[{"stats":[{"name":"MinutesPlayed","value":"2945"}]}]}}`.
 *
 * Titles kept: `type` "Game" (every title in the real account has it; others are skipped), with a usable titleId and a lastTimePlayed
 * after 2000. Platform (user decision 2026-12-15): 'pc' when `devices` is listed and has none of XboxOne, XboxSeries, Xbox360 (PC/Win32-only
 * titles), else 'xbox'. `devices` lists what a title supports, not where it was played, so PC play of a title that also runs on an Xbox
 * console cannot be told apart and counts as 'xbox'.
 *
 * Stats are one request per title, so a run fetches only [plan]'s picks: titles whose lastTimePlayed moved (or that wait for a
 * re-check, see below), then titles never fetched (the backfill queue), newest first, at most `max` in all.
 *
 * State also stores `editions` by title ID for report labels, independently of the stats queue.
 * State: `{"t": {"<titleId>": {"l": lastPlayedEpochSeconds, "m": minutes?, "r": 1?}}}`. An entry exists once stats were fetched; "m" is
 * absent when the title has no MinutesPlayed; "r" asks for one re-fetch next run (lastTimePlayed moved but minutes did not, and stats can
 * lag the history).
 *
 * Emits a `total` (platform per title) on first fetch, when minutes rose (or first became known), and when lastTimePlayed moved while minutes
 * are unknown (minutes null, so derive can still mark the day). Never on a fall (the higher value is kept).
 */
object XboxParse {
    const val SOURCE = "xbox"
    const val PLATFORM = "xbox"
    private const val MIN_VALID_LAST_PLAYED = 946_684_800L  // 2000-01-01; Xbox uses year 0001 for "never"

    fun parseTitles(body: String): List<XboxTitle> {
        val content = try { JSONObject(body).optJSONObject("content") } catch (e: JSONException) { null }
            ?: throw IllegalArgumentException("not an OpenXBL response")
        val arr = content.optJSONArray("titles") ?: throw IllegalArgumentException("no titles array")
        val out = ArrayList<XboxTitle>(arr.length())
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            if (t.optString("type", "") != "Game") continue
            val id = t.optString("titleId", "")
            if (id.isEmpty() || !id.all { it.isDigit() }) continue
            val devices = t.optJSONArray("devices")?.let { a -> (0 until a.length()).map { a.optString(it, "") }.toSet() }.orEmpty()
            val pcOnly = devices.isNotEmpty() && devices.none { it.startsWith("Xbox") }
            val lp = parseInstant(t.optJSONObject("titleHistory")?.optString("lastTimePlayed", "")) ?: continue
            if (lp < MIN_VALID_LAST_PLAYED) continue
            val name = t.optString("name", "").ifEmpty { null }
            out.add(XboxTitle(id, name, lp, if (pcOnly) "pc" else PLATFORM, artOf(t), achOf(t),
                "Xbox360" in devices, "XboxOne" in devices || "XboxSeries" in devices,
                XboxEdition.fromHistory(name, devices, t.optString("mediaItemType"))))
        }
        return out
    }

    /**
     * Artwork: `displayImage` (a store tile, square; present on 77 of 78 real titles) and, when OpenXBL fills it, `images[]` of `{url, type}` (null on
     * every title of the real account). Poster: Poster, else BoxArt, else BrandedKeyArt, else displayImage, else Tile. Backdrop: SuperHeroArt, else
     * TitledHeroArt. No logo (Xbox's "Logo" is a small tile, not a transparent title logo).
     */
    fun artOf(t: JSONObject): ArtSet {
        val byType = HashMap<String, String>()
        val imgs = t.optJSONArray("images")
        if (imgs != null) for (i in 0 until imgs.length()) {
            val o = imgs.optJSONObject(i) ?: continue
            val type = o.optString("type", "")
            val url = o.optString("url", "")
            if (type.isNotEmpty() && url.isNotEmpty() && type !in byType) byType[type] = url
        }
        val display = (t.opt("displayImage") as? String)?.ifEmpty { null }
        val poster = byType["Poster"]?.let { ArtCand(it, ArtShape.PORTRAIT) }
            ?: byType["BoxArt"]?.let { ArtCand(it, ArtShape.SQUARE) }
            ?: byType["BrandedKeyArt"]?.let { ArtCand(it, ArtShape.PORTRAIT) }
            ?: display?.let { ArtCand(it, ArtShape.SQUARE) }
            ?: byType["Tile"]?.let { ArtCand(it, ArtShape.SQUARE) }
        val backdrop = (byType["SuperHeroArt"] ?: byType["TitledHeroArt"])?.let { ArtCand(it, ArtShape.LANDSCAPE) }
        return ArtSet(poster, backdrop, null)
    }

    /** The account's xuid (`content.xuid` of the title history), or null when absent or not digits. Never logged. */
    fun parseXuid(body: String): String? {
        val x = try { JSONObject(body).optJSONObject("content")?.opt("xuid") } catch (e: JSONException) { null }
        return x?.toString()?.trim()?.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } }
    }

    /** The title's `achievement` block, or null when it is missing or not an object. Negative numbers read as 0. */
    fun achOf(t: JSONObject): io.github.robhannan.playtracker.core.ach.XboxAchievement? {
        val a = t.optJSONObject("achievement") ?: return null
        fun n(k: String) = a.optInt(k, 0).coerceAtLeast(0)
        return io.github.robhannan.playtracker.core.ach.XboxAchievement(
            n("currentAchievements"), n("totalAchievements"), n("currentGamerscore"), n("totalGamerscore"), n("progressPercentage"), a.optInt("baseGameCompleted", 0) == 1,
        )
    }

    fun artHints(titles: List<XboxTitle>): List<ArtHint> = titles.flatMap { it.art.hints(SOURCE, it.id) }

    /** MinutesPlayed (the largest, if several) or null when the title has none. Throws on a body that is not a stats response. */
    fun parseMinutes(body: String): Int? {
        val content = try { JSONObject(body).optJSONObject("content") } catch (e: JSONException) { null }
            ?: throw IllegalArgumentException("not an OpenXBL response")
        val lists = content.optJSONArray("statlistscollection") ?: return null
        var best: Int? = null
        for (i in 0 until lists.length()) {
            val stats = lists.optJSONObject(i)?.optJSONArray("stats") ?: continue
            for (j in 0 until stats.length()) {
                val s = stats.optJSONObject(j) ?: continue
                if (!s.optString("name", "").equals("MinutesPlayed", ignoreCase = true)) continue
                val v = s.opt("value")?.toString()?.trim()?.toDoubleOrNull()?.takeIf { it >= 0 && it <= Int.MAX_VALUE } ?: continue
                val m = v.toInt()
                if (best == null || m > best) best = m
            }
        }
        return best
    }

    /** Which titles to fetch stats for this run: moved or re-check first, then never fetched; each group newest first; at most [max]. */
    fun plan(titles: List<XboxTitle>, state: JSONObject?, max: Int): List<XboxTitle> {
        val prev = state?.optJSONObject("t")
        val moved = ArrayList<XboxTitle>()
        val fresh = ArrayList<XboxTitle>()
        for (t in titles) {
            val p = prev?.optJSONObject(t.id)
            when {
                p == null -> fresh.add(t)
                t.lastPlayed != p.optLong("l", 0) || p.optInt("r", 0) == 1 -> moved.add(t)
            }
        }
        val order = compareByDescending<XboxTitle> { it.lastPlayed }.thenBy { it.id }
        return (moved.sortedWith(order) + fresh.sortedWith(order)).take(max)
    }

    /**
     * [fetched] holds the titles whose stats were fetched this run (value null = no MinutesPlayed). Titles not in it keep their state
     * untouched, so they stay in the queue. Returns the observations and the new state.
     */
    fun diff(titles: List<XboxTitle>, fetched: Map<String, Int?>, state: JSONObject?, observedAt: Instant): Pair<List<Observation>, JSONObject> {
        val prev = state?.optJSONObject("t")
        val next = JSONObject()
        prev?.keys()?.forEach { next.put(it, prev.getJSONObject(it)) }
        val out = ArrayList<Observation>()
        val at = observedAt.iso()
        for (t in titles) {
            if (!fetched.containsKey(t.id)) continue
            val m = fetched[t.id]
            val p = prev?.optJSONObject(t.id)
            val prevM = if (p != null && p.has("m")) p.getInt("m") else null
            val moved = p != null && p.optLong("l", 0) != t.lastPlayed
            val emit = when {
                p == null -> true
                m != null && (prevM == null || m > prevM) -> true
                m == null && prevM == null -> moved
                else -> false
            }
            val keep = if (m != null && (prevM == null || m >= prevM)) m else prevM   // never lower the known minutes
            val e = JSONObject().put("l", t.lastPlayed)
            if (keep != null) e.put("m", keep)
            // History moved but minutes did not: stats may lag, look once more next run.
            if (!emit && moved && m != null && p?.optInt("r", 0) != 1) e.put("r", 1)
            next.put(t.id, e)
            if (!emit) continue
            val lpIso = Instant.ofEpochSecond(t.lastPlayed).iso()
            out.add(
                Observation(
                    source = SOURCE, kind = Kind.TOTAL, observedAt = at, sourceGameId = t.id, title = t.name, platform = t.platform,
                    payload = JSONObject().put("minutes", m ?: JSONObject.NULL).put("last_played", lpIso).put("first_played", JSONObject.NULL),
                    dedupeKey = "xbox:${t.id}:${m ?: "na"}:$lpIso",
                ),
            )
        }
        // Refresh even unchanged titles without emitting totals or consuming stats requests.
        // Zero records an ambiguous device list, so a catalogue guess cannot override it.
        val editions = state?.optJSONObject("editions")?.let { JSONObject(it.toString()) } ?: JSONObject()
        for (t in titles) editions.put(t.id, t.edition?.platformId ?: 0)
        return out to JSONObject().put("t", next).put("editions", editions)
    }

    private fun parseInstant(s: String?): Long? =
        if (s.isNullOrEmpty()) null else try { Instant.parse(s).epochSecond } catch (e: DateTimeParseException) { null }
}
