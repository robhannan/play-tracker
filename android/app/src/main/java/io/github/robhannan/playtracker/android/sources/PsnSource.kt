package io.github.robhannan.playtracker.android.sources

import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.RemoteSource
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.SourceException
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.sources.PsnAuth
import io.github.robhannan.playtracker.core.sources.PsnAuthStep
import io.github.robhannan.playtracker.core.sources.PsnParse
import io.github.robhannan.playtracker.core.sources.PsnSchedule
import io.github.robhannan.playtracker.core.sources.PsnTitle
import io.github.robhannan.playtracker.core.sources.PsnTokens
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant

/**
 * PlayStation (unofficial, reverse-engineered; flow as documented by the community `psn-api`, ported from tools/psn-spike.ts).
 *
 * Auth, in order: a refresh token in `psn.refresh` (rotated when Sony issues a new one), then the NPSSO in `psn.npsso` (authorize
 * request with the cookie, a 302 whose Location carries a code, exchanged at the token endpoint). The access token lives only in this
 * function's locals. When both are rejected the run fails with "PSN needs a new NPSSO" and nothing is written. Read-only: the titles list
 * only, at most every 3 h ([PsnSchedule]; a skipped run makes no request). At least [GAP_MS] between any two Sony requests. Tokens, codes, the cookie and URLs are never logged or put in an error.
 */
class PsnSource : RemoteSource {
    override val name = "psn"

    private var lastRequestAt = 0L

    override fun collect(ctx: SourceContext, state: JSONObject?): Pair<List<Observation>, JSONObject> {
        val now = ctx.now()
        val decision = PsnSchedule.decide(state, now)
        if (!decision.fetch && state != null) {
            // No Sony request at all (not even a token refresh): the run is ok with nothing new and the state unchanged.
            val next = decision.nextAfter!!.atZone(java.time.ZoneId.systemDefault()).toLocalTime()
            ctx.log("psn: skipped, next titles fetch after %02d:%02d".format(next.hour, next.minute))
            return emptyList<Observation>() to state
        }
        if (decision.reason == "forced") ctx.log("psn: fetch forced (force_next)")
        val refresh = ctx.secrets.get(REFRESH_KEY)?.trim().orEmpty()
        val npsso = ctx.secrets.get(NPSSO_KEY)?.trim().orEmpty()
        val refreshExp = state?.optString("refresh_exp", "")?.ifEmpty { null }?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val steps = PsnAuth.plan(now, null, refreshExp, refresh.isNotEmpty(), npsso.isNotEmpty())
        if (steps.isEmpty()) throw SourceException(NEEDS_NPSSO)

        var newRefreshExp: String? = null
        for (step in steps) {
            val tokens = when (step) {
                PsnAuthStep.REFRESH -> refreshGrant(ctx, refresh)
                PsnAuthStep.NPSSO -> npssoGrant(ctx, npsso)
                PsnAuthStep.USE_ACCESS -> null
            }
            if (tokens == null) { ctx.log("psn: auth via ${label(step)} rejected"); continue }
            tokens.refresh?.let {
                ctx.secrets.put(REFRESH_KEY, it)
                newRefreshExp = tokens.refreshExpiresInSeconds?.let { s -> now.plusSeconds(s).iso() }
            }
            val titles = fetchTitles(ctx, tokens.access)
            if (titles == null) { ctx.log("psn: titles rejected after ${label(step)}"); continue }
            ctx.log("psn: auth via ${label(step)}${if (tokens.refresh != null) ", refresh token stored" else ""}; ${titles.size} titles")
            PsnParse.artHints(titles).forEach(ctx.art::add)
            ctx.ach.psn = io.github.robhannan.playtracker.core.ach.PsnHandoff(tokens.access, titles, now)   // for the trophy phase (memory only)
            val (obs, ns) = PsnParse.diff(titles, state, now)
            PsnSchedule.stamped(ns, now)
            (newRefreshExp ?: state?.optString("refresh_exp", "")?.ifEmpty { null })?.let { ns.put("refresh_exp", it) }
            return obs to ns
        }
        throw SourceException(NEEDS_NPSSO)
    }

    private fun label(s: PsnAuthStep) = when (s) {
        PsnAuthStep.REFRESH -> "refresh token"
        PsnAuthStep.NPSSO -> "NPSSO"
        PsnAuthStep.USE_ACCESS -> "cached access token"
    }

    /** Tokens, or null when Sony rejected the refresh token. Other failures end the run. */
    private fun refreshGrant(ctx: SourceContext, refresh: String): PsnTokens? {
        val body = form("refresh_token" to refresh, "grant_type" to "refresh_token", "token_format" to "jwt", "scope" to SCOPE)
        return tokenCall(ctx, body)
    }

    /** NPSSO -> authorization code (302 Location) -> tokens. Null when the NPSSO is rejected. */
    private fun npssoGrant(ctx: SourceContext, npsso: String): PsnTokens? {
        val q = form(
            "access_type" to "offline", "client_id" to CLIENT_ID, "redirect_uri" to REDIRECT_URI,
            "response_type" to "code", "scope" to SCOPE,
        )
        val res = call(ctx, HttpRequest("$AUTH_BASE/authorize?$q", headers = mapOf("Cookie" to "npsso=$npsso"), followRedirects = false))
        val code = when (res) {
            is HttpResult.Failure -> if (res.status in 300..399) PsnAuth.authCode(res.headers["location"]) else if (res.status in 400..403) null else fail(res)
            is HttpResult.Ok -> null
            else -> fail(res)
        } ?: return null
        val body = form("code" to code, "redirect_uri" to REDIRECT_URI, "grant_type" to "authorization_code", "token_format" to "jwt")
        return tokenCall(ctx, body)
    }

    private fun tokenCall(ctx: SourceContext, body: String): PsnTokens? {
        val req = HttpRequest(
            "$AUTH_BASE/token", method = "POST",
            headers = mapOf("Content-Type" to "application/x-www-form-urlencoded", "Authorization" to BASIC),
            body = body.toByteArray(Charsets.UTF_8),
        )
        return when (val r = call(ctx, req)) {
            is HttpResult.Ok -> PsnAuth.parseTokens(r.body) ?: throw SourceException("psn token response not understood")
            is HttpResult.Failure -> if (r.status in 400..403) null else fail(r)
            else -> fail(r)
        }
    }

    /** All pages of played titles, or null when the first page says the access token is rejected (401/403). */
    private fun fetchTitles(ctx: SourceContext, access: String): List<PsnTitle>? {
        val all = ArrayList<PsnTitle>()
        var offset = 0
        for (page in 0 until MAX_PAGES) {
            val q = form("categories" to CATEGORIES, "limit" to PAGE.toString(), "offset" to offset.toString())
            val req = HttpRequest("$GAMES_BASE?$q", headers = mapOf("Authorization" to "Bearer $access", "Content-Type" to "application/json"))
            val body = when (val r = call(ctx, req)) {
                is HttpResult.Ok -> { if (page == 0) ctx.log("psn: titles page: content-encoding=${r.headers["content-encoding"] ?: "none"}, ${r.body.length} chars"); r.body }
                is HttpResult.Failure -> if ((r.status == 401 || r.status == 403) && page == 0) return null else fail(r)
                else -> fail(r)
            }
            val p = try { PsnParse.parsePage(body) } catch (e: IllegalArgumentException) { throw SourceException("psn titles response not understood") }
            all.addAll(p.titles)
            offset = PsnParse.nextOffset(p, offset) ?: return all
        }
        ctx.log("psn: page cap ($MAX_PAGES) reached; the rest is picked up next run")
        return all
    }

    /** One Sony request, at least [GAP_MS] after the previous one. */
    private fun call(ctx: SourceContext, req: HttpRequest): HttpResult {
        val wait = lastRequestAt + GAP_MS - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        return try { ctx.http.request(req) } finally { lastRequestAt = System.currentTimeMillis() }
    }

    private fun fail(r: HttpResult): Nothing = throw SourceException(
        when (r) {
            is HttpResult.RateLimited -> "psn rate limited (429)"
            is HttpResult.Failure -> "psn HTTP ${r.status}"
            is HttpResult.NetworkError -> "psn network error (${r.what})"
            is HttpResult.Ok -> "psn unexpected response"
        },
    )

    private fun form(vararg kv: Pair<String, String>) = kv.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    companion object {
        const val NEEDS_NPSSO = "PSN needs a new NPSSO"
        const val REFRESH_KEY = "psn.refresh"
        const val NPSSO_KEY = "psn.npsso"
        private const val AUTH_BASE = "https://ca.account.sony.com/api/authz/v3/oauth"
        private const val GAMES_BASE = "https://m.np.playstation.com/api/gamelist/v2/users/me/titles"
        private const val CLIENT_ID = "09515159-7237-4370-9b40-3806e67c0891"
        private const val REDIRECT_URI = "com.scee.psxandroid.scecompcall://redirect"
        private const val SCOPE = "psn:mobile.v2.core psn:clientapp"

        // Public client credentials of the PlayStation Android app (client_id:secret), the same for every user; not account secrets.
        private const val BASIC = "Basic MDk1MTUxNTktNzIzNy00MzcwLTliNDAtMzgwNmU2N2MwODkxOnVjUGprYTV0bnRCMktxc1A="
        private const val CATEGORIES = "ps4_game,ps5_native_game"
        private const val PAGE = 200
        private const val MAX_PAGES = 10
        private const val GAP_MS = 1100L
    }
}
