// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.RemoteSource
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.SourceException
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.sources.SteamParse
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant

/**
 * Steam (Web API, official). GetOwnedGames once a day and on the first run (the full list, large); otherwise one small
 * GetRecentlyPlayedGames per run, which updates the totals of the games it lists. The key is in the URL, so URLs are never logged
 * and error messages carry only a status or exception class. [steamId] is the personal SteamID64 from the build (not a secret).
 */
class SteamSource(private val steamId: String) : RemoteSource {
    override val name = "steam"

    override fun collect(ctx: SourceContext, state: JSONObject?): Pair<List<Observation>, JSONObject> {
        val key = ctx.secrets.get("steam.apikey")?.trim().orEmpty()
        if (key.isEmpty()) throw SourceException("steam.apikey not set")
        if (steamId.isEmpty()) throw SourceException("steam id not set (Settings, Accounts and keys)")
        val now = ctx.now()
        val ownedAt = state?.optString("owned_at", "")?.ifEmpty { null }?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val fullDue = ownedAt == null || Duration.between(ownedAt, now) >= FULL_EVERY
        val endpoint = if (fullDue) "GetOwnedGames" else "GetRecentlyPlayedGames"
        val extra = if (fullDue) "&include_appinfo=1&include_played_free_games=1" else ""
        val url = "https://api.steampowered.com/IPlayerService/$endpoint/v1/?key=${enc(key)}&steamid=${enc(steamId)}&format=json$extra"
        val body = when (val r = ctx.http.request(HttpRequest(url))) {
            is HttpResult.Ok -> r.body
            is HttpResult.RateLimited -> throw SourceException("steam rate limited (429)")
            is HttpResult.Failure -> throw SourceException("steam HTTP ${r.status}" + if (r.status == 401 || r.status == 403) " (key rejected?)" else "")
            is HttpResult.NetworkError -> throw SourceException("steam network error (${r.what})")
        }
        val games = try { SteamParse.parseGames(body) } catch (e: IllegalArgumentException) { throw SourceException("steam response not understood") }
        if (fullDue && games.isEmpty()) throw SourceException("steam returned no games (profile game details private?)")
        ctx.log("steam: $endpoint, ${games.size} games")
        SteamParse.artHints(games).forEach(ctx.art::add)
        return SteamParse.diff(games, state, now, if (fullDue) now.iso() else null)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private companion object {
        /** A little under 24 h so the hourly job's drift doesn't push the daily fetch to every 25 hours. */
        val FULL_EVERY: Duration = Duration.ofHours(23)
    }
}
