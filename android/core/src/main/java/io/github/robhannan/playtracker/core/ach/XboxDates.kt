// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.derive.Totals
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.sources.XboxTitle
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

/**
 * Rough "when was this played" for Xbox titles whose play time is unknown (no `MinutesPlayed`: mostly Xbox 360 era), from the unlock times of the
 * achievements the account earned (no `android.*`). Stored per title in the `ach_dates` table (schema v8): first unlock, last unlock and the number of
 * distinct unlock days (local, [io.github.robhannan.playtracker.core.LocalZone]). **Never** observations, play days, streaks, weeks or totals: it only decorates cards and the detail page.
 *
 * Endpoints (OpenXBL, public OpenAPI at https://api.xbl.io/docs/json; the response bodies are not specified there, see "Xbox: unknown time and 360
 * dates" in docs/PLAN.md section 8 for what was verified and what must be checked on the device):
 *  - Xbox One / Series / PC titles: `GET /api/v2/achievements/player/{xuid}/{titleId}` ("Get player achievements for a specific game").
 *  - Xbox 360 titles: `GET /api/v2/achievements/x360/{xuid}/title/{titleId}` ("Get Xbox 360 player achievements for a title").
 *  A title listing Xbox360 together with XboxOne/XboxSeries tries the One endpoint first and the 360 one when that gives no unlock time.
 * The xuid is `content.xuid` of the title history the Xbox source fetches anyway.
 */
object XboxDates {
    const val MAX_REQUESTS = 5
    const val MIN_REMAINING = 20
    /** A failed title is tried again after this long (earlier when its earned count rises). */
    const val RETRY_FAILED_S = 3 * 24 * 3600L
    const val MAX_PAGES = 3
    const val GAP_MS = 1100L
    private const val BASE = "https://xbl.io/api/v2"
    private const val MIN_VALID_EPOCH = 978_307_200L   // 2001-01-01: the 360's launch was 2005; year 0001 means "not unlocked"

    /** What the table holds for one title, as the planner needs it. [status]: `ok` | `none` (answered, no dated unlock) | `failed`. */
    data class Stored(val earned: Int, val status: String, val fetchedAt: Long)

    /** One `ach_dates` row. [first] and [last] are ISO UTC; both null for status `none` and `failed`. */
    data class DateRow(
        val titleId: String, val earned: Int, val status: String, val first: String?, val last: String?, val days: Int, val fetchedAt: String,
    )

    /**
     * The titles to ask about this run: Xbox titles whose minutes are unknown (their stats were fetched and had no MinutesPlayed: an entry in the
     * Xbox source's [state] without `m`) with at least one earned achievement, that were never asked, or whose earned count rose since, or that failed
     * and are due. Most recently played first, at most [max]; none when fewer than [MIN_REMAINING] requests are left this hour (or the count is unknown).
     */
    fun plan(titles: List<XboxTitle>, state: JSONObject?, stored: Map<String, Stored>, remaining: Int?, now: Instant, max: Int = MAX_REQUESTS): List<XboxTitle> {
        if (remaining == null || remaining < MIN_REMAINING) return emptyList()
        val t = state?.optJSONObject("t") ?: return emptyList()
        val order = compareByDescending<XboxTitle> { it.lastPlayed }.thenBy { it.id }
        return titles.filter { title ->
            val e = t.optJSONObject(title.id)
            val earned = title.ach?.current ?: 0
            val s = stored[title.id]
            e != null && !e.has("m") && earned > 0 &&
                (s == null || earned > s.earned || (s.status == "failed" && now.epochSecond - s.fetchedAt >= RETRY_FAILED_S))
        }.sortedWith(order).take(max)
    }

    /** One page of an achievements answer: the unlock times it holds and the continuation token (null on the last page). */
    class Page(val unlocks: List<Instant>, val next: String?, val items: List<XItem> = emptyList())

    /**
     * One achievement of the list, for `ach_items` (the same fetch serves the dates and the items, so a title is never fetched twice). [time] is null when the
     * unlock time is unknown (year 0001 / 1753: Xbox 360 offline unlocks) although [earned] is true.
     */
    class XItem(val id: String, val name: String, val description: String?, val earned: Boolean, val time: Instant?, val rarity: Double?, val hidden: Boolean, val icon: String? = null) {
        fun toAchItem(titleId: String, fetchedAt: String) =
            AchItem("xbox", titleId, id, name, description, earned, time?.iso(), rarity, hidden, null, fetchedAt, icon)
    }

    /**
     * Reads either shape leniently: `content.achievements[]` (Xbox One and later: `progressState` "Achieved", `progression.timeUnlocked`) or the 360
     * list (`unlocked` / `unlockedOnline`, `timeUnlocked`, `timeUnlockedOffline`); the array may also sit directly under `content` or at the top. An item
     * counts when no unlocked-flag says otherwise and it has a valid time (after 2001: year 0001 is Xbox's "never"). Times may lack the `Z`.
     * Throws [IllegalArgumentException] for a body that is not JSON or holds no achievements array.
     */
    fun parsePage(body: String, titleId: String? = null): Page {
        val root = try { JSONObject(body) } catch (e: JSONException) { throw IllegalArgumentException("not an OpenXBL response") }
        val content = root.opt("content")
        val holder = content as? JSONObject ?: root
        val arr: JSONArray = (content as? JSONArray) ?: holder.optJSONArray("achievements") ?: root.optJSONArray("achievements")
            ?: throw IllegalArgumentException("no achievements array")
        val out = ArrayList<Instant>()
        val items = ArrayList<XItem>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val locked = explicitlyLocked(a)
            val time = if (locked) null else time(a.optJSONObject("progression")?.opt("timeUnlocked")) ?: time(a.opt("timeUnlocked")) ?: time(a.opt("timeUnlockedOffline"))
            if (time != null) out.add(time)
            val name = AchItems.name(a.optString("name", "")) ?: continue
            val earned = !locked && (earnedFlag(a) ?: (time != null))
            val desc = AchItems.desc(a.optString("description", "")) ?: AchItems.desc(a.optString("lockedDescription", ""))
            val id = a.opt("id")?.toString()?.takeIf { it.isNotEmpty() && it != "null" } ?: name
            val rarity = AchItems.percent(a.optJSONObject("rarity")?.opt("currentPercentage"))
            items.add(XItem(id, name, desc, earned, if (earned) time else null, rarity, a.optBoolean("isSecret", false), icon(a, titleId)))
        }
        val paging = holder.optJSONObject("pagingInfo") ?: root.optJSONObject("pagingInfo")
        val token = listOf(paging?.opt("continuationToken"), holder.opt("continuationToken"), root.opt("continuationToken"))
            .firstNotNullOfOrNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() && s != "null" } }
        return Page(out, token, items)
    }

    /**
     * The icon address: the `Icon` entry of `mediaAssets` (Xbox One and later), else for a 360 achievement (`imageId`, no URL) the address Microsoft's image server
     * still answers, `https://image-ssl.xboxlive.com/global/t.<title id in hex>/ach/0/<image id in hex>` (checked 2026-12-17 for Fallout: New Vegas; the same path
     * on `image.xboxlive.com` has no TLS certificate, so only plain http works there). Null when neither is there.
     */
    fun icon(a: JSONObject, titleId: String?): String? {
        val assets = a.optJSONArray("mediaAssets")
        if (assets != null) for (i in 0 until assets.length()) {
            val m = assets.optJSONObject(i) ?: continue
            if (m.optString("type", "").equals("Icon", ignoreCase = true)) ArtUrls.icon(m.optString("url", ""))?.let { return it }
        }
        val img = a.opt("imageId")?.toString()?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        val t = titleId?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return ArtUrls.icon("https://image-ssl.xboxlive.com/global/t.${t.toString(16).padStart(8, '0')}/ach/0/${img.toString(16)}")
    }

    /** True / false when the item says so (`progressState` or an unlocked flag); null when it does not say. */
    private fun earnedFlag(a: JSONObject): Boolean? {
        val state = a.opt("progressState") as? String
        if (state != null) return state.equals("Achieved", ignoreCase = true)
        if (explicitlyLocked(a)) return false
        return if (listOf("unlocked", "isUnlocked", "unlockedOnline").any { a.opt(it) == true }) true else null
    }

    private fun explicitlyLocked(a: JSONObject): Boolean {
        val state = a.opt("progressState") as? String
        if (state != null) return !state.equals("Achieved", ignoreCase = true)
        for (k in listOf("unlocked", "isUnlocked", "unlockedOnline")) if (a.opt(k) == false) {
            if (k == "unlockedOnline" && a.opt("unlocked") == true) return false
            return true
        }
        return false
    }

    private fun time(v: Any?): Instant? {
        val s = (v as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val i = try { Instant.parse(s) } catch (e: DateTimeParseException) {
            try { LocalDateTime.parse(s).toInstant(ZoneOffset.UTC) } catch (e2: DateTimeParseException) { return null }
        }
        return i.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).takeIf { it.epochSecond >= MIN_VALID_EPOCH }
    }

    /** First, last and the number of distinct local days ([io.github.robhannan.playtracker.core.LocalZone], so a DST change moves nothing) of [unlocks]; null when there are none. */
    fun summarize(unlocks: List<Instant>, now: Instant, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): Triple<String, String, Int>? {
        if (unlocks.isEmpty()) return null
        val days = unlocks.map { it.atZone(zone).toLocalDate() }.toSet().size
        return Triple(unlocks.min().iso(), unlocks.max().iso(), days)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    class Outcome(
        val rows: List<DateRow>, val requests: Int, val bytes: Long, val remaining: Int?, val error: String? = null, val notes: List<String> = emptyList(),
        /** Title id -> its achievements, for every title whose list was answered (an empty list: answered, none). */
        val items: Map<String, List<XItem>> = emptyMap(),
        /** Title ids whose request failed (not a rate limit): counted as a failed try. */
        val failed: Set<String> = emptySet(),
    )

    private sealed class Got {
        class Times(val unlocks: List<Instant>, val items: List<XItem> = emptyList()) : Got()
        class Fail(val why: String) : Got()
        class Stop(val why: String, val auth: Boolean = false) : Got()
    }

    /** Asks for the [picks] (see [plan]) within [limits]; [remaining] is the Xbox hourly count left, updated from every response header. [sleep] spaces the requests. */
    fun run(
        http: Http, key: String, xuid: String, picks: List<XboxTitle>, limits: AchLimits, remaining: Int?, now: Instant,
        /** Titles fetched for their items only: no date row is written for them. */
        noDates: Set<String> = emptySet(),
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): Outcome {
        val rows = ArrayList<DateRow>()
        val itemsOut = LinkedHashMap<String, List<XItem>>()
        val failed = LinkedHashSet<String>()
        val notes = ArrayList<String>()
        var left = remaining
        var error: String? = null

        fun get(url: String): HttpResult {
            if (limits.requests > 0) sleep(GAP_MS)
            val r = http.request(HttpRequest(url, headers = mapOf("X-Authorization" to key, "Accept" to "application/json"), timeoutMs = 8_000))
            when (r) {
                is HttpResult.Ok -> { limits.spent(r.body.length); r.headers["x-ratelimit-remaining"]?.trim()?.toIntOrNull()?.let { left = it } }
                is HttpResult.Failure -> limits.spent(r.body.length)
                else -> limits.spent(0)
            }
            return r
        }

        fun list(path: String, titleId: String? = null): Got {
            val all = ArrayList<Instant>()
            val allItems = ArrayList<XItem>()
            var token: String? = null
            for (page in 0 until MAX_PAGES) {
                if (page > 0 && !limits.allows()) break
                val r = get(BASE + path + (token?.let { "?continuationToken=" + enc(it) } ?: ""))
                when (r) {
                    is HttpResult.Ok -> {
                        val p = try { parsePage(r.body, titleId) } catch (e: IllegalArgumentException) { return Got.Fail("response not understood") }
                        all.addAll(p.unlocks); allItems.addAll(p.items)
                        token = p.next
                        if (token == null) return Got.Times(all, allItems)
                    }
                    is HttpResult.RateLimited -> return Got.Stop("xbox achievements rate limited (429)")
                    is HttpResult.NetworkError -> return Got.Stop("xbox achievements network error (${r.what})")
                    is HttpResult.Failure -> return if (r.status == 401 || r.status == 403) Got.Stop("OpenXBL key rejected", true) else Got.Fail("HTTP ${r.status}")
                }
            }
            return Got.Times(all, allItems)   // a long list stopped at the page cap: the dates seen so far
        }

        for (t in picks) {
            if (!limits.allows()) { notes.add("budget reached"); break }
            if (left != null && left!! < MIN_REMAINING) { notes.add("rate budget low ($left left)"); break }
            val earned = t.ach?.current ?: 0
            val one = "/achievements/player/$xuid/${t.id}"
            val x360 = "/achievements/x360/$xuid/title/${t.id}"
            // A title with a 360 version (also on One/Series by backward compatibility) keeps its unlocks in the 360 list: the One list comes back empty for
            // it (seen for Halo: Reach and Halo 4), so ask the 360 list first and the other only as a fallback.
            val first = if (t.legacy360) x360 else one
            var got = list(first, t.id)
            val empty = got is Got.Fail || (got is Got.Times && got.unlocks.isEmpty() && got.items.none { it.earned })
            if (t.legacy360 && t.modernDevices && empty) {
                // Out of budget before the fallback: no row, so the title is asked again next run instead of being stored as "none" for good.
                if (!limits.allows()) { notes.add("budget reached"); break }
                got = list(one, t.id)
            }
            val at = now.iso()
            when (val g = got) {
                is Got.Stop -> { error = g.why; break }
                is Got.Fail -> { failed.add(t.id); if (t.id !in noDates) rows.add(DateRow(t.id, earned, "failed", null, null, 0, at)); notes.add(g.why + " for one title") }
                is Got.Times -> {
                    itemsOut[t.id] = g.items
                    if (t.id !in noDates) {
                        val s = summarize(g.unlocks, now)
                        rows.add(if (s == null) DateRow(t.id, earned, "none", null, null, 0, at) else DateRow(t.id, earned, "ok", s.first, s.second, s.third, at))
                    }
                }
            }
        }
        return Outcome(rows, limits.requests, limits.bytes, left, error, notes, itemsOut, failed)
    }
}

/** The Xbox title list and the account's xuid, handed from the Xbox source to the achievements phase (never stored, never logged). */
class XboxHandoff(val titles: List<XboxTitle>, val xuid: String, val remaining: Int?, val now: Instant) {
    override fun toString() = "XboxHandoff(${titles.size} titles)"   // never the xuid
}
