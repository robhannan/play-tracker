// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.sources

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.art.ArtCand
import io.github.robhannan.playtracker.core.art.ArtHint
import io.github.robhannan.playtracker.core.art.ArtSet
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant

/** One game as Steam reports it. [deck] and [mac] are null when the response has no such field (GetRecentlyPlayedGames may omit them). */
data class SteamGame(
    val appid: Long,
    val name: String?,
    val forever: Int,
    val deck: Int?,
    val mac: Int?,
    val lastPlayed: Long?,
)

/**
 * Steam Web API parsing and diffing (no Android imports).
 *
 * Platforms: `deck` = playtime_deck_forever, `mac` = playtime_mac_forever, `steam` = playtime_forever - deck - mac, floored at 0.
 * On the real account deck <= linux held for every game (Deck play is counted inside linux), so linux is not a platform of its
 * own: non-Deck Linux play, Windows play, offline ("disconnected") play and play from before Steam split by OS all stay in the
 * `steam` remainder. Steam's own playtime_forever is the authority for the sum.
 *
 * State: `{"owned_at": iso?, "games": {"<appid>": {"steam": m, "deck": m, "mac": m, "lp": epochSeconds?}}}`.
 * Games with no playtime and no last-played are not stored.
 */
object SteamParse {
    const val SOURCE = "steam"

    /** Steam reports 86400 (1970-01-02) for some old games that were never played with tracking; treat anything this early as unknown. */
    private const val MIN_VALID_LAST_PLAYED = 100_000L

    /**
     * Artwork from Steam's public CDN (static images, not store pages), by appid: `library_600x900.jpg` (poster, 300x450 in practice, about 43 KB),
     * `header.jpg` (460x215, about 40 KB; the backdrop: `library_hero.jpg` is 370 KB, too big for the budget) and `logo.png` (transparent title logo,
     * about 24 KB). Not every app has every file (older ones lack the library art and logo); a 404 is recorded as "none". No tokens in the URLs.
     */
    fun artOf(appid: Long): ArtSet {
        val base = "https://cdn.cloudflare.steamstatic.com/steam/apps/$appid/"
        return ArtSet(ArtCand(base + "library_600x900.jpg", ArtShape.PORTRAIT), ArtCand(base + "header.jpg", ArtShape.LANDSCAPE), base + "logo.png")
    }

    /** Hints for games with play or a last-played time (the ones the app tracks; never-played library entries get no art). */
    fun artHints(games: List<SteamGame>): List<ArtHint> =
        games.filter { it.forever > 0 || (it.lastPlayed ?: 0L) >= MIN_VALID_LAST_PLAYED }.flatMap { artOf(it.appid).hints(SOURCE, it.appid.toString()) }

    /** `response.games` of either endpoint. Missing `games` gives an empty list (nothing played in 2 weeks, or a private profile). */
    fun parseGames(body: String): List<SteamGame> {
        val response = try { JSONObject(body).optJSONObject("response") } catch (e: JSONException) { null }
            ?: throw IllegalArgumentException("not a Steam response")
        val arr = response.optJSONArray("games") ?: return emptyList()
        val out = ArrayList<SteamGame>(arr.length())
        for (i in 0 until arr.length()) {
            val g = arr.optJSONObject(i) ?: continue
            if (!g.has("appid")) continue
            out.add(
                SteamGame(
                    appid = g.getLong("appid"),
                    name = g.optString("name", "").ifEmpty { null },
                    forever = g.optInt("playtime_forever", 0).coerceAtLeast(0),
                    deck = if (g.has("playtime_deck_forever")) g.optInt("playtime_deck_forever").coerceAtLeast(0) else null,
                    mac = if (g.has("playtime_mac_forever")) g.optInt("playtime_mac_forever").coerceAtLeast(0) else null,
                    lastPlayed = if (g.has("rtime_last_played")) g.optLong("rtime_last_played") else null,
                ),
            )
        }
        return out
    }

    /**
     * Returns the total observations for platforms whose minutes rose (or first sight with play; a game with only a last-played and no minutes gives one steam total of 0), and the new state. A value that
     * fell or a game that is missing is recorded in the state and never emitted. Games not in [games] keep their state.
     */
    fun diff(games: List<SteamGame>, state: JSONObject?, observedAt: Instant, ownedAt: String? = null): Pair<List<Observation>, JSONObject> {
        val prevGames = state?.optJSONObject("games")
        val newGames = JSONObject()
        prevGames?.keys()?.forEach { newGames.put(it, prevGames.getJSONObject(it)) }
        val out = ArrayList<Observation>()
        val at = observedAt.iso()
        for (g in games) {
            val id = g.appid.toString()
            val p = prevGames?.optJSONObject(id)
            val deck = g.deck ?: p?.optInt("deck", 0) ?: 0
            val mac = g.mac ?: p?.optInt("mac", 0) ?: 0
            val steam = (g.forever - deck - mac).coerceAtLeast(0)
            val lp = g.lastPlayed?.takeIf { it >= MIN_VALID_LAST_PLAYED }
                ?: if (p != null && p.has("lp")) p.getLong("lp") else null
            if (p == null && g.forever == 0 && lp == null) continue
            val values = linkedMapOf("steam" to steam, "deck" to deck, "mac" to mac)
            val lpIso = lp?.let { Instant.ofEpochSecond(it).iso() }
            for ((platform, minutes) in values) {
                val emit = if (p == null) minutes > 0 || (platform == "steam" && lp != null && g.forever == 0) else minutes > p.optInt(platform, 0)
                if (!emit) continue
                out.add(
                    Observation(
                        source = SOURCE, kind = Kind.TOTAL, observedAt = at, sourceGameId = id, title = g.name, platform = platform,
                        payload = JSONObject().put("minutes", minutes).put("last_played", lpIso ?: JSONObject.NULL).put("first_played", JSONObject.NULL),
                        dedupeKey = "steam:$id:$platform:$minutes:${lp ?: 0}",
                    ),
                )
            }
            val s = JSONObject().put("steam", steam).put("deck", deck).put("mac", mac)
            if (lp != null) s.put("lp", lp)
            newGames.put(id, s)
        }
        val ns = JSONObject().put("games", newGames)
        val owned = ownedAt ?: state?.optString("owned_at", "")?.ifEmpty { null }
        if (owned != null) ns.put("owned_at", owned)
        return out to ns
    }
}
