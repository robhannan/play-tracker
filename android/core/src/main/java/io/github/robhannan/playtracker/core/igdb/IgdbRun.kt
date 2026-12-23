// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.igdb

import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Secrets
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.SgdbPlanner
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.KeyRef
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/** The stored match for a game's key (`igdb_game`), as the planner sees it. A user row with no [igdbId] and a [name] is a slug pin waiting for its lookup. */
data class IgdbMatchRow(val status: ArtStatus, val igdbId: Long?, val name: String?, val tries: Int = 0, val nextTry: String? = null, val how: String? = null) {
    val byUser: Boolean get() = how == "user"
}

/**
 * One merged game as the IGDB phase sees it. [key] is the key the row is stored under (the match row's key if there is one, else the best key). The external ids
 * are what IGDB can map from: [steamAppId], [psnConceptId] (from the PSN totals), [xboxTitleId] (a 360 title's id; others are not mapped). [platforms] are our
 * platform ids for the tie rules, [year] our release year if ever known (none today), [lastPlayed] a local date or null, [metaFetchedAt] when the matched id's
 * `igdb_meta` row was fetched (null = none).
 */
data class IgdbGameIn(
    val key: KeyRef, val name: String, val steamAppId: String?, val psnConceptId: Long?, val xboxTitleId: Long?, val platforms: Set<String>,
    val lastPlayed: String?, val match: IgdbMatchRow?, val metaFetchedAt: String?, val year: Int? = null,
)

/**
 * The work, by kind and in priority order. [pinnedDetails]: ids the user pinned whose details are due, first of all. [slugs]: slug pins to turn into ids.
 * [steam] / [psn] / [xbox]: unresolved games with that external id (one request per [IgdbPlanner.EXT_BATCH]). [search]: every unresolved game in the order searches should
 * go (the run skips the ones an external id resolved). [details]: matched ids whose details are missing or older than [IgdbPlanner.META_REFRESH].
 */
class IgdbPlan(
    val pinnedDetails: List<Long>, val pinned: Map<Long, List<IgdbGameIn>>, val slugs: List<IgdbGameIn>,
    val steam: List<IgdbGameIn>, val psn: List<IgdbGameIn>, val xbox: List<IgdbGameIn>, val search: List<IgdbGameIn>, val details: List<Long>,
) {
    val isEmpty: Boolean get() = pinnedDetails.isEmpty() && slugs.isEmpty() && search.isEmpty() && details.isEmpty() && steam.isEmpty() && psn.isEmpty() && xbox.isEmpty()
}

object IgdbPlanner {
    val NONE_RETRY: Duration = Duration.ofDays(30)
    val META_REFRESH: Duration = Duration.ofDays(180)
    /** Start Playing picks not yet out (or with no date) are asked about weekly, so a delay or a new date shows up on the shelf. */
    val UPCOMING_REFRESH: Duration = Duration.ofDays(7)
    const val EXT_BATCH = 40

    private fun parse(t: String?): Instant? = t?.let { try { Instant.parse(it) } catch (e: DateTimeParseException) { null } }
    private fun waitOver(next: String?, now: Instant): Boolean = parse(next)?.let { !it.isAfter(now) } ?: true

    /** Whether the stored details of a matched game are missing or older than [META_REFRESH]. */
    fun metaDue(fetchedAt: String?, now: Instant, every: Duration = META_REFRESH): Boolean = parse(fetchedAt)?.let { !it.plus(every).isAfter(now) } ?: true

    /**
     * Pinned games first, then the most recently played (a game never played, an import with no days, comes last); ties by key. A game needs resolving when it has
     * no match, or a "none"/"failed" one whose wait is over; one the user pinned is never matched again (a slug pin is looked up once, a failed pin waits for the user).
     */
    fun plan(games: List<IgdbGameIn>, now: Instant, savedFetchedAt: Map<Long, String?> = emptyMap(), savedUpcoming: Set<Long> = emptySet()): IgdbPlan {
        val ordered = games.sortedWith(
            compareBy<IgdbGameIn> { if (it.match?.byUser == true && it.match.status == ArtStatus.OK) 0 else 1 }
                .thenByDescending { it.lastPlayed ?: "" }.thenBy { it.key.source }.thenBy { it.key.sourceGameId },
        )
        val slugs = ArrayList<IgdbGameIn>(); val search = ArrayList<IgdbGameIn>()
        val steam = ArrayList<IgdbGameIn>(); val psn = ArrayList<IgdbGameIn>(); val xbox = ArrayList<IgdbGameIn>()
        val pinnedIds = LinkedHashMap<Long, MutableList<IgdbGameIn>>()
        val details = LinkedHashSet<Long>()
        // Start Playing already has exact IGDB ids. Fetch only metadata, sharing the normal cache and limits.
        for ((id, fetchedAt) in savedFetchedAt) if (metaDue(fetchedAt, now, if (id in savedUpcoming) UPCOMING_REFRESH else META_REFRESH)) details.add(id)
        for (g in ordered) {
            val m = g.match
            if (m != null && m.status == ArtStatus.OK && m.igdbId != null) {
                if (m.byUser) pinnedIds.getOrPut(m.igdbId) { ArrayList() }.add(g)
                if (metaDue(g.metaFetchedAt, now)) details.add(m.igdbId)
                continue
            }
            if (m != null && m.byUser) {
                if (m.status == ArtStatus.OK && m.igdbId == null && !m.name.isNullOrEmpty() && IgdbId.validSlug(m.name) && m.tries == 0) slugs.add(g)
                continue
            }
            if (m != null && !waitOver(m.nextTry, now)) continue
            search.add(g)
            if (g.steamAppId != null) steam.add(g)
            if (g.psnConceptId != null) psn.add(g)
            if (g.xboxTitleId != null) xbox.add(g)
        }
        val pinnedDue = pinnedIds.keys.filter { it in details }
        return IgdbPlan(pinnedDue, pinnedIds, slugs, steam, psn, xbox, search, details.filter { it !in pinnedDue })
    }
}

/** One run's caps: requests, response bytes (decompressed, an upper bound of what crossed the wire), time. */
class IgdbLimits(val maxRequests: Int = 30, val maxBytes: Long = 300_000, val maxMs: Long = 20_000, private val clock: () -> Long = { System.currentTimeMillis() }) {
    private val started = clock()
    var requests = 0; private set
    var bytes = 0L; private set
    fun allows(): Boolean = requests < maxRequests && bytes < maxBytes && clock() - started < maxMs
    /** Room for [n] more requests (a details batch needs two). */
    fun room(n: Int): Boolean = allows() && requests + n <= maxRequests
    fun spent(responseBytes: Int) { requests++; bytes += responseBytes }

    companion object {
        /** The run's byte cap when the job has already received [rxSoFar] bytes: what is left under 0.95 MB of the whole run, at most 300 KB. */
        fun bytesFor(rxSoFar: Long, runCap: Long = 950_000, own: Long = 300_000): Long = minOf(own, maxOf(0L, runCap - maxOf(0L, rxSoFar)))
    }
}

/** What to store after a run. [Meta.json] is the trimmed JSON (`{}` when IGDB has no such game); [genres] and [released] feed the Games list without parsing it. */
sealed class IgdbWrite {
    data class Match(val key: KeyRef, val status: ArtStatus, val igdbId: Long?, val name: String?, val how: String, val tries: Int, val nextTry: String?, val at: String) : IgdbWrite()
    data class Meta(val igdbId: Long, val json: String, val genres: String?, val released: String?, val at: String, val coverId: String? = null) : IgdbWrite()
}

/** [error] is a safe message (no key, no token, no URL) or null; [blockUntil] asks the job to stay away until then (keys rejected, rate limit). */
class IgdbOutcome(val writes: List<IgdbWrite>, val requests: Int, val bytes: Long, val error: String?, val blockUntil: String?, val notes: List<String>) {
    val matched: Int get() = writes.count { it is IgdbWrite.Match && it.status == ArtStatus.OK }
    val details: Int get() = writes.count { it is IgdbWrite.Meta && it.json != "{}" }
}

/** The client id and secret (the Keystore secrets `igdb.clientid` and `igdb.secret`). */
class IgdbCreds(val clientId: String, private val secret: String) {
    internal fun body(): ByteArray = IgdbApi.tokenBody(clientId, secret)
    override fun toString() = "IgdbCreds(...)"
}

object IgdbRun {
    const val KEYS_REJECTED = "igdb keys rejected"
    const val GAP_MS = 300L
    const val BATCH = 25
    const val SEARCH_STEP = 10
    const val TOKEN = "igdb.token"
    const val TOKEN_EXPIRES = "igdb.token.expires"
    val KEY_BLOCK: Duration = Duration.ofHours(12)
    val LIMIT_BLOCK_MIN: Duration = Duration.ofMinutes(15)

    /** The stored token is renewed a day before it expires (it lasts about 60 days). */
    val TOKEN_MARGIN: Duration = Duration.ofDays(1)

    private sealed class Reply {
        class Body(val text: String) : Reply()
        object NotFound : Reply()
        class Server(val status: Int) : Reply()
        class Bad(val status: Int) : Reply()
        object Unauthorized : Reply()
        class Limited(val retrySeconds: Long?) : Reply()
        class Net(val what: String) : Reply()
    }

    private class Stop(val error: String, val blockUntil: String?) : Exception()

    /** The stored token if it is still good for a day. */
    fun storedToken(secrets: Secrets, now: Instant): String? {
        val t = secrets.get(TOKEN)?.takeIf { it.isNotBlank() } ?: return null
        val exp = secrets.get(TOKEN_EXPIRES)?.trim()?.toLongOrNull() ?: return null
        return if (Instant.ofEpochSecond(exp).minus(TOKEN_MARGIN).isAfter(now)) t else null
    }

    /** `{"access_token", "expires_in", "token_type": "bearer"}` -> the token and when it ends; null when it is not that. */
    fun parseToken(body: String, now: Instant): Pair<String, Instant>? = try {
        val o = org.json.JSONObject(body)
        val t = (o.opt("access_token") as? String)?.takeIf { it.isNotBlank() && it.none(Char::isWhitespace) }
        val n = (o.opt("expires_in") as? Number)?.toLong()?.takeIf { it > 0 }
        val type = o.optString("token_type", "bearer")
        if (t == null || n == null || !type.equals("bearer", ignoreCase = true)) null else t to now.plusSeconds(n)
    } catch (e: org.json.JSONException) { null }

    private class Client(
        private val http: Http, private val secrets: Secrets, private val creds: IgdbCreds,
        private val now: Instant, private val limits: IgdbLimits,
    ) {
        private var token: String? = null
        private var renewed = false
        private var serverErrors = 0

        private fun stopFor(r: Reply): Stop? = when (r) {
            is Reply.Limited -> Stop("igdb rate limited (429)", now.plus(maxOf(LIMIT_BLOCK_MIN, Duration.ofSeconds(r.retrySeconds ?: 0L))).toString())
            is Reply.Net -> Stop("igdb network error (${r.what})", null)
            is Reply.Server -> { serverErrors++; if (serverErrors >= 2) Stop("igdb server error (HTTP ${r.status})", null) else null }
            else -> null
        }

        private fun send(req: HttpRequest): Reply = when (val res = http.request(req)) {
            is HttpResult.Ok -> { limits.spent(res.body.length); serverErrors = 0; Reply.Body(res.body) }
            is HttpResult.RateLimited -> { limits.spent(0); Reply.Limited(res.retryAfterSeconds) }
            is HttpResult.NetworkError -> { limits.spent(0); Reply.Net(res.what) }
            is HttpResult.Failure -> { limits.spent(res.body.length); when {
                res.status == 401 -> Reply.Unauthorized
                res.status == 404 -> Reply.NotFound
                res.status >= 500 -> Reply.Server(res.status)
                else -> Reply.Bad(res.status)
            } }
        }

        /** Asks Twitch for a token and stores it. A refused request (400/401/403: bad client id or secret) ends the run. */
        private fun fetchToken(): String {
            val r = when (val res = http.request(HttpRequest(
                IgdbApi.TOKEN_URL, method = "POST", headers = mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"),
                body = creds.body(), timeoutMs = 8_000,
            ))) {
                is HttpResult.Ok -> { limits.spent(res.body.length); Reply.Body(res.body) }
                is HttpResult.RateLimited -> { limits.spent(0); Reply.Limited(res.retryAfterSeconds) }
                is HttpResult.NetworkError -> { limits.spent(0); Reply.Net(res.what) }
                is HttpResult.Failure -> { limits.spent(res.body.length); if (res.status in listOf(400, 401, 403)) Reply.Unauthorized else if (res.status >= 500) Reply.Server(res.status) else Reply.Bad(res.status) }
            }
            if (r is Reply.Unauthorized) throw Stop(KEYS_REJECTED, now.plus(KEY_BLOCK).toString())
            stopFor(r)?.let { throw it }
            val parsed = (r as? Reply.Body)?.let { parseToken(it.text, now) } ?: throw Stop("igdb token request failed", null)
            runCatching { secrets.put(TOKEN, parsed.first); secrets.put(TOKEN_EXPIRES, parsed.second.epochSecond.toString()) }
            return parsed.first
        }

        fun api(endpoint: String, query: String): Reply {
            if (token == null) token = storedToken(secrets, now) ?: fetchToken().also { renewed = true }
            fun go() = send(HttpRequest(
                IgdbApi.endpoint(endpoint), method = "POST",
                headers = mapOf("Client-ID" to creds.clientId, "Authorization" to "Bearer $token", "Accept" to "application/json", "Content-Type" to "text/plain"),
                body = query.toByteArray(Charsets.UTF_8), minSpacingMs = GAP_MS, timeoutMs = 8_000,
            ))
            var r = go()
            if (r is Reply.Unauthorized) {
                if (renewed) throw Stop(KEYS_REJECTED, now.plus(KEY_BLOCK).toString())   // a token made this run was refused: the keys are the problem
                renewed = true
                token = fetchToken()
                r = go()
                if (r is Reply.Unauthorized) throw Stop(KEYS_REJECTED, now.plus(KEY_BLOCK).toString())
            }
            stopFor(r)?.let { throw it }
            return r
        }
    }

    data class SearchResult<T>(val games: T?, val blockUntil: String? = null)

    /** One explicit report search. No library matching, metadata fetch or derived writes. */
    fun search(http: Http, secrets: Secrets, creds: IgdbCreds, title: String, now: Instant) =
        search(http, secrets, creds, title, now, false, IgdbParse::search)

    fun <T> search(http: Http, secrets: Secrets, creds: IgdbCreds, title: String, now: Instant,
        details: Boolean, parse: (String) -> List<T>?): SearchResult<List<T>> {
        val result = ask(http, secrets, creds, now, "games", IgdbApi.search(title, covers = true, details = details), parse)
        return result.copy(games = result.games?.take(10))
    }

    /** One request the person asked for in the report (a search, a page of a platform's games, a multiquery). Null games when it failed. */
    fun <T> ask(http: Http, secrets: Secrets, creds: IgdbCreds, now: Instant, endpoint: String, query: String, parse: (String) -> T?): SearchResult<T> {
        val client = Client(http, secrets, creds, now, IgdbLimits())
        return try {
            val reply = client.api(endpoint, query)
            SearchResult((reply as? Reply.Body)?.let { parse(it.text) })
        } catch (stop: Stop) {
            SearchResult(null, stop.blockUntil)
        }
    }

    /**
     * Works through [plan] within [limits]: pinned details, slug pins, the external-id batches (Steam, PlayStation, 360), then rounds of one details batch (games plus
     * time to beat, [batch] ids) and up to [SEARCH_STEP] name searches until a cap is reached. Requests are at least [GAP_MS] apart (the Http layer spaces them). The
     * token is read from [secrets] or fetched (and stored there with its end time); a 401 on a query renews it once, a second 401 or a refused token request
     * ends the run and asks for a 12 h break; a 429 ends it and asks for at least 15 minutes (or Retry-After); two server errors in a row end it; a network
     * error ends it without recording anything. A failed item is recorded with a backoff, a "none" with a 30 day wait. Nothing secret is ever in an error or note.
     */
    fun run(
        http: Http, secrets: Secrets, creds: IgdbCreds, plan: IgdbPlan, now: Instant,
        limits: IgdbLimits = IgdbLimits(), batch: Int = BATCH,
        discover: (((String, String) -> String?) -> Unit)? = null,
    ): IgdbOutcome {
        val writes = ArrayList<IgdbWrite>()
        val notes = ArrayList<String>()
        val client = Client(http, secrets, creds, now, limits)
        var error: String? = null
        var blockUntil: String? = null
        val at = now.iso()
        val resolved = HashSet<KeyRef>()
        val fresh = ArrayList<Long>()          // ids matched in this run, fetched before the older ones
        val done = HashSet<Long>()

        fun failed(g: IgdbGameIn) {
            val tries = (g.match?.tries ?: 0) + 1
            writes.add(IgdbWrite.Match(g.key, ArtStatus.FAILED, null, null, "failed", tries, now.plus(SgdbPlanner.backoff(tries)).toString(), at))
        }

        fun matched(g: IgdbGameIn, id: Long, name: String?, how: String) {
            writes.add(IgdbWrite.Match(g.key, ArtStatus.OK, id, name, how, 0, null, at)); resolved.add(g.key)
            if (id !in done && id !in fresh) fresh.add(id)
        }

        fun details(ids: List<Long>) {
            done.addAll(ids)   // asked once per run, whatever the answer
            val r = client.api("games", IgdbApi.games(ids))
            val list = (r as? Reply.Body)?.let { IgdbParse.games(it.text) } ?: run { notes.add("details answer not understood"); return }
            val ttb = if (list.isNotEmpty() && limits.allows()) {
                val t = client.api("game_time_to_beats", IgdbApi.timeToBeat(list.map { it.optLong("id") }))
                (t as? Reply.Body)?.let { IgdbParse.timeToBeat(it.text) } ?: emptyMap()
            } else emptyMap()
            val got = HashSet<Long>()
            for (g in list) {
                val id = g.optLong("id"); got.add(id)
                val json = IgdbMeta.trim(g, ttb[id])
                writes.add(IgdbWrite.Meta(id, json.toString(), IgdbMeta.genresColumn(json), IgdbMeta.releasedColumn(json), at, IgdbMeta.coverId(g)))
            }
            for (id in ids) if (id !in got) {
                writes.add(IgdbWrite.Meta(id, "{}", null, null, at))
                // The id a user gave that IGDB does not know: say so once and stop asking (only the user can change it).
                plan.pinned[id]?.forEach { g -> writes.add(IgdbWrite.Match(g.key, ArtStatus.FAILED, id, g.match?.name, "user", (g.match?.tries ?: 0) + 1, null, at)) }
            }
        }

        fun queue(): List<Long> = (fresh + plan.details).filter { it !in done }.distinct()

        fun nextDetails(): Boolean {
            if (!limits.room(2)) return false
            val ids = queue().take(batch)
            if (ids.isEmpty()) return false
            details(ids)
            return true
        }

        fun external(label: String, how: String, games: List<IgdbGameIn>, uid: (IgdbGameIn) -> String?, query: (List<IgdbGameIn>) -> String) {
            for (chunk in games.filter { it.key !in resolved }.chunked(IgdbPlanner.EXT_BATCH)) {
                if (!limits.allows()) { notes.add("budget reached"); return }
                val r = client.api("external_games", query(chunk))
                val rows = (r as? Reply.Body)?.let { IgdbParse.external(it.text) } ?: run { notes.add("$label answer not understood"); null } ?: continue
                val byUid = rows.groupBy { it.uid }
                for (g in chunk) {
                    val hit = IgdbMatch.single(byUid[uid(g)].orEmpty()) ?: continue
                    matched(g, hit.gameId, hit.name, how)
                }
            }
        }

        try {
            while (plan.pinnedDetails.any { it !in done } && limits.room(2)) {
                details(plan.pinnedDetails.filter { it !in done }.take(batch))
            }
            for (g in plan.slugs) {
                if (!limits.allows()) { notes.add("budget reached"); break }
                val slug = g.match!!.name!!
                val r = client.api("games", IgdbApi.slug(slug))
                val hit = (r as? Reply.Body)?.let { IgdbParse.slug(it.text) }
                if (hit != null) {
                    writes.add(IgdbWrite.Match(g.key, ArtStatus.OK, hit.first, hit.second, "user", 0, null, at)); resolved.add(g.key)
                    if (hit.first !in done) fresh.add(0, hit.first)
                } else if (r is Reply.Body || r is Reply.NotFound) {
                    writes.add(IgdbWrite.Match(g.key, ArtStatus.FAILED, null, slug, "user", 1, null, at))
                }
            }
            external("steam", "steam", plan.steam, { it.steamAppId }) { IgdbApi.steam(it.map { g -> g.steamAppId!! }) }
            external("psn", "psn", plan.psn, { it.psnConceptId?.toString() }) { IgdbApi.psn(it.map { g -> g.psnConceptId!! }) }
            external("xbox", "xbox", plan.xbox, { it.xboxTitleId?.let(IgdbApi::x360Uid) }) { IgdbApi.xbox(it.map { g -> g.xboxTitleId!! }) }
            external("android", "android", plan.search.filter { it.key.source == "android" }, { it.key.sourceGameId }) {
                IgdbApi.android(it.map { g -> g.key.sourceGameId })
            }
            val searches = plan.search.filter { it.key !in resolved }.iterator()
            // Rounds: one details batch, then a few searches; stops when a cap is reached or nothing is left.
            while (limits.allows()) {
                val did = nextDetails()
                var n = 0
                while (n < SEARCH_STEP && searches.hasNext() && limits.allows()) {
                    val g = searches.next()
                    if (g.key in resolved) continue
                    n++
                    val title = g.key.catalogueTitle(g.name)
                    val r = client.api("games", IgdbApi.search(title))
                    val list = (r as? Reply.Body)?.let { IgdbParse.search(it.text) }
                    if (list == null) { failed(g); continue }
                    // A short launcher label can exactly match an unrelated game on another platform.
                    val candidates = if (g.key.source == "android") list.filter { IgdbPlatforms.ANDROID in it.platforms } else list
                    val m = IgdbMatch.choose(title, g.year, IgdbPlatforms.idsFor(g.platforms), candidates)
                    when (m.confidence) {
                        IgdbConfidence.EXACT, IgdbConfidence.NEAR -> matched(g, m.game!!.id, m.game.name, m.confidence.name.lowercase())
                        else -> writes.add(IgdbWrite.Match(g.key, ArtStatus.NONE, null, null, m.confidence.name.lowercase(), 0, now.plus(IgdbPlanner.NONE_RETRY).toString(), at))
                    }
                }
                if (!did && n == 0) break
            }
            // Reserve room for token renewal and a batch response. Library sync always gets first use of the budget.
            fun canDiscover() = limits.room(3) && limits.maxBytes - limits.bytes >= Discover.RESERVE_BYTES
            if (discover != null && canDiscover()) {
                try {
                    discover { endpoint, query ->
                        if (!canDiscover()) null else {
                            val reply = client.api(endpoint, query)
                            if (reply is Reply.Bad) notes.add("Discover $endpoint HTTP ${reply.status}")
                            (reply as? Reply.Body)?.text
                        }
                    }
                } catch (s: Stop) {
                    throw s
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    // Keep library writes even if the optional catalogue cache fails.
                    notes.add("Discover: ${e.javaClass.simpleName}")
                }
            }
            if (!limits.allows() && (queue().isNotEmpty() || searches.hasNext())) notes.add("budget reached")
        } catch (s: Stop) {
            error = s.error; blockUntil = s.blockUntil
        }
        return IgdbOutcome(writes, limits.requests, limits.bytes, error, blockUntil, notes)
    }
}
