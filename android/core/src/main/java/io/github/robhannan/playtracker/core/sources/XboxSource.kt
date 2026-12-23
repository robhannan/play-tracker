// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.RemoteSource
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.SourceException
import io.github.robhannan.playtracker.core.sources.XboxParse
import org.json.JSONObject

/**
 * Xbox through OpenXBL (xbl.io, free tier 150 requests an hour for the account; the key goes in the `X-Authorization` header).
 *
 * Each run: one titleHistory request, then stats (`MinutesPlayed`) for the titles [XboxParse.plan] picks (moved titles first, then the
 * backfill queue), at most [MAX_STATS] of them, at least [GAP_MS] apart. Stops the stats calls early (the run still succeeds with what it
 * has) on a 429, when `x-ratelimit-remaining` is below [MIN_REMAINING], or after [BUDGET_MS] of wall time. Read-only. The key, the xuid,
 * gamertags and URLs are never logged or put in an error.
 */
class XboxSource(
    /** Test seams (the WP16 R5b differential run): the clock and sleep the requests are spaced with; production passes neither. */
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) : RemoteSource {
    override val name = "xbox"

    private var lastRequestAt = 0L

    override fun collect(ctx: SourceContext, state: JSONObject?): Pair<List<Observation>, JSONObject> {
        val key = ctx.secrets.get(KEY)?.trim().orEmpty()
        if (key.isEmpty()) throw SourceException("$KEY not set")
        val started = clockMs()

        val hist = call(ctx, key, "$BASE/player/titleHistory", HISTORY_TIMEOUT_MS)
        val body = when (hist) {
            is HttpResult.Ok -> hist.body
            else -> fail(hist)
        }
        val titles = try { XboxParse.parseTitles(body) } catch (e: IllegalArgumentException) { throw SourceException("xbox title history response not understood") }
        XboxParse.artHints(titles).forEach(ctx.art::add)
        io.github.robhannan.playtracker.core.ach.XboxAch.rows(titles, ctx.now()).forEach(ctx.ach::add)   // achievements ride on the history already fetched: no extra request
        var remaining = remaining(hist)
        val picks = XboxParse.plan(titles, state, MAX_STATS)
        val fetched = LinkedHashMap<String, Int?>()
        var stopped: String? = null
        for (t in picks) {
            if (remaining != null && remaining < MIN_REMAINING) { stopped = "rate budget low ($remaining left)"; break }
            if (clockMs() - started > BUDGET_MS) { stopped = "time budget"; break }
            val r = call(ctx, key, "$BASE/achievements/stats/${t.id}", TIMEOUT_MS)
            when {
                r is HttpResult.Ok -> {
                    fetched[t.id] = try { XboxParse.parseMinutes(r.body) } catch (e: IllegalArgumentException) { throw SourceException("xbox stats response not understood") }
                    remaining = remaining(r) ?: remaining
                }
                r is HttpResult.RateLimited -> { stopped = "rate limited (429, retry after ${r.retryAfterSeconds ?: "?"} s)"; break }
                r is HttpResult.Failure && (r.status == 401 || r.status == 403) -> throw SourceException(REJECTED)
                r is HttpResult.Failure && r.status in 400..499 -> fetched[t.id] = null   // no stats for this title: minutes unknown
                else -> { stopped = "stats call failed"; break }
            }
        }
        XboxParse.parseXuid(body)?.let { ctx.ach.xbox = io.github.robhannan.playtracker.core.ach.XboxHandoff(titles, it, remaining, ctx.now()) }
        ctx.log("xbox: ${titles.size} titles, ${fetched.size}/${picks.size} stats fetched${stopped?.let { ", stopped: $it" } ?: ""}, ${remaining ?: "?"} requests left this hour")
        return XboxParse.diff(titles, fetched, state, ctx.now())
    }

    private fun remaining(r: HttpResult): Int? =
        ((r as? HttpResult.Ok)?.headers?.get("x-ratelimit-remaining"))?.trim()?.toIntOrNull()

    /** One OpenXBL request, at least [GAP_MS] after the previous one. */
    private fun call(ctx: SourceContext, key: String, url: String, timeoutMs: Int): HttpResult {
        val wait = lastRequestAt + GAP_MS - clockMs()
        if (wait > 0) sleep(wait)
        return try {
            ctx.http.request(HttpRequest(url, headers = mapOf("X-Authorization" to key, "Accept" to "application/json"), timeoutMs = timeoutMs))
        } finally {
            lastRequestAt = clockMs()
        }
    }

    private fun fail(r: HttpResult): Nothing = throw SourceException(
        when (r) {
            is HttpResult.RateLimited -> "xbox rate limited (429)"
            is HttpResult.Failure -> if (r.status == 401 || r.status == 403) REJECTED else "xbox HTTP ${r.status}"
            is HttpResult.NetworkError -> "xbox network error (${r.what})"
            is HttpResult.Ok -> "xbox unexpected response"
        },
    )

    companion object {
        const val KEY = "xbox.openxbl"
        const val REJECTED = "OpenXBL key rejected: create a new key at xbl.io and run tools/push-secret xbox.openxbl"
        private const val BASE = "https://xbl.io/api/v2"
        /** Stats calls per run: 1 + 5 requests took 8 to 13 s on the SHIELD (1.5 to 2.5 s each with the spacing below; 6 sometimes hit the 20 s run timeout), and 6 of the 150 an hour. */
        const val MAX_STATS = 5
        const val MIN_REMAINING = 20
        private const val HISTORY_TIMEOUT_MS = 10_000   // the 77 KB list
        private const val TIMEOUT_MS = 6_000   // a hung call must not eat the whole 20 s run
        private const val GAP_MS = 1100L
        private const val BUDGET_MS = 12_000L
    }
}
