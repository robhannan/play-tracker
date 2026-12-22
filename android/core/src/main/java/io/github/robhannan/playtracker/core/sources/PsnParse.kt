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
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/** One played title from `gamelist/v2/users/me/titles`. [minutes] is null when `playDuration` is missing or unparseable. */
data class PsnTitle(
    val titleId: String,
    val name: String?,
    val category: String,
    val platform: String,
    val playCount: Int?,
    val minutes: Int?,
    val firstPlayed: String?,
    val lastPlayed: String?,
    /** `concept.id`: the same for the PS4 and PS5 versions (and regional titleIds) of one game; derive links them exactly by it. */
    val conceptId: Long? = null,
    /** Artwork URLs from `media.images` (see [PsnParse.artOf]). */
    val art: ArtSet = ArtSet(),
)

/** One page of titles. [nextOffset] is where the next page starts, or null on the last page. */
data class PsnPage(val titles: List<PsnTitle>, val nextOffset: Int?, val total: Int?)

/**
 * PSN played-games parsing and diffing (no Android imports).
 *
 * Real data: `playDuration` is `PT<h>H<m>M<s>S` with any part dropped when zero (`PT69H47M12S`, `PT3M20S`, `PT16S`, `PT0S`), hours
 * unbounded (no days); `lastPlayedDateTime` / `firstPlayedDateTime` have microsecond fractions and are absent on never-played titles.
 * The parser also accepts days, weeks and fractional parts, to be safe.
 *
 * State: `{"titles": {"<titleId>": {"m": minutes, "lp": "…Z"?}}}`. Titles in the state but absent from a response keep their entry.
 */
object PsnParse {
    const val SOURCE = "psn"

    private val PLATFORM = mapOf("ps5_native_game" to "ps5", "ps4_game" to "ps4")

    fun platformOf(category: String?): String? = PLATFORM[category]

    private val DURATION = Regex(
        "^P(?:(\\d+(?:\\.\\d+)?)W)?(?:(\\d+(?:\\.\\d+)?)D)?(?:T(?:(\\d+(?:\\.\\d+)?)H)?(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)S)?)?$",
    )

    /** Whole seconds in an ISO-8601 duration (fraction of a second dropped); null when it is not one. Years and months are not accepted (no fixed length). */
    fun durationSeconds(text: String?): Long? {
        val t = text?.trim()?.uppercase().orEmpty()
        if (t.length < 3 || t.endsWith("T")) return null
        val m = DURATION.matchEntire(t) ?: return null
        val scale = longArrayOf(7 * 86400L, 86400L, 3600L, 60L, 1L)
        var total = BigDecimal.ZERO
        for (i in 0 until 5) {
            val g = m.groupValues[i + 1]
            if (g.isNotEmpty()) total += BigDecimal(g) * BigDecimal(scale[i])
        }
        return total.setScale(0, RoundingMode.FLOOR).toLong()
    }

    /** Minutes = floor(total seconds / 60); null when the text is not a duration. */
    fun durationMinutes(text: String?): Int? =
        durationSeconds(text)?.let { (it / 60).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }

    /** Parses one page. Titles with an unknown category or no titleId are skipped. */
    fun parsePage(body: String): PsnPage {
        val root = try { JSONObject(body) } catch (e: JSONException) { throw IllegalArgumentException("not JSON") }
        val arr = root.optJSONArray("titles") ?: throw IllegalArgumentException("no titles array")
        val out = ArrayList<PsnTitle>(arr.length())
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val id = t.optString("titleId", "").ifEmpty { continue }
            val category = t.optString("category", "")
            val platform = platformOf(category) ?: continue
            out.add(
                PsnTitle(
                    titleId = id,
                    name = t.optString("name", "").ifEmpty { null } ?: (t.opt("localizedName") as? String)?.ifEmpty { null },
                    category = category,
                    platform = platform,
                    playCount = if (t.has("playCount")) t.optInt("playCount") else null,
                    minutes = durationMinutes(t.opt("playDuration") as? String),
                    firstPlayed = instantOrNull(t.opt("firstPlayedDateTime") as? String),
                    lastPlayed = instantOrNull(t.opt("lastPlayedDateTime") as? String),
                    conceptId = (t.opt("concept") as? JSONObject)?.optLong("id", 0L)?.takeIf { it > 0 },
                    art = artOf(t),
                ),
            )
        }
        val total = if (root.has("totalItemCount")) root.optInt("totalItemCount") else null
        val next = if (root.has("nextOffset")) root.optInt("nextOffset") else null
        return PsnPage(out, next, total)
    }

    /**
     * Artwork from a title's `media.images` (else `concept.media.images`): `{url, type}` with types seen on the real account: PORTRAIT_BANNER (2:3,
     * 69 of 161), MASTER (the square store icon, 161; also `imageUrl`), GAMEHUB_COVER_ART (16:9, 161), BACKGROUND_LAYER_ART (56), SIXTEEN_BY_NINE_BANNER
     * (16), FOUR_BY_THREE_BANNER (69), LOGO (a transparent title logo, 126). Poster: portrait banner, else the square MASTER (or `imageUrl`), else
     * the cover. Backdrop: background layer, else 16:9 banner, else the 16:9 cover, else 4:3 banner. URLs are plain CDN paths without tokens.
     */
    fun artOf(t: JSONObject): ArtSet {
        val byType = HashMap<String, String>()
        for (holder in listOf(t.optJSONObject("media"), t.optJSONObject("concept")?.optJSONObject("media"))) {
            val imgs = holder?.optJSONArray("images") ?: continue
            for (i in 0 until imgs.length()) {
                val o = imgs.optJSONObject(i) ?: continue
                val type = o.optString("type", "")
                val url = o.optString("url", "")
                if (type.isNotEmpty() && url.isNotEmpty() && type !in byType) byType[type] = url
            }
        }
        fun pick(vararg types: String): Pair<String, String>? = types.firstNotNullOfOrNull { ty -> byType[ty]?.let { ty to it } }
        val poster = pick("PORTRAIT_BANNER")?.let { ArtCand(it.second, ArtShape.PORTRAIT) }
            ?: (byType["MASTER"] ?: (t.opt("imageUrl") as? String)?.ifEmpty { null })?.let { ArtCand(it, ArtShape.SQUARE) }
            ?: byType["GAMEHUB_COVER_ART"]?.let { ArtCand(it, ArtShape.LANDSCAPE) }
        val backdrop = pick("BACKGROUND_LAYER_ART", "SIXTEEN_BY_NINE_BANNER", "GAMEHUB_COVER_ART", "FOUR_BY_THREE_BANNER")
            ?.let { ArtCand(it.second, ArtShape.LANDSCAPE) }
        return ArtSet(poster, backdrop, byType["LOGO"])
    }

    /** The art hints of [titles], one set per titleId. */
    fun artHints(titles: List<PsnTitle>): List<ArtHint> = titles.flatMap { it.art.hints(SOURCE, it.titleId) }

    /** The offset for the next request, or null to stop: the page's own nextOffset when it advances, else offset + count while under the total. */
    fun nextOffset(page: PsnPage, offset: Int): Int? {
        if (page.titles.isEmpty() && page.nextOffset == null) return null
        page.nextOffset?.let { return if (it > offset) it else null }
        val total = page.total ?: return null
        val n = offset + page.titles.size
        return if (page.titles.isNotEmpty() && n < total) n else null
    }

    private fun instantOrNull(s: String?): String? =
        if (s.isNullOrEmpty()) null else try { Instant.parse(s).iso() } catch (e: DateTimeParseException) { null }

    /**
     * Totals for titles whose minutes or last-played changed (first sight with minutes > 0 emits), and the new state. Never emits
     * for a missing or unparseable duration, a fall in minutes, or zero minutes. A fall or a missing value is not stored over the old
     * state's last-played unless the response gives one; a lower minutes value is recorded (so a later return to the old value is a
     * db no-op by key, and further growth is measured from the lower value).
     */
    fun diff(titles: List<PsnTitle>, state: JSONObject?, observedAt: Instant): Pair<List<Observation>, JSONObject> {
        val prev = state?.optJSONObject("titles")
        val next = JSONObject()
        prev?.keys()?.forEach { next.put(it, prev.getJSONObject(it)) }
        val out = ArrayList<Observation>()
        val at = observedAt.iso()
        val seen = HashSet<String>()
        for (t in titles) {
            if (!seen.add(t.titleId)) continue
            val p = prev?.optJSONObject(t.titleId)
            val lp = t.lastPlayed ?: p?.optString("lp", "")?.ifEmpty { null }
            val minutes = t.minutes
            if (minutes == null) {
                // Nothing usable: keep what we had (and learn a last-played if there is one).
                if (p != null) next.put(t.titleId, JSONObject(p.toString()).also { if (lp != null) it.put("lp", lp); if (t.conceptId != null) it.put("c", t.conceptId) })
                continue
            }
            val prevMinutes = p?.optInt("m", 0)
            val prevLp = p?.optString("lp", "")?.ifEmpty { null }
            // A concept id the state hasn't seen yet re-emits once (same minutes), so totals stored before WP7 gain the link.
            val newConcept = t.conceptId != null && p?.optLong("c", 0L) != t.conceptId
            val changed = if (p == null) true else minutes > prevMinutes!! || (minutes == prevMinutes && lp != prevLp) || newConcept
            if (changed && minutes > 0) {
                out.add(
                    Observation(
                        source = SOURCE, kind = Kind.TOTAL, observedAt = at, sourceGameId = t.titleId, title = t.name, platform = t.platform,
                        payload = JSONObject()
                            .put("minutes", minutes)
                            .put("last_played", lp ?: JSONObject.NULL)
                            .put("first_played", t.firstPlayed ?: JSONObject.NULL)
                            .put("category", t.category)
                            .put("play_count", t.playCount ?: JSONObject.NULL)
                            .put("concept_id", t.conceptId ?: JSONObject.NULL),
                        dedupeKey = "psn:${t.titleId}:$minutes:${lp ?: "-"}" + (t.conceptId?.let { ":c$it" } ?: ""),
                    ),
                )
            }
            val s = JSONObject().put("m", minutes)
            if (lp != null) s.put("lp", lp)
            val c = t.conceptId ?: p?.optLong("c", 0L)?.takeIf { it > 0 }
            if (c != null) s.put("c", c)
            next.put(t.titleId, s)
        }
        return out to JSONObject().put("titles", next)
    }
}

/** The tokens in a token-endpoint response. Never printed or logged. */
class PsnTokens(val access: String, val refresh: String?, val expiresInSeconds: Long, val refreshExpiresInSeconds: Long?)

enum class PsnAuthStep { USE_ACCESS, REFRESH, NPSSO }

object PsnAuth {
    const val NEEDS_NPSSO = "PSN needs a new NPSSO"
    const val REFRESH_KEY = "psn.refresh"   // the secrets-store key of the refresh token

    /** Refresh the access token when it expires within this long. */
    const val REFRESH_MARGIN_SECONDS = 300L

    /**
     * The auth attempts to make, in order. A cached access token is used while it has more than [REFRESH_MARGIN_SECONDS] left; the
     * refresh token is tried when present and (if its expiry is known) not already expired; the NPSSO is the last resort and is also
     * what the caller falls back to when a step is rejected. An empty list means there is nothing to authenticate with.
     */
    fun plan(
        now: Instant, accessExpiresAt: Instant?, refreshExpiresAt: Instant?, hasRefresh: Boolean, hasNpsso: Boolean,
    ): List<PsnAuthStep> = buildList {
        if (accessExpiresAt != null && accessExpiresAt.epochSecond - now.epochSecond > REFRESH_MARGIN_SECONDS) add(PsnAuthStep.USE_ACCESS)
        if (hasRefresh && (refreshExpiresAt == null || refreshExpiresAt.isAfter(now))) add(PsnAuthStep.REFRESH)
        if (hasNpsso) add(PsnAuthStep.NPSSO)
    }

    /** The `code` query parameter of a redirect Location; null when absent. */
    fun authCode(location: String?): String? {
        val loc = location ?: return null
        val q = loc.substringAfter('?', "").substringBefore('#')
        if (q.isEmpty()) return null
        for (pair in q.split('&')) {
            val k = pair.substringBefore('=')
            if (k == "code") return java.net.URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8").ifEmpty { null }
        }
        return null
    }

    fun parseTokens(body: String): PsnTokens? = try {
        val o = JSONObject(body)
        val access = o.optString("access_token", "")
        if (access.isEmpty()) null
        else PsnTokens(
            access,
            o.optString("refresh_token", "").ifEmpty { null },
            o.optLong("expires_in", 0),
            if (o.has("refresh_token_expires_in")) o.optLong("refresh_token_expires_in") else null,
        )
    } catch (e: JSONException) {
        null
    }
}

/** The outcome of [PsnSchedule.decide]: fetch now, or skip until [nextAfter]. */
data class PsnFetchDecision(val fetch: Boolean, val reason: String, val nextAfter: Instant?)

/**
 * When to fetch the PSN titles list (about 692 KB per fetch, and Sony does not compress it): at most every [FETCH_EVERY], not every
 * hourly run. Kept in `source_state` next to the titles: `titles_at` (iso time of the last successful titles fetch; a failed run
 * writes no state, so it doesn't advance and the next run retries) and the optional override `force_next: true`.
 *
 * Override hook: anything that wants an immediate fetch (the TV watcher seeing the PS5 input go off, a receiver endpoint, a debug
 * flag) sets `force_next` to true in the psn `source_state` row ([withForceNext]); the next run fetches regardless of the interval
 * and its new state drops the flag (it is only kept if that run fails, so the request isn't lost). No trigger is built yet.
 */
object PsnSchedule {
    val FETCH_EVERY: Duration = Duration.ofHours(3)

    /** The hourly job fires inside a flex window and may come a few minutes early; without this a 2 h 50 min gap would wait another hour. */
    val TOLERANCE: Duration = Duration.ofMinutes(20)

    const val KEY_TITLES_AT = "titles_at"
    const val KEY_FORCE = "force_next"

    fun titlesAt(state: JSONObject?): Instant? =
        state?.optString(KEY_TITLES_AT, "")?.ifEmpty { null }?.let { try { Instant.parse(it) } catch (e: DateTimeParseException) { null } }

    fun decide(state: JSONObject?, now: Instant): PsnFetchDecision {
        if (state?.optBoolean(KEY_FORCE, false) == true) return PsnFetchDecision(true, "forced", null)
        val last = titlesAt(state) ?: return PsnFetchDecision(true, "no earlier fetch", null)
        // A last fetch in the future (clock set back) must not block fetching for hours.
        if (last.isAfter(now.plus(TOLERANCE))) return PsnFetchDecision(true, "clock went back", null)
        val due = last.plus(FETCH_EVERY).minus(TOLERANCE)
        return if (!now.isBefore(due)) PsnFetchDecision(true, "interval elapsed", null)
        else PsnFetchDecision(false, "interval not elapsed", last.plus(FETCH_EVERY))
    }

    /** [state] after a successful fetch: stamped with [now]; the `force_next` flag is not carried over. */
    fun stamped(state: JSONObject, now: Instant): JSONObject = state.apply { remove(KEY_FORCE); put(KEY_TITLES_AT, now.iso()) }

    /** A copy of [state] (or a fresh object) with the override set. */
    fun withForceNext(state: JSONObject?): JSONObject = JSONObject(state?.toString() ?: "{}").put(KEY_FORCE, true)
}
