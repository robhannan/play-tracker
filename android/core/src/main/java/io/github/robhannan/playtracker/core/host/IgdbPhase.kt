// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.igdb.Discover
import io.github.robhannan.playtracker.core.igdb.IgdbParse
import java.util.concurrent.locks.ReentrantLock
import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.Secrets
import io.github.robhannan.playtracker.core.byteDelta
import io.github.robhannan.playtracker.core.igdb.IgdbCreds
import io.github.robhannan.playtracker.core.igdb.IgdbLimits
import io.github.robhannan.playtracker.core.igdb.IgdbRun
import io.github.robhannan.playtracker.core.igdb.IgdbPlanner
import io.github.robhannan.playtracker.core.report.IgdbDetail
import io.github.robhannan.playtracker.core.iso
import org.json.JSONObject
import java.time.Instant

/**
 * The IGDB phase of the hourly job, after SteamGridDB: it works out which IGDB game each library game is (Steam appid, PlayStation concept id and 360 title id
 * through IGDB's external ids in batches, the rest by name search) and stores a trimmed copy of the game's details and time to beat (core/igdb decides what and how
 * much). The token comes from the Keystore store (`igdb.token`, `igdb.token.expires`), renewed on expiry or a 401. Without the secrets `igdb.clientid` and
 * `igdb.secret` it does nothing at all (no request, no run row, no journal line). Rejected keys or a rate limit make it stay away for a while (`source_state` row
 * `igdb`, key `block_until`). Recorded as an `igdb` row in `runs` (count = matches and details stored).
 */
object IgdbPhase {
    const val STATE = "igdb"

    private val lock = ReentrantLock()
    /** Test seam (WP16 R5c's differential): the report's requests' client. */
    @Volatile var searchHttp: io.github.robhannan.playtracker.core.Http = UrlHttp()

    private fun blockedUntil(db: Db) = db.getState(STATE)?.optString("block_until")?.takeIf { it.isNotEmpty() }
        ?.let { runCatching { Instant.parse(it) }.getOrNull() }

    private fun credentials(secrets: Secrets): IgdbCreds? {
        val id = secrets.get("igdb.clientid")?.trim().orEmpty()
        val secret = secrets.get("igdb.secret")?.trim().orEmpty()
        if (id.isEmpty() || secret.isEmpty()) return null
        return IgdbCreds(id, secret)
    }

    fun configured(c: Host) = credentials(c.secrets) != null

    fun search(c: Host, title: String) = search(c, title, false, IgdbParse::search)

    fun toolbarSearch(c: Host, title: String) = search(c, title, true, Discover::searchResults)

    private fun <T> search(c: Host, title: String, details: Boolean, parse: (String) -> List<T>?): List<T> =
        ask(c) { secrets, creds, now -> IgdbRun.search(searchHttp, secrets, creds, title, now, details, parse) }

    /** One request the person asked for in the report, e.g. a page of a platform's games or a multiquery ("Add played games"). */
    fun <T> ask(c: Host, endpoint: String, query: String, parse: (String) -> T?): T =
        ask(c) { secrets, creds, now -> IgdbRun.ask(searchHttp, secrets, creds, now, endpoint, query, parse) }

    private fun <T> ask(c: Host, call: (Secrets, IgdbCreds, Instant) -> IgdbRun.SearchResult<T>): T {
        if (!lock.tryLock()) throw InvalidObservation("IGDB is busy. Try again shortly.")
        try {
            val secrets = c.secrets
            val creds = credentials(secrets) ?: throw InvalidObservation("IGDB isn’t set up: add its client ID and secret in Settings.")
            val db = c.db
            val now = Platform.now()
            if (blockedUntil(db)?.isAfter(now) == true) throw InvalidObservation("IGDB requests are paused. Try again later.")
            val result = call(secrets, creds, now)
            result.blockUntil?.let { db.putState(STATE, JSONObject().put("block_until", it)) }
            return result.games ?: throw InvalidObservation("IGDB is unavailable. Try again later.")
        } finally {
            lock.unlock()
        }
    }

    /** Fill a missing Start Playing page immediately. The regular job handles later refreshes. */
    fun savedDetail(c: Host, id: Long): IgdbDetail {
        fetchSaved(c, listOf(id), IgdbLimits(maxRequests = 4, maxMs = 8_000))
        return Db.savedIgdbDetail(c.db.readableDatabase, id)
    }

    /**
     * "Add played games": fetch the new games' details while the save is answered, so the reloaded Library can sort and filter them by release date
     * and genre straight away. Batches of 50 (one `games` and one time-to-beat request each), so 200 games take 8 requests; what the caps leave out
     * the hourly job fetches, as it does for every played game.
     */
    fun savedDetails(c: Host, ids: Collection<Long>) =
        fetchSaved(c, ids, IgdbLimits(maxRequests = 12, maxBytes = 1_500_000, maxMs = 15_000), batch = 50)

    /** Details for saved IGDB ids with no `igdb_meta` row yet. A `{}` row is a cached miss that keeps its regular retry. Busy, blocked or unconfigured: nothing. */
    private fun fetchSaved(c: Host, ids: Collection<Long>, limits: IgdbLimits, batch: Int = IgdbRun.BATCH) {
        if (!lock.tryLock()) return
        try {
            val db = c.db
            val missing = Db.igdbMetaMissing(db.readableDatabase, ids)
            val now = Platform.now()
            if (missing.isEmpty() || blockedUntil(db)?.isAfter(now) == true) return
            val secrets = c.secrets
            val creds = credentials(secrets) ?: return
            val plan = IgdbPlanner.plan(emptyList(), now, missing.associateWith { null })
            val result = IgdbRun.run(searchHttp, secrets, creds, plan, now, limits, batch)
            result.blockUntil?.let { db.putState(STATE, JSONObject().put("block_until", it)) }
            db.commitIgdb(result.writes)
        } catch (e: Exception) {
            Journal.log("IGDB saved game lookup failed: ${e.javaClass.simpleName}")
        } finally {
            lock.unlock()
        }
    }

    /**
     * [rxSoFar]: bytes the job already received; [wallLeftMs]: what is left of the job's 60 s. Returns how many matched games' details are still due
     * (missing, from an older [io.github.robhannan.playtracker.core.igdb.IgdbMeta.VERSION], or past the refresh), so the job books 10-minute catch-up
     * runs until they are in; 0 when IGDB can't be asked (no keys, blocked). Searches for unmatched games never keep the catch-up going.
     */
    fun run(c: Host, http: Http, secrets: Secrets, rxSoFar: Long, wallLeftMs: Long, now: Instant = Platform.now()): Int {
        if (!lock.tryLock()) return 0
        try {
            return collect(c, http, secrets, rxSoFar, wallLeftMs, now)
        } finally {
            lock.unlock()
        }
    }

    private fun collect(c: Host, http: Http, secrets: Secrets, rxSoFar: Long, wallLeftMs: Long, now: Instant): Int {
        val creds = credentials(secrets) ?: return 0
        val db = c.db
        runCatching { db.replayArt() }  // IGDB pins restored from a backup, if any, before the plan reads igdb_game
        val blocked = blockedUntil(db)
        if (blocked != null && blocked.isAfter(now)) return 0
        val plan = db.igdbPlan(now)
        fun due(p: io.github.robhannan.playtracker.core.igdb.IgdbPlan) = p.details.size + p.pinnedDetails.size
        val bytes = IgdbLimits.bytesFor(rxSoFar)
        if (bytes < 30_000L) return due(plan)   // the run's network budget is spent: try again at the next run
        val day = now.atZone(java.time.ZoneOffset.UTC).toLocalDate()
        val discover = bytes >= Discover.RESERVE_BYTES && DiscoverStore.due(db, day)
        if (plan.isEmpty && !discover) return 0
        val startedAt = Platform.now()
        val cpu0 = Platform.cpuMs()
        val rx0 = Platform.rxBytes()
        val tx0 = Platform.txBytes()
        val limits = IgdbLimits(maxBytes = bytes, maxMs = minOf(20_000L, wallLeftMs - 6_000L), clock = { Platform.elapsedMs() })
        try {
            val out = IgdbRun.run(http, secrets, creds, plan, now, limits, discover = if (!discover) null else { ask ->
                DiscoverStore.refresh(db, day, ask)
            })
            db.commitIgdb(out.writes)
            if (out.blockUntil != null) db.putState(STATE, JSONObject().put("block_until", out.blockUntil))
            else if (blocked != null) db.putState(STATE, JSONObject())
            Journal.log(
                "igdb: ${out.requests} request(s), ${out.matched} matched, ${out.details} detail(s), ${out.bytes} bytes" +
                    (out.error?.let { ", stopped: $it" } ?: "") + (if (out.notes.isEmpty()) "" else " (" + out.notes.joinToString("; ") + ")"),
            )
            db.recordRun(
                STATE, startedAt.iso(), Platform.now().iso(), out.error == null, out.error, out.matched + out.details, Platform.cpuMs() - cpu0,
                byteDelta(rx0, Platform.rxBytes()), byteDelta(tx0, Platform.txBytes()),
            )
        } catch (e: Exception) {
            val what = "igdb: ${e.javaClass.simpleName}"
            db.recordRun(STATE, startedAt.iso(), Platform.now().iso(), false, what, 0, Platform.cpuMs() - cpu0, byteDelta(rx0, Platform.rxBytes()), byteDelta(tx0, Platform.txBytes()))
            Journal.log(what)
            return 0
        }
        val blockedNow = blockedUntil(db)
        return if (blockedNow != null && blockedNow.isAfter(now)) 0 else due(db.igdbPlan(now))
    }
}
