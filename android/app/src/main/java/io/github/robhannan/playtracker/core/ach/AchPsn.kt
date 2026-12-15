package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.derive.Games
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.sources.PsnTitle
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/** Trophy counts by grade. `platinum` is 0 or 1. */
data class TrophyCounts(val bronze: Int, val silver: Int, val gold: Int, val platinum: Int) {
    val sum: Int get() = bronze + silver + gold + platinum
}

/** One trophy set of the account (`trophyTitles[]`). [platform] is "ps5", "ps4" or null (PS3 / Vita sets); [progress] is Sony's own 0-100 figure. */
data class TrophyTitle(
    val npCommunicationId: String, val npServiceName: String, val name: String?, val platform: String?, val progress: Int,
    val earned: TrophyCounts, val defined: TrophyCounts, val lastUpdated: String?,
) {
    /** What identifies this version of the data: unchanged means nothing to write. */
    val signature: String get() = "$lastUpdated|${earned.sum}|${defined.sum}"
}

class TrophyPage(val titles: List<TrophyTitle>, val nextOffset: Int?, val total: Int?)

/**
 * PlayStation trophies (unofficial API; endpoints and shapes from the community `psn-api` package, `src/trophy/user/`; no `android.*`).
 *
 *  - `GET https://m.np.playstation.com/api/trophy/v1/users/me/trophyTitles?limit&offset` -> `{trophyTitles:[{npServiceName:"trophy"|"trophy2",
 *    npCommunicationId, trophySetVersion, trophyTitleName, trophyTitleIconUrl, trophyTitlePlatform:"PS5"|"PS4"|"PS4,PSVITA"…, hasTrophyGroups,
 *    definedTrophies:{bronze,silver,gold,platinum}, progress:0-100, earnedTrophies:{…}, hiddenFlag, lastUpdatedDateTime}], totalItemCount, nextOffset?}`,
 *    **ordered by lastUpdatedDateTime descending** (the title with the newest trophy first), up to 800 a page. `lastUpdatedDateTime` is the time of
 *    the latest trophy earned, so it is the last unlock and no per-trophy request (`…/trophyGroups/all/trophies`) is needed.
 *  - `GET …/api/trophy/v1/users/me/titles/trophyTitles?npTitleIds=A,B,C,D,E` (at most 5) -> `{titles:[{npTitleId, trophyTitles:[<same shape>]}]}`: the link
 *    from a play-list titleId (PPSA…/CUSA…) to its trophy set, with the progress in the same answer. Only answers usefully for titles the account has played.
 *  Bearer token of the same sign-in as the play list (the access token PsnSource already holds). Requests at least 1.1 s apart.
 */
object PsnAch {
    const val SOURCE = "psn"
    const val STATE = "ach:psn"
    const val BASE = "https://m.np.playstation.com/api/trophy/v1/users/me"
    const val LIMIT = 100
    const val MAX_LIST_PAGES = 6
    const val BATCH = 5
    const val GAP_MS = 1100L

    /** The whole list again after this long (belt and braces: the incremental read relies on Sony's ordering by last update). */
    val FULL_EVERY: Duration = Duration.ofDays(7)
    /** After Sony refuses the trophy endpoints (401/403), leave them alone this long. */
    val BACKOFF: Duration = Duration.ofHours(12)
    /** After the first seeding, only titles played within this long are looked up (a few 3-hourly scans, so a run that failed gets another go). */
    val RECENT: Duration = Duration.ofHours(24)

    // ---- parsing ----

    fun platformOf(s: String?): String? {
        val u = s?.uppercase().orEmpty()
        return when { "PS5" in u -> "ps5"; "PS4" in u -> "ps4"; else -> null }
    }

    private fun counts(o: JSONObject?) = TrophyCounts(
        o?.optInt("bronze", 0)?.coerceAtLeast(0) ?: 0, o?.optInt("silver", 0)?.coerceAtLeast(0) ?: 0,
        o?.optInt("gold", 0)?.coerceAtLeast(0) ?: 0, o?.optInt("platinum", 0)?.coerceIn(0, 1) ?: 0,
    )

    private fun parseTitle(o: JSONObject): TrophyTitle? {
        val np = o.optString("npCommunicationId", "").ifEmpty { return null }
        val defined = counts(o.optJSONObject("definedTrophies"))
        if (defined.sum == 0) return null
        val lu = o.optString("lastUpdatedDateTime", "").ifEmpty { null }?.let { try { Instant.parse(it).iso() } catch (e: DateTimeParseException) { null } }
        return TrophyTitle(
            np, o.optString("npServiceName", "").ifEmpty { "trophy" }, o.optString("trophyTitleName", "").ifEmpty { null }, platformOf(o.optString("trophyTitlePlatform", "")),
            o.optInt("progress", 0).coerceIn(0, 100), counts(o.optJSONObject("earnedTrophies")), defined, lu,
        )
    }

    /** `trophyTitles` of the list. Sets with no defined trophies are skipped. */
    fun parsePage(body: String): TrophyPage {
        val root = try { JSONObject(body) } catch (e: JSONException) { throw IllegalArgumentException("not JSON") }
        val arr = root.optJSONArray("trophyTitles") ?: throw IllegalArgumentException("no trophyTitles array")
        val out = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseTitle) }
        return TrophyPage(out, if (root.has("nextOffset")) root.optInt("nextOffset") else null, if (root.has("totalItemCount")) root.optInt("totalItemCount") else null)
    }

    /** `titles[]` of the mapping call: npTitleId -> its trophy sets (empty when none). */
    fun parseMapping(body: String): Map<String, List<TrophyTitle>> {
        val root = try { JSONObject(body) } catch (e: JSONException) { throw IllegalArgumentException("not JSON") }
        val arr = root.optJSONArray("titles") ?: throw IllegalArgumentException("no titles array")
        val out = LinkedHashMap<String, List<TrophyTitle>>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val id = t.optString("npTitleId", "").ifEmpty { continue }
            val sets = t.optJSONArray("trophyTitles")
            out[id] = if (sets == null) emptyList() else (0 until sets.length()).mapNotNull { sets.optJSONObject(it)?.let(::parseTitle) }
        }
        return out
    }

    // ---- mapping by name ----

    /** The comparison key of a name: [Games.normalise] (marks, accents, edition and platform suffixes) with a trailing "trophies" / "trophy set" dropped. */
    fun nameKey(name: String?): String? =
        Games.normalise(name)?.removeSuffix(" trophy set")?.removeSuffix(" trophies")?.trim()?.ifEmpty { null }

    /** The one trophy set of the same platform with the same name key; null when there is none or more than one (never guess). */
    fun matchByName(title: PsnTitle, sets: Collection<TrophyTitle>): TrophyTitle? {
        val k = nameKey(title.name) ?: return null
        return sets.filter { it.platform == title.platform && nameKey(it.name) == k }.singleOrNull()
    }

    fun toRow(titleId: String, platform: String, t: TrophyTitle, now: Instant): AchRow {
        val d = JSONObject().put("pct", t.progress).put("np", t.npCommunicationId).put("plat", platform)
            .put("b", t.earned.bronze).put("s", t.earned.silver).put("g", t.earned.gold).put("p", t.earned.platinum)
            .put("db", t.defined.bronze).put("ds", t.defined.silver).put("dg", t.defined.gold).put("dp", t.defined.platinum)
        val earned = t.earned.sum
        val total = t.defined.sum
        return AchRow(SOURCE, titleId, earned, total, null, null, t.progress >= 100 || earned >= total, if (earned > 0) t.lastUpdated else null, d, now.iso())
    }

    // ---- requests ----

    sealed class Reply<out T> {
        class Ok<T>(val value: T, val bytes: Int) : Reply<T>()
        object NotFound : Reply<Nothing>()
        /** Stop the run. [rejected]: Sony refused the token or scope (401/403), so back off. */
        class Stop(val why: String, val rejected: Boolean = false) : Reply<Nothing>()
    }

    interface Api {
        fun list(offset: Int, limit: Int): Reply<TrophyPage>
        fun mapping(ids: List<String>): Reply<Map<String, List<TrophyTitle>>>
    }

    /** The two GETs over [Http]. [sleep] spaces them by [GAP_MS] (every call after the first of the run). */
    class HttpApi(private val http: Http, private val access: String, private val sleep: (Long) -> Unit = { Thread.sleep(it) }) : Api {
        private var calls = 0

        private fun <T> get(path: String, parse: (String) -> T): Reply<T> {
            if (calls++ > 0) sleep(GAP_MS)
            val req = HttpRequest("$BASE$path", headers = mapOf("Authorization" to "Bearer $access", "Content-Type" to "application/json"), timeoutMs = 10_000)
            return when (val r = http.request(req)) {
                is HttpResult.Ok -> try { Reply.Ok(parse(r.body), r.body.length) } catch (e: IllegalArgumentException) { Reply.Stop("psn trophies response not understood") }
                is HttpResult.Failure -> when (r.status) {
                    404 -> Reply.NotFound
                    401, 403 -> Reply.Stop("psn trophies rejected (HTTP ${r.status})", rejected = true)
                    else -> Reply.Stop("psn trophies HTTP ${r.status}")
                }
                is HttpResult.RateLimited -> Reply.Stop("psn trophies rate limited (429)")
                is HttpResult.NetworkError -> Reply.Stop("psn trophies network error (${r.what})")
            }
        }

        override fun list(offset: Int, limit: Int) = get("/trophyTitles?limit=$limit&offset=$offset", ::parsePage)

        override fun mapping(ids: List<String>) =
            get("/titles/trophyTitles?npTitleIds=" + ids.joinToString(",") { URLEncoder.encode(it, "UTF-8") }, ::parseMapping)
    }

    // ---- the run ----

    private fun ts(s: String?): Instant? = if (s.isNullOrEmpty()) null else try { Instant.parse(s) } catch (e: DateTimeParseException) { null }

    /**
     * One trophy pass after a PSN titles fetch ([titles] is that run's play list). State (`source_state` row [STATE]):
     * `{"seeded": bool, "off": n?, "seen": iso, "full_at": iso, "backoff_until": iso?, "tm": {"<titleId>": {"c": npCommunicationId}}, "none": {"<titleId>": epoch},
     * "solo": ["<titleId>"], "lu": {"<npCommunicationId>": signature}}`.
     *
     *  1. The list: page 0, then more pages only while the page still holds sets updated after `seen` (the list is newest-first); the whole list for the
     *     seeding (until `seeded`) and once a week ([FULL_EVERY]). Up to [MAX_LIST_PAGES] pages a run; a seeding that did not finish resumes at `off`.
     *  2. Rows for every mapped title whose set changed (signature) among the sets read. No per-trophy detail: `lastUpdatedDateTime` is the last unlock.
     *  3. Mapping new titles: not yet in `tm`; by unique same-platform name among the sets read, then by the npTitleIds call (5 a request, one at a time after
     *     a 404 on a batch; a title with no trophy set is remembered in `none` until it is played again). Before `seeded` every unmapped title is a
     *     candidate, most recently played first, as many as the budget allows over several runs; afterwards only titles played within [RECENT].
     */
    fun run(api: Api, titles: List<PsnTitle>, state: JSONObject?, now: Instant, limits: AchLimits): AchOutcome {
        val st = JSONObject(state?.toString() ?: "{}")
        ts(st.optString("backoff_until", ""))?.let { if (it.isAfter(now)) return AchOutcome(emptyList(), st, 0, 0, null, listOf("trophies backing off after a refusal")) }
        st.remove("backoff_until")
        val tm = st.optJSONObject("tm") ?: JSONObject().also { st.put("tm", it) }
        val none = st.optJSONObject("none") ?: JSONObject().also { st.put("none", it) }
        val lu = st.optJSONObject("lu") ?: JSONObject().also { st.put("lu", it) }
        val solo = HashSet<String>().also { s -> st.optJSONArray("solo")?.let { a -> for (i in 0 until a.length()) s.add(a.optString(i)) } }
        val seeded = st.optBoolean("seeded", false)
        val seen = ts(st.optString("seen", ""))
        val fullDue = !seeded || ts(st.optString("full_at", ""))?.let { Duration.between(it, now) >= FULL_EVERY } != false
        val byId = titles.associateBy { it.titleId }

        val rows = LinkedHashMap<String, AchRow>()
        val notes = ArrayList<String>()
        var error: String? = null

        // 1. the list
        val sets = LinkedHashMap<String, TrophyTitle>()
        var offset = if (!seeded && fullDue) st.optInt("off", 0) else 0
        var complete = false
        var pages = 0
        while (!complete && pages < MAX_LIST_PAGES && limits.allows()) {
            when (val r = api.list(offset, LIMIT)) {
                is Reply.Ok -> {
                    limits.spent(r.bytes); pages++
                    r.value.titles.forEach { sets[it.npCommunicationId] = it }
                    val n = r.value.titles.size
                    val next = r.value.nextOffset?.takeIf { it > offset } ?: if (n > 0 && r.value.total != null && offset + n < r.value.total) offset + n else null
                    val oldest = ts(r.value.titles.lastOrNull()?.lastUpdated)
                    when {
                        next == null || n == 0 -> complete = true
                        !fullDue && seen != null && oldest != null && !oldest.isAfter(seen) -> complete = true
                        else -> offset = next
                    }
                }
                is Reply.NotFound -> { limits.spent(0); error = "psn trophy list not found"; break }
                is Reply.Stop -> { limits.spent(0); error = r.why; if (r.rejected) st.put("backoff_until", now.plus(BACKOFF).iso()); break }
            }
        }
        if (!complete && error == null && pages >= MAX_LIST_PAGES) notes.add("list page cap; continues next run")
        if (!seeded && fullDue) { if (complete) st.remove("off") else if (error == null) st.put("off", offset) }
        if (complete) {
            sets.values.mapNotNull { ts(it.lastUpdated) }.maxOrNull()?.let { m -> if (seen == null || m.isAfter(seen)) st.put("seen", m.iso()) }
            if (fullDue) st.put("full_at", now.iso())
        }

        // 2. rows for mapped titles whose set moved
        val rev = HashMap<String, MutableList<String>>()
        for (k in tm.keys()) tm.optJSONObject(k)?.optString("c")?.let { rev.getOrPut(it) { ArrayList() }.add(k) }
        fun write(titleId: String, t: TrophyTitle) {
            val plat = byId[titleId]?.platform ?: t.platform ?: return
            rows[titleId] = toRow(titleId, plat, t, now)
        }
        for (t in sets.values) {
            if (lu.optString(t.npCommunicationId) == t.signature) continue
            val ids = rev[t.npCommunicationId] ?: continue
            ids.forEach { write(it, t) }
            lu.put(t.npCommunicationId, t.signature)
        }

        // 3. mapping new titles
        fun played(t: PsnTitle) = ts(t.lastPlayed)
        val mappedIds = tm.keys().asSequence().toSet()
        var cands = titles.filter { t ->
            t.titleId !in mappedIds && (!none.has(t.titleId) || (played(t)?.epochSecond ?: 0L) > none.optLong(t.titleId))
        }
        if (seeded) cands = cands.filter { t -> played(t)?.let { Duration.between(it, now) <= RECENT } == true }
        cands = cands.sortedWith(compareByDescending<PsnTitle> { played(it) ?: Instant.EPOCH }.thenBy { it.titleId })
        fun map(t: PsnTitle, set: TrophyTitle) {
            tm.put(t.titleId, JSONObject().put("c", set.npCommunicationId))
            lu.put(set.npCommunicationId, set.signature)
            rows[t.titleId] = toRow(t.titleId, t.platform, set, now)
        }
        val left = ArrayList<PsnTitle>()
        for (t in cands) {
            val m = matchByName(t, sets.values)
            if (m != null) map(t, m) else left.add(t)
        }
        // the npTitleIds call: batches of 5, titles that failed in a batch one at a time
        val refused = st.has("backoff_until")
        val todo = if (refused) emptyList() else left      // Sony just refused the token: no more requests this run
        val queue = ArrayDeque(todo.filter { it.titleId !in solo }.chunked(BATCH) + todo.filter { it.titleId in solo }.map { listOf(it) })
        var stoppedEarly = false
        while (queue.isNotEmpty()) {
            if (!limits.allows()) { stoppedEarly = true; break }
            val batch = queue.removeFirst()
            when (val r = api.mapping(batch.map { it.titleId })) {
                is Reply.Ok -> {
                    limits.spent(r.bytes)
                    for (t in batch) {
                        val own = r.value[t.titleId].orEmpty()
                        val set = own.firstOrNull { it.platform == t.platform } ?: own.firstOrNull() ?: matchByName(t, sets.values)
                        if (set != null) map(t, set) else none.put(t.titleId, now.epochSecond)
                    }
                }
                is Reply.NotFound -> {
                    limits.spent(0)
                    if (batch.size > 1) {
                        batch.forEach { solo.add(it.titleId) }
                        queue.addAll(batch.map { listOf(it) })
                    } else none.put(batch[0].titleId, now.epochSecond)
                }
                is Reply.Stop -> { limits.spent(0); error = error ?: r.why; if (r.rejected) st.put("backoff_until", now.plus(BACKOFF).iso()); stoppedEarly = true; break }
            }
        }
        if (stoppedEarly && error == null) notes.add("mapping continues next run (${queue.size} batches left)")

        // seeded once the whole list was read and every title has been looked at
        if (!seeded && complete && error == null && !stoppedEarly && queue.isEmpty()) st.put("seeded", true)
        st.put("solo", org.json.JSONArray(solo.filter { !tm.has(it) && !none.has(it) }))
        return AchOutcome(rows.values.toList(), st, limits.requests, limits.bytes, error, notes)
    }
}
