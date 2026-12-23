// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.RemoteSource
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.SourceException
import io.github.robhannan.playtracker.core.sources.NintendoDevicePlays
import io.github.robhannan.playtracker.core.sources.NintendoParse
import org.json.JSONException
import org.json.JSONObject

/**
 * Nintendo Switch 2 via Parental Controls (unofficial; endpoints and headers as in pynintendoparental, see PLAN WP4 Findings).
 *
 * Each run: session token (`nintendo.session`) -> id token (900 s, never kept) -> owned devices -> daily summaries per device, all GET
 * except the token exchange; at least [GAP_MS] between requests. The moon API wants `Authorization: Bearer <id token>`.
 * When Nintendo answers 400 `update_required` the fix is [APP_VERSION] and [APP_BUILD] (take them from pynintendoparental's const.py);
 * they can also be overridden without a rebuild by `app_version` / `app_build` in this source's source_state row. Read-only. Tokens, ids,
 * the console's PIN and URLs are never logged or put in an error.
 */
class NintendoSource(
    /** Test seams (the WP16 R5b differential run): the clock and sleep the requests are spaced with; production passes neither. */
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) : RemoteSource {
    override val name = "nintendo"

    private var lastRequestAt = 0L

    override fun collect(ctx: SourceContext, state: JSONObject?): Pair<List<Observation>, JSONObject> {
        val session = ctx.secrets.get(SESSION_KEY)?.trim().orEmpty()
        if (session.isEmpty()) throw SourceException("$SESSION_KEY not set")
        val version = state?.optString("app_version", "")?.ifEmpty { null } ?: APP_VERSION
        val build = state?.optString("app_build", "")?.ifEmpty { null } ?: APP_BUILD

        val idToken = idToken(ctx, session)
        val devices = parseOrFail("devices") { NintendoParse.parseDevices(moon(ctx, "/v3/actions/user/fetchOwnedDevices", idToken, version, build)) }
        val plays = ArrayList<NintendoDevicePlays>()
        for ((id, platform) in devices) {
            val body = moon(ctx, "/v2/actions/playSummary/fetchDailySummaries?deviceId=${java.net.URLEncoder.encode(id, "UTF-8")}", idToken, version, build)
            plays.add(NintendoDevicePlays(platform, parseOrFail("daily summaries") { NintendoParse.parseDaily(body) }))
        }
        ctx.log("nintendo: ${devices.size} device(s), ${plays.sumOf { it.plays.size }} game-days")
        NintendoParse.artHints(plays).forEach(ctx.art::add)
        val (obs, ns) = NintendoParse.diff(plays, state, ctx.now())
        state?.optString("app_version", "")?.ifEmpty { null }?.let { ns.put("app_version", it) }
        state?.optString("app_build", "")?.ifEmpty { null }?.let { ns.put("app_build", it) }
        return obs to ns
    }

    private fun <T> parseOrFail(what: String, f: () -> T): T =
        try { f() } catch (e: IllegalArgumentException) { throw SourceException("nintendo $what response not understood") }

    private fun idToken(ctx: SourceContext, session: String): String {
        val body = JSONObject().put("client_id", CLIENT_ID).put("session_token", session).put("grant_type", GRANT).toString()
        val req = HttpRequest(
            TOKEN_URL, method = "POST",
            headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json", "User-Agent" to "Dalvik/2.1.0 (Linux; U; Android 8.0.0)"),
            body = body.toByteArray(Charsets.UTF_8),
        )
        val text = when (val r = call(ctx, req)) {
            is HttpResult.Ok -> r.body
            is HttpResult.Failure -> if (r.status == 400 || r.status == 401) throw SourceException(NEEDS_SIGN_IN) else fail(r)
            else -> fail(r)
        }
        val o = try { JSONObject(text) } catch (e: JSONException) { throw SourceException("nintendo token response not understood") }
        return o.optString("id_token", "").ifEmpty { o.optString("access_token", "") }.ifEmpty { throw SourceException("nintendo token response not understood") }
    }

    private fun moon(ctx: SourceContext, path: String, idToken: String, version: String, build: String): String {
        val h = mapOf(
            "Accept" to "application/json",
            "User-Agent" to "moon_ANDROID/$version (com.nintendo.znma; build:$build; ANDROID 34)",
            "X-Moon-App-Id" to "com.nintendo.znma",
            "X-Moon-Os" to "ANDROID",
            "X-Moon-Os-Version" to "34",
            "X-Moon-Model" to "Pixel 4 XL",
            "X-Moon-TimeZone" to io.github.robhannan.playtracker.core.LocalZone.current.id,
            "X-Moon-Os-Language" to "en-GB",
            "X-Moon-App-Language" to "en-GB",
            "X-Moon-App-Display-Version" to version,
            "X-Moon-App-Internal-Version" to build,
            "Authorization" to "Bearer $idToken",
        )
        return when (val r = call(ctx, HttpRequest(BASE + path, headers = h))) {
            is HttpResult.Ok -> r.body
            is HttpResult.Failure -> when {
                r.status == 400 && NintendoParse.isUpdateRequired(r.body) -> throw SourceException(NEEDS_UPDATE)
                r.status == 401 -> throw SourceException(NEEDS_SIGN_IN)
                else -> fail(r)
            }
            else -> fail(r)
        }
    }

    /** One Nintendo request, at least [GAP_MS] after the previous one. */
    private fun call(ctx: SourceContext, req: HttpRequest): HttpResult {
        val wait = lastRequestAt + GAP_MS - clockMs()
        if (wait > 0) sleep(wait)
        return try { ctx.http.request(req) } finally { lastRequestAt = clockMs() }
    }

    private fun fail(r: HttpResult): Nothing = throw SourceException(
        when (r) {
            is HttpResult.RateLimited -> "nintendo rate limited (429)"
            is HttpResult.Failure -> "nintendo HTTP ${r.status}"
            is HttpResult.NetworkError -> "nintendo network error (${r.what})"
            is HttpResult.Ok -> "nintendo unexpected response"
        },
    )

    companion object {
        const val SESSION_KEY = "nintendo.session"
        const val NEEDS_SIGN_IN = "Nintendo needs a new sign-in: run tools/auth-nintendo.ts start/finish"
        const val NEEDS_UPDATE = "Nintendo needs a newer Parental Controls app version (update the version/build constants)"

        /** The Parental Controls app version Nintendo accepts; bump both from pynintendoparental's const.py when it answers update_required. */
        const val APP_VERSION = "2.7.0"
        const val APP_BUILD = "740"

        private const val BASE = "https://app.lp1.znma.srv.nintendo.net"
        private const val TOKEN_URL = "https://accounts.nintendo.com/connect/1.0.0/api/token"
        private const val CLIENT_ID = "54789befb391a838"
        private const val GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer-session-token"
        private const val GAP_MS = 1100L
    }
}
