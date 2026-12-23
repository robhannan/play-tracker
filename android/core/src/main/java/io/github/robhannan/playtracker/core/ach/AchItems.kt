// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.iso
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * One achievement or trophy of one source key (no `android.*`): a row of `ach_items` (schema v13). [earnedAt] is ISO UTC or null (not earned, or earned with a
 * time the source does not know: Xbox 360 offline unlocks carry year 1753/0001). [rarity] is the percentage of players who earned it. [group] is the PSN trophy
 * group (null for the base game; anything else is DLC). Not play data: never an observation, never exported (a restore refetches), never a play day.
 */
data class AchItem(
    val source: String, val sourceGameId: String, val achId: String, val name: String, val description: String?,
    val earned: Boolean, val earnedAt: String?, val rarity: Double?, val hidden: Boolean, val group: String? = null, val fetchedAt: String = "",
    /** Icon address (allow-listed image host, see [io.github.robhannan.playtracker.core.art.ArtUrls.icon]; the browser loads it, nothing is downloaded) and, for Steam, the grey "locked" variant. */
    val icon: String? = null, val iconLocked: String? = null,
)

object AchItems {
    const val MAX_DESC = 300
    const val MAX_NAME = 120

    private fun clip(s: String, n: Int): String = if (s.length <= n) s else s.take(n - 1).trimEnd() + "…"

    /** Whitespace collapsed, at most [MAX_DESC] characters; null when empty. */
    fun desc(s: String?): String? = s?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }?.let { clip(it, MAX_DESC) }
    fun name(s: String?): String? = s?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }?.let { clip(it, MAX_NAME) }

    /** A percentage given as a number or a string ("12.3"), 0 to 100, two decimals; null otherwise. */
    fun percent(v: Any?): Double? {
        val d = when (v) { is Number -> v.toDouble(); is String -> v.trim().toDoubleOrNull(); else -> null } ?: return null
        return if (d.isNaN() || d < 0.0 || d > 100.0) null else Math.round(d * 100) / 100.0
    }
}

/** What an items run produced: the items, which keys were answered (and how), and the usual accounting. [error] is safe text (no keys, no URLs). */
class ItemsOutcome(
    val items: List<AchItem>, val results: List<ItemResult>, val requests: Int, val bytes: Long, val error: String? = null, val notes: List<String> = emptyList(),
)

/** [status]: `ok` (items stored), `none` (answered, no items) or `err` (failed; counted). */
class ItemResult(val cand: ItemCand, val status: String, val storyCandidate: Boolean = false)

/** A game key that may need its items: what the achievement summary and the play days say about it. [lastPlayed] is `YYYY-MM-DD` or null. [extra] is source specific (PSN: `npCommunicationId|ps5`). */
data class ItemCand(val source: String, val id: String, val lastPlayed: String?, val earned: Int, val total: Int?, val extra: String? = null) {
    val key: String get() = "$source:$id"

    /** PSN: the trophy set ids of the title (`extra` is `np1,np2|platform`; one id for most titles). Empty for other sources or when there is none. */
    val npSets: List<String> get() = if (source != "psn") emptyList() else extra?.substringBefore('|').orEmpty().split(',').filter { it.isNotEmpty() }
    /** How many sets' items this key needs: [npSets] for PSN (at least 1), else 1. */
    val setCount: Int get() = maxOf(1, npSets.size)
}

/**
 * Which keys to fetch items for (state: `source_state` row [STATE], `{"k": {"<source>:<id>": {"s","e","lp","t","f","r","c","p"}}}`):
 *  - `s` ok | none | err, `e` earned count at the fetch (the summary's figure), `lp` last played date at the fetch, `t` fetch epoch seconds,
 *    `f` failures in a row, `r` one re-check wanted (played within a day of the fetch), `c` a story candidate exists, `p` the Steam rarity list was fetched,
 *    `ns` how many trophy sets the fetch covered (PSN titles with several; absent = 1), `ic` icons are handled for the key (set by every PSN / Xbox fetch, which carries
 *    the icon addresses, and for Steam by the schema fetch; an entry without it is an icon backfill, see [iconPlan] and the `iconMax` of [plan]).
 * Order: (1) dirty: played since or earned count changed, (2) the one re-check, three hours after, (3) failures under [MAX_FAILURES], (4) the fill: never
 * fetched, most recently played first. Nothing is fetched twice for no reason: an unchanged key costs nothing.
 */
object AchItemsPlan {
    const val STATE = "ach:items"
    const val MAX_FAILURES = 3
    /** Icon backfill by re-fetching (PSN, Xbox): at most this many games per run, after everything else, so it uses spare slots only; its backlog books catch-up runs ([iconUnfilled]). */
    const val ICON_REFETCH_MAX = 4
    /** Steam icon schema requests per run (one request per game, no player data). */
    const val ICON_SCHEMA_MAX = 5
    val RECHECK_AFTER: Duration = Duration.ofHours(3)
    val RETRY_AFTER: Duration = Duration.ofHours(1)

    private fun entries(state: JSONObject?): JSONObject? = state?.optJSONObject("k")

    fun plan(cands: List<ItemCand>, state: JSONObject?, source: String, now: Instant, max: Int, iconMax: Int = ICON_REFETCH_MAX): List<ItemCand> {
        val k = entries(state)
        val iconFill = ArrayList<ItemCand>(); val dirty = ArrayList<ItemCand>(); val recheck = ArrayList<ItemCand>(); val retry = ArrayList<ItemCand>(); val fill = ArrayList<ItemCand>()
        for (c in cands) {
            if (c.source != source || (c.total == 0 && c.earned == 0)) continue
            val e = k?.optJSONObject(c.key)
            if (e == null) { fill.add(c); continue }
            val age = now.epochSecond - e.optLong("t", 0L)
            val playedSince = c.lastPlayed != null && c.lastPlayed > e.optString("lp", "")
            when {
                // a title that gained trophy sets since its items were fetched (state `ns`, absent = 1) needs them all
                e.optString("s") != "err" && c.setCount > e.optInt("ns", 1) && !(playedSince || c.earned != e.optInt("e", -1)) -> fill.add(c)
                playedSince || c.earned != e.optInt("e", -1) -> dirty.add(c)
                e.optInt("r", 0) == 1 && age >= RECHECK_AFTER.seconds -> recheck.add(c)
                e.optString("s") == "err" && e.optInt("f", 0) < MAX_FAILURES && age >= RETRY_AFTER.seconds -> retry.add(c)
                // fetched before icons were stored: one more fetch brings them (PSN and Xbox answers carry them; Steam has its own schema request, see [iconPlan])
                e.optString("s") == "ok" && e.optInt("ic", 0) != 1 && c.source != "steam" -> iconFill.add(c)
            }
        }
        val newest = compareByDescending<ItemCand> { it.lastPlayed ?: "" }.thenBy { it.id }
        return (dirty.sortedWith(newest) + recheck.sortedWith(newest) + retry.sortedWith(newest) + fill.sortedWith(newest) + iconFill.sortedWith(newest).take(iconMax)).take(max)
    }

    /**
     * How many of [source]'s games have never had their items fetched (the first fill; re-checks and retries don't count). The job books a catch-up run
     * while this is above zero, so the first fill doesn't wait for the hourly runs.
     */
    fun unfilled(cands: List<ItemCand>, state: JSONObject?, source: String): Int {
        val k = entries(state)
        return cands.count { c ->
            c.source == source && !(c.total == 0 && c.earned == 0) &&
                k?.optJSONObject(c.key).let { e -> e == null || (e.optString("s") != "err" && c.setCount > e.optInt("ns", 1)) }
        }
    }

    /**
     * Candidates of [source] whose items are stored but whose icons are not handled yet (`ic`): the icon backfill's backlog, which also books catch-up runs
     * until it is done. Counted from [cands] (games a run can still reach), so a stale state key never keeps the catch-up runs going.
     */
    fun iconUnfilled(cands: List<ItemCand>, state: JSONObject?, source: String): Int {
        val k = entries(state) ?: return 0
        return cands.count { c -> c.source == source && k.optJSONObject(c.key)?.let { it.optString("s") == "ok" && it.optInt("ic", 0) != 1 } == true }
    }

    /** Games whose Steam rarity list is wanted: items fetched, a story candidate exists, the list not fetched yet. */
    fun rarityPlan(state: JSONObject?, source: String, max: Int): List<String> {
        val k = entries(state) ?: return emptyList()
        return k.keys().asSequence().filter { it.startsWith("$source:") }.filter { key ->
            k.optJSONObject(key)?.let { it.optString("s") == "ok" && it.optInt("c", 0) == 1 && it.optInt("p", 0) != 1 } == true
        }.map { it.substringAfter(':') }.sorted().take(max).toList()
    }

    /** Steam games whose items are stored but whose icons were not asked for yet (the schema request), at most [max], by key order. */
    fun iconPlan(state: JSONObject?, source: String, max: Int): List<String> {
        val k = entries(state) ?: return emptyList()
        return k.keys().asSequence().filter { it.startsWith("$source:") }.filter { key ->
            k.optJSONObject(key)?.let { it.optString("s") == "ok" && it.optInt("ic", 0) != 1 } == true
        }.map { it.substringAfter(':') }.sorted().take(max).toList()
    }

    /** A copy of [state] with the icons of [source] [id] marked as handled (asked once; a game whose schema has none is not asked again). */
    fun markIcons(state: JSONObject?, source: String, id: String): JSONObject {
        val next = JSONObject(state?.toString() ?: "{}")
        val k = next.optJSONObject("k") ?: JSONObject().also { next.put("k", it) }
        k.optJSONObject("$source:$id")?.put("ic", 1)
        return next
    }

    /** A copy of [state] with [r] recorded. */
    fun record(state: JSONObject?, r: ItemResult, now: Instant): JSONObject {
        val next = JSONObject(state?.toString() ?: "{}")
        val k = next.optJSONObject("k") ?: JSONObject().also { next.put("k", it) }
        val c = r.cand
        val old = k.optJSONObject(c.key)
        val recent = c.lastPlayed != null && c.lastPlayed >= now.atZone(ZoneOffset.UTC).toLocalDate().minusDays(1).toString()
        val e = JSONObject().put("s", r.status).put("e", c.earned).put("lp", c.lastPlayed ?: "").put("t", now.epochSecond)
        if (c.setCount > 1 && r.status != "err") e.put("ns", c.setCount)   // sets whose items were fetched
        if (r.status == "err") {
            e.put("f", (old?.optInt("f", 0) ?: 0) + 1)
            old?.let { o -> if (o.has("c")) e.put("c", o.optInt("c")); if (o.has("p")) e.put("p", o.optInt("p")); if (o.has("ic")) e.put("ic", o.optInt("ic")) }
        } else {
            if (recent) e.put("r", 1)
            if (r.storyCandidate) e.put("c", 1)
            if (old?.optInt("p", 0) == 1) e.put("p", 1)
            // PSN and Xbox answers carry the icons; Steam's come from the schema request (iconPlan), once
            if (c.source != "steam" || old?.optInt("ic", 0) == 1) e.put("ic", 1)
        }
        k.put(c.key, e)
        return next
    }

    fun markRarity(state: JSONObject?, source: String, id: String): JSONObject {
        val next = JSONObject(state?.toString() ?: "{}")
        val k = next.optJSONObject("k") ?: JSONObject().also { next.put("k", it) }
        k.optJSONObject("$source:$id")?.put("p", 1)
        return next
    }
}

/** Steam: items from the same `GetPlayerAchievements` answer the achievement summary uses (with `l=english`), and the global rarity list. */
object SteamItems {
    /** `ISteamUserStats/GetGlobalAchievementPercentagesForApp/v2` (no key): `{"achievementpercentages":{"achievements":[{"name":"ACH_X","percent":12.3}]}}` (percent may be a string). */
    fun parsePercentages(body: String): Map<String, Double> {
        val arr = try { JSONObject(body).optJSONObject("achievementpercentages")?.optJSONArray("achievements") } catch (e: org.json.JSONException) { null } ?: return emptyMap()
        val out = LinkedHashMap<String, Double>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val n = a.optString("name", "").ifEmpty { continue }
            AchItems.percent(a.opt("percent"))?.let { out[n] = it }
        }
        return out
    }

    /** One achievement's icons from the schema: the addresses to store (null when absent or not an allowed host). */
    class SchemaIcon(val icon: String?, val locked: String?)

    /**
     * `ISteamUserStats/GetSchemaForGame/v2` (needs the key): `{"game":{"availableGameStats":{"achievements":[{"name":"ACH_X","icon":"https://…/<hash>.jpg","icongray":"…"}]}}}`.
     * The icon fields are full URLs on one of Steam's CDN hosts, or only a hash; both come out as addresses on the allowed host ([ArtUrls.icon]).
     */
    fun parseSchema(body: String, appId: String): Map<String, SchemaIcon> {
        val arr = try { JSONObject(body).optJSONObject("game")?.optJSONObject("availableGameStats")?.optJSONArray("achievements") } catch (e: org.json.JSONException) { null } ?: return emptyMap()
        val out = LinkedHashMap<String, SchemaIcon>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val n = a.optString("name", "").ifEmpty { continue }
            val ic = ArtUrls.icon(a.optString("icon", ""), appId); val gr = ArtUrls.icon(a.optString("icongray", ""), appId)
            if (ic != null || gr != null) out[n] = SchemaIcon(ic, gr)
        }
        return out
    }

    fun schemaUrl(key: String, appId: String) =
        "https://api.steampowered.com/ISteamUserStats/GetSchemaForGame/v2/?key=${java.net.URLEncoder.encode(key, "UTF-8")}&appid=$appId&l=english&format=json"

    /** What the icon fetch got: appid -> (apiname -> icons). A game that answered with none is present with an empty map (not asked again). */
    class IconOutcome(val byApp: Map<String, Map<String, SchemaIcon>>, val requests: Int, val bytes: Long, val error: String? = null)

    /** The icons of [appIds] (one schema request each, counted in the shared Steam [limits]). */
    fun runIcons(http: Http, key: String, appIds: List<String>, limits: AchLimits, sleep: (Long) -> Unit = { Thread.sleep(it) }): IconOutcome {
        val out = LinkedHashMap<String, Map<String, SchemaIcon>>()
        var error: String? = null
        for (id in appIds) {
            if (!limits.allows()) break
            if (limits.requests > 0) sleep(GAP_MS)
            when (val r = http.request(HttpRequest(schemaUrl(key, id), timeoutMs = 8_000))) {
                is HttpResult.Ok -> { limits.spent(r.body.length); out[id] = parseSchema(r.body, id) }
                is HttpResult.Failure -> { limits.spent(r.body.length); if (r.status in 400..499) out[id] = emptyMap() }
                is HttpResult.RateLimited -> { limits.spent(0); error = "steam icons rate limited (429)"; break }
                is HttpResult.NetworkError -> { limits.spent(0); error = "steam icons network error (${r.what})"; break }
            }
        }
        return IconOutcome(out, limits.requests, limits.bytes, error)
    }

    fun percentagesUrl(appId: String) = "https://api.steampowered.com/ISteamUserStats/GetGlobalAchievementPercentagesForApp/v2/?gameid=$appId&format=json"

    const val GAP_MS = 250L

    /**
     * Fetches the player's achievements with names and descriptions for [picks] (Steam keys: the appid), within [limits] (shared with the summary fetch, so
     * Steam stays at its per-run request cap). A game that answers "no stats" is `none`; a private profile or a rate limit ends the run.
     */
    fun run(
        http: Http, key: String, steamId: String, picks: List<ItemCand>, limits: AchLimits, now: Instant,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): ItemsOutcome {
        val items = ArrayList<AchItem>(); val results = ArrayList<ItemResult>(); val notes = ArrayList<String>()
        var error: String? = null
        for (c in picks) {
            if (!limits.allows()) { notes.add("budget reached"); break }
            val appId = c.id.toLongOrNull() ?: continue
            if (limits.requests > 0) sleep(GAP_MS)
            val res = http.request(HttpRequest(SteamAch.playerUrl(key, steamId, appId), timeoutMs = 8_000))
            val reply = when (res) {
                is HttpResult.Ok -> { limits.spent(res.body.length); SteamAch.parse(res.status, res.body, c.id, now.iso()) }
                is HttpResult.Failure -> { limits.spent(res.body.length); SteamAch.parse(res.status, res.body, c.id, now.iso()) }
                is HttpResult.RateLimited -> { limits.spent(0); error = "steam items rate limited (429)"; break }
                is HttpResult.NetworkError -> { limits.spent(0); error = "steam items network error (${res.what})"; break }
            }
            when (reply) {
                is SteamAch.Reply.Ok -> { items.addAll(reply.items); results.add(ItemResult(c, "ok", Story.hasCandidate(reply.items))) }
                SteamAch.Reply.NoStats -> results.add(ItemResult(c, "none"))
                SteamAch.Reply.Private -> { error = "steam items: profile game details are private"; break }
                is SteamAch.Reply.Failed -> { results.add(ItemResult(c, "err")); notes.add("HTTP ${reply.status} for one game") }
            }
        }
        return ItemsOutcome(items, results, limits.requests, limits.bytes, error, notes)
    }

    /** What the rarity fetch got: appid -> (apiname -> percent). A game that answered with nothing is present with an empty map (not asked again). */
    class RarityOutcome(val byApp: Map<String, Map<String, Double>>, val requests: Int, val bytes: Long, val error: String? = null)

    /** The global percentages for [appIds] (no key, one request each), within [limits]. */
    fun runRarity(http: Http, appIds: List<String>, limits: AchLimits, sleep: (Long) -> Unit = { Thread.sleep(it) }): RarityOutcome {
        val out = LinkedHashMap<String, Map<String, Double>>()
        var error: String? = null
        for (id in appIds) {
            if (!limits.allows()) break
            if (limits.requests > 0) sleep(GAP_MS)
            when (val r = http.request(HttpRequest(percentagesUrl(id), timeoutMs = 8_000))) {
                is HttpResult.Ok -> { limits.spent(r.body.length); out[id] = parsePercentages(r.body) }
                is HttpResult.Failure -> { limits.spent(r.body.length); if (r.status in 400..499) out[id] = emptyMap() }   // no such list: do not ask again
                is HttpResult.RateLimited -> { limits.spent(0); error = "steam rarity rate limited (429)"; break }
                is HttpResult.NetworkError -> { limits.spent(0); error = "steam rarity network error (${r.what})"; break }
            }
        }
        return RarityOutcome(out, limits.requests, limits.bytes, error)
    }
}
