// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.RemoteSource
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.SourceException
import io.github.robhannan.playtracker.core.iso
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * EA app (formerly Origin) PC library, through the EA app's own unofficial GraphQL API (read-only queries).
 *
 * The secret `ea.session` is a JSON object of accounts.ea.com cookies (`sid`, `remid`, `_nx_mpcid`) from `swift tools/auth-ea.swift`.
 * Each run swaps them for a short-lived access token (kept only in memory) and saves any cookie EA rotates in the reply, so the
 * sign-in keeps going without the Mac. The owned-games list is fetched once a day (and on the first run); every run then asks
 * `recentGames` for the lifetime playtime and last session of those games, at most 40 slugs a request, one request a second.
 *
 * Playtime is per game slug and covers every launch of the game through the EA app, including copies bought on Steam. A slug that
 * is also owned through Steam is left out, because Steam already reports that game's time and the two would overlap.
 */
class EaSource : RemoteSource {
    override val name = SOURCE

    override fun collect(ctx: SourceContext, state: JSONObject?): Pair<List<Observation>, JSONObject> = try {
        val token = signIn(ctx)
        val now = ctx.now()
        val ownedAt = state?.optString("owned_at", "")?.ifEmpty { null }?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val cached = state?.optJSONObject("games")
        val fetch = cached == null || ownedAt == null || Duration.between(ownedAt, now) >= FULL_EVERY
        val games: Map<String, String> =
            if (fetch) parseLibrary(query(ctx, token, LIBRARY)) else cached!!.keys().asSequence().associateWith { cached.getString(it) }
        val known = state?.optJSONObject("minutes")
        val minutes = JSONObject()
        val out = mutableListOf<Observation>()
        val at = now.iso()
        for (batch in games.keys.chunked(BATCH)) {
            val rows = parseRecent(query(ctx, token, recentQuery(batch)), batch.toSet())
            for (row in rows) {
                val before = known?.optLong(row.slug, -1) ?: -1
                if (row.minutes > before) {
                    val payload = JSONObject().put("minutes", row.minutes).put("last_played", row.lastPlayed ?: JSONObject.NULL)
                        .put("first_played", JSONObject.NULL)
                    out.add(Observation(SOURCE, Kind.TOTAL, at, row.slug, games[row.slug], PLATFORM, payload, "ea:${row.slug}:${row.minutes}"))
                }
                minutes.put(row.slug, maxOf(row.minutes, before))
            }
        }
        // Keep what was known for games the replies left out, so a short reply never makes old time look new again.
        known?.keys()?.forEach { if (!minutes.has(it) && it in games) minutes.put(it, known.getLong(it)) }
        val next = JSONObject().put("games", JSONObject(games as Map<*, *>)).put("minutes", minutes)
            .put("owned_at", if (fetch) at else ownedAt!!.iso())
        out to next
    } catch (_: JSONException) {
        throw SourceException("EA response not understood")
    }

    companion object {
        const val SOURCE = "ea"
        const val PLATFORM = "ea"
        const val KEY = "ea.session"
        const val LOGIN = "EA needs a new sign-in"
        val FULL_EVERY: Duration = Duration.ofHours(24)
        private const val BATCH = 40
        private const val SPACING_MS = 1000L
        private val COOKIES = listOf("sid", "remid", "_nx_mpcid")
        /** EA reports a placeholder date for some games never played; anything this early is unknown. */
        private val NEVER_PLAYED_BEFORE = Instant.parse("2000-01-01T00:00:00Z")
        const val AUTH_URL = "https://accounts.ea.com/connect/auth?client_id=ORIGIN_JS_SDK&response_type=token&redirect_uri=nucleus:rest&prompt=none"
        const val GRAPH_URL = "https://service-aggregation-layer.juno.ea.com/graphql?query="
        private const val USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"

        private fun owned(store: String, methods: String) =
            """ownedGameProducts(storefronts:[$store] locale:"DEFAULT" paging:{limit:9999} productFound:true ownershipMethod:[$methods] type:[DIGITAL_FULL_GAME,PACKAGED_FULL_GAME] downloadableOnly:false platforms:[PC])"""

        /** The EA-store library, and the slugs owned through Steam (to leave out). Aliases keep the two lists apart. */
        val LIBRARY = "query{me{ea:" + owned("EA", "PURCHASE,REDEMPTION,ENTITLEMENT_GRANT,UNKNOWN") +
            "{items{product{gameSlug name baseItem{gameType title}}}} steam:" +
            owned("STEAM", "STEAM,STEAM_VAULT,STEAM_SUBSCRIPTION") + "{items{product{gameSlug}}}}}"

        fun recentQuery(slugs: List<String>) =
            "query{me{recentGames(gameSlugs:${JSONArray(slugs)}){items{gameSlug totalPlayTimeSeconds lastSessionEndDate}}}}"

        /** Slug to title for the EA-store base games not also owned on Steam. */
        fun parseLibrary(me: JSONObject): Map<String, String> {
            val steam = me.getJSONObject("steam").getJSONArray("items").objects()
                .mapNotNull { it.optJSONObject("product")?.opt("gameSlug") as? String }.toSet()
            val games = linkedMapOf<String, String>()
            for (item in me.getJSONObject("ea").getJSONArray("items").objects()) {
                val product = item.optJSONObject("product") ?: continue
                val slug = (product.opt("gameSlug") as? String)?.trim() ?: continue
                val base = product.optJSONObject("baseItem") ?: continue
                if (slug.isEmpty() || slug.length > 180 || slug in steam || base.opt("gameType") != "BASE_GAME") continue
                val title = listOf(base.opt("title"), product.opt("name")).firstNotNullOfOrNull { (it as? String)?.takeIf(String::isNotBlank) } ?: slug
                games[slug] = title.replace("™", "").replace("®", "").trim().take(Observation.MAX_FIELD)
            }
            return games
        }

        class Recent(val slug: String, val minutes: Long, val lastPlayed: String?)

        /** The rows of a recentGames reply for the asked [slugs] that say something: playtime, or at least a real last session. */
        fun parseRecent(me: JSONObject, slugs: Set<String>): List<Recent> =
            me.getJSONObject("recentGames").getJSONArray("items").objects().mapNotNull { row ->
                val slug = row.getString("gameSlug")
                val seconds = row.opt("totalPlayTimeSeconds") as? Number
                if (slug !in slugs || seconds == null || seconds.toLong() < 0) return@mapNotNull null
                val minutes = seconds.toLong() / 60
                val last = (row.opt("lastSessionEndDate") as? String)?.let {
                    try { Instant.parse(it) } catch (_: DateTimeParseException) { null }
                }?.takeIf { it >= NEVER_PLAYED_BEFORE }?.iso()
                if (minutes == 0L && last == null) null else Recent(slug, minutes, last)
            }.toList()

        /** The Cookie header for the stored jar: needs `sid` or `remid`; values must be plain cookie characters. */
        fun cookieHeader(jar: JSONObject): String? {
            val pairs = COOKIES.mapNotNull { k ->
                val v = (jar.opt(k) as? String)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                if (v.any { it < '!' || it > '~' || it == ';' || it == ',' || it == '"' || it == '\\' }) return null
                k to v
            }
            if (pairs.none { it.first == "sid" || it.first == "remid" }) return null
            return pairs.joinToString("; ") { "${it.first}=${it.second}" }
        }

        /** [jar] with the Set-Cookie lines of a reply applied: only our cookies, and a deletion never removes one. */
        fun applySetCookies(jar: JSONObject, lines: List<String>, now: Instant): JSONObject {
            val next = JSONObject(jar.toString())
            for (line in lines) {
                val parts = line.split(';')
                val pair = parts.first()
                val eq = pair.indexOf('=')
                if (eq < 0) continue
                val k = pair.substring(0, eq).trim()
                val v = pair.substring(eq + 1).trim()
                if (k !in COOKIES || v.isEmpty() || v == "deleted" || deletes(parts.drop(1), now)) continue
                next.put(k, v)
            }
            return next
        }

        private fun deletes(attrs: List<String>, now: Instant): Boolean = attrs.any { a ->
            val k = a.substringBefore('=').trim().lowercase()
            val v = a.substringAfter('=', "").trim()
            when (k) {
                "max-age" -> (v.toLongOrNull() ?: 1) <= 0
                "expires" -> runCatching { java.time.ZonedDateTime.parse(v, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() <= now }.getOrDefault(false)
                else -> false
            }
        }

        private fun JSONArray.objects() = (0 until length()).asSequence().mapNotNull { optJSONObject(it) }
    }

    /** Cookies to access token. Saves rotated cookies before anything else can fail, since EA may retire the old ones on use. */
    private fun signIn(ctx: SourceContext): String {
        val saved = ctx.secrets.get(KEY) ?: throw SourceException("$KEY not set")
        val jar = try { JSONObject(saved) } catch (_: JSONException) { throw SourceException(LOGIN) }
        // Only over the jar this run read: a new sign-in stored meanwhile (from the phone) must not be replaced by this run's older cookies.
        val (token, _) = exchange(ctx, jar) { if (it.toString() != jar.toString() && ctx.secrets.get(KEY) == saved) ctx.secrets.put(KEY, it.toString()) }
        return token
    }

    /**
     * One token request with [jar]: the access token and the jar with EA's rotations applied. [rotated] gets that jar as soon as the reply is in,
     * before the body is judged, so a rotation is never lost. Throws [SourceException] ([LOGIN] when EA refuses the cookies).
     */
    fun exchange(ctx: SourceContext, jar: JSONObject, rotated: (JSONObject) -> Unit = {}): Pair<String, JSONObject> {
        val cookie = cookieHeader(jar) ?: throw SourceException(LOGIN)
        val headers = mapOf("Cookie" to cookie, "Accept" to "application/json", "User-Agent" to USER_AGENT)
        val r = send(ctx, AUTH_URL, headers, auth = true)
        val next = applySetCookies(jar, r.setCookies, ctx.now())
        rotated(next)
        val body = try { JSONObject(r.body) } catch (_: JSONException) { throw SourceException(LOGIN) }
        val token = (body.opt("access_token") as? String)?.takeIf { it.isNotBlank() } ?: throw SourceException(LOGIN)
        return token to next
    }

    private fun query(ctx: SourceContext, token: String, q: String): JSONObject {
        val r = send(ctx, GRAPH_URL + URLEncoder.encode(q, "UTF-8"), mapOf("Authorization" to "Bearer $token", "Accept" to "application/json"), auth = false)
        val json = JSONObject(r.body)
        val errors = json.optJSONArray("errors")
        if (errors != null && errors.length() > 0) {
            val code = errors.optJSONObject(0)?.optJSONObject("extensions")?.opt("code")
            throw SourceException(if (code == "UNAUTHENTICATED" || code == "UNAUTHORIZED") LOGIN else "EA refused a query")
        }
        return json.getJSONObject("data").getJSONObject("me")
    }

    // URLs and headers carry the token or cookies: errors say only a status or an exception class.
    private fun send(ctx: SourceContext, url: String, headers: Map<String, String>, auth: Boolean): HttpResult.Ok {
        if (Thread.currentThread().isInterrupted) throw SourceException("EA cancelled")
        return when (val r = ctx.http.request(HttpRequest(url, headers = headers, minSpacingMs = SPACING_MS, followRedirects = false))) {
            is HttpResult.Ok -> r
            is HttpResult.RateLimited -> throw SourceException("EA rate limited (429)")
            is HttpResult.NetworkError -> throw SourceException("EA network error (${r.what})")
            is HttpResult.Failure -> throw SourceException(if (r.status == 401 || (auth && r.status in 300..499)) LOGIN else "EA HTTP ${r.status}")
        }
    }
}
