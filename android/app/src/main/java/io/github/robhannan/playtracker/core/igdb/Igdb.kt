package io.github.robhannan.playtracker.core.igdb

import io.github.robhannan.playtracker.core.art.SgdbMatch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneOffset
import io.github.robhannan.playtracker.core.report.WebScripts

/**
 * IGDB (api.igdb.com/v4, Twitch client credentials), the source of game details: summary, genres, companies, scores, time to beat (no `android.*`).
 * Requests and answers as seen on 2026-12-16 (see "Game details (IGDB)" in docs/PLAN.md section 8). Queries are Apicalypse text sent as a POST body;
 * the access token goes only in the `Authorization` header and the client secret only in the token request's body.
 */
object IgdbApi {
    const val TOKEN_URL = "https://id.twitch.tv/oauth2/token"
    const val BASE = "https://api.igdb.com/v4"

    /** Game types the matching accepts: main game, standalone expansion, remake, remaster, expanded game, port (`/v4/game_types`). Mods (5), DLC (1), bundles (3) and the rest are not games of the library. */
    val ACCEPTED_TYPES: Set<Int> = setOf(0, 4, 8, 9, 10, 11)
    const val SOURCE_STEAM = 1
    /** `external_game_sources`: 11 Microsoft, 31 Xbox Marketplace (the 360 store: uid `66acd000-77fe-1000-9115-d802` + the title id in hex), 36 PlayStation Store US (uid = the concept id). */
    const val SOURCE_PSN = 36

    /** The 360 store's uid prefix; the last 8 hex digits are the Xbox title id. */
    const val X360_PREFIX = "66acd000-77fe-1000-9115-d802"

    /** What the page uses, nothing else (the answer for one game is about 6 KB pretty-printed, 1.5 KB on the wire). */
    const val GAME_FIELDS = "name,summary,cover.image_id,first_release_date,release_dates.date,release_dates.platform,genres.name,themes.name,game_modes.name,player_perspectives.name," +
        "involved_companies.company.name,involved_companies.developer,involved_companies.publisher,franchises.name,collections.name," +
        "aggregated_rating,aggregated_rating_count,rating,rating_count,url,websites.url,websites.type,videos.video_id,videos.name,similar_games.name,dlcs.name,dlcs.first_release_date,dlcs.cover.image_id,expansions.name,expansions.first_release_date,expansions.cover.image_id,game_type"

    fun tokenBody(clientId: String, secret: String): ByteArray =
        ("client_id=" + enc(clientId) + "&client_secret=" + enc(secret) + "&grant_type=client_credentials").toByteArray(Charsets.UTF_8)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun endpoint(name: String) = "$BASE/$name"

    /** An Apicalypse string literal: quotes and backslashes escaped, control characters dropped. */
    fun quote(s: String): String = "\"" + s.filter { !it.isISOControl() }.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** A game name as a search term: no trademark signs, one space between words, 100 characters at most. */
    fun cleanTerm(name: String): String = name.replace(Regex("[™®©]"), " ").replace(Regex("\\s+"), " ").trim().take(100)

    private fun uidQuery(sources: String, uids: List<String>) =
        "fields uid,game.name; where external_game_source = $sources & uid = (" + uids.joinToString(",") { quote(it) } + "); limit 500;"

    /** `where external_game_source = 1 & uid = ("620","72850")`: Portal 2 and Skyrim in one request. */
    fun steam(appIds: List<String>) = uidQuery("1", appIds)

    fun android(packages: List<String>) = uidQuery("15", packages)

    /** The PlayStation Store's concept id is the uid (39 of 40 real concepts matched on 2026-12-16). */
    fun psn(conceptIds: List<Long>) = uidQuery("36", conceptIds.map { it.toString() })

    /** 360 titles: the uid is the store GUID with the title id in hex (21 of 30 real 360 titles matched). Xbox One and Series titles have store ids IGDB does not map from a title id. */
    fun x360Uid(titleId: Long): String = X360_PREFIX + "%08x".format(titleId and 0xFFFFFFFFL)
    fun xbox(titleIds: List<Long>) = uidQuery("(11,31)", titleIds.map { x360Uid(it) })

    fun search(name: String, covers: Boolean = false, details: Boolean = false): String {
        val fields = if (details) Discover.FIELDS else "name,${if (covers) "cover.image_id," else ""}first_release_date,platforms"
        return "search ${quote(cleanTerm(name))}; fields $fields,game_type,parent_game,version_parent; where game_type = (${ACCEPTED_TYPES.sorted().joinToString(",")}); limit 10;"
    }

    fun slug(slug: String) = "fields name; where slug = ${quote(slug)}; limit 1;"

    fun games(ids: List<Long>) = "fields $GAME_FIELDS; where id = (${ids.joinToString(",")}); limit ${ids.size.coerceAtLeast(1)};"

    fun timeToBeat(ids: List<Long>) = "fields game_id,hastily,normally,completely,count; where game_id = (${ids.joinToString(",")}); limit ${ids.size.coerceAtLeast(1)};"
}

/** A reference to an IGDB game as a person gives it: the number, or the slug of an `igdb.com/games/<slug>` address (which needs one lookup to become a number). */
sealed class IgdbRef {
    data class Id(val id: Long) : IgdbRef()
    data class Slug(val slug: String) : IgdbRef()
}

object IgdbId {
    const val MAX_DIGITS = 10
    private val DIGITS = Regex("\\d{1,$MAX_DIGITS}")
    private val SLUG = Regex("[a-z0-9][a-z0-9-]{0,99}")
    private val URL = Regex("(?i)(?:https?://)?(?:www\\.)?igdb\\.com/games/([A-Za-z0-9][A-Za-z0-9-]{0,99})(?:[/?#].*)?")

    fun fromLong(v: Long): Long? = v.takeIf { it in 1..9_999_999_999L }
    fun validSlug(s: String): Boolean = SLUG.matches(s)

    fun parse(text: String): IgdbRef? {
        val t = text.trim()
        if (DIGITS.matches(t)) return t.toLongOrNull()?.let(::fromLong)?.let { IgdbRef.Id(it) }
        val slug = URL.matchEntire(t)?.groupValues?.get(1)?.lowercase() ?: return null
        return IgdbRef.Slug(slug)
    }

    /** `function igid(s)` returning a number, a slug string, or 0. Kept in step with [parse] (IgdbTest checks the pattern text). */
    /** The page script: `src/main/ts/igdb-id.ts`, compiled by `tsc` at build time. */
    val JS: String get() = WebScripts.IGDB_ID

    fun searchUrl(name: String) = "https://www.igdb.com/search?type=1&q=" + URLEncoder.encode(IgdbApi.cleanTerm(name), "UTF-8").replace("+", "%20")
}

/** A row of `external_games`: [uid] on the store, and the IGDB game it belongs to. */
data class IgdbExternal(val uid: String, val gameId: Long, val name: String?)

/** One search hit with what the tie rules look at. [type] is `game_type` (0 when the answer has none). */
data class IgdbCandidate(val id: Long, val name: String, val year: Int?, val platforms: Set<Int>, val type: Int, val dated: Boolean, val coverId: String? = null)

/** Time to beat in seconds: [hastily] (main story), [normally] (main + extras), [completely]; [count] players. Any may be missing. */
data class IgdbTtb(val hastily: Int?, val normally: Int?, val completely: Int?, val count: Int?)

object IgdbParse {
    private fun array(body: String): JSONArray? = try { JSONArray(body) } catch (e: JSONException) { null }
    private fun long(o: JSONObject, k: String): Long? = if (o.has(k) && !o.isNull(k)) (o.opt(k) as? Number)?.toLong() else null

    /** `external_games` rows (`fields uid,game.name`); `game` may also be a plain id. Null when the answer is not a list. */
    fun external(body: String): List<IgdbExternal>? {
        val a = array(body) ?: return null
        return List(a.length()) { a.optJSONObject(it) }.mapNotNull { o ->
            o ?: return@mapNotNull null
            val uid = o.opt("uid") as? String ?: return@mapNotNull null
            val g = o.opt("game")
            val id = when (g) { is JSONObject -> long(g, "id"); is Number -> g.toLong(); else -> null } ?: return@mapNotNull null
            if (id <= 0) null else IgdbExternal(uid, id, (g as? JSONObject)?.optString("name")?.takeIf { it.isNotBlank() })
        }
    }

    /** Search hits; null when the answer is not a list. */
    fun search(body: String): List<IgdbCandidate>? {
        val a = array(body) ?: return null
        return List(a.length()) { a.optJSONObject(it) }.mapNotNull { o ->
            o ?: return@mapNotNull null
            val id = long(o, "id")?.takeIf { it > 0 } ?: return@mapNotNull null
            val name = (o.opt("name") as? String)?.trim().orEmpty().ifEmpty { return@mapNotNull null }
            val date = long(o, "first_release_date")
            val plats = o.optJSONArray("platforms")?.let { p -> List(p.length()) { p.optInt(it, -1) }.filter { it >= 0 }.toSet() } ?: emptySet()
            val type = when (val t = o.opt("game_type")) { is Number -> t.toInt(); is JSONObject -> t.optInt("id", 0); else -> 0 }
            IgdbCandidate(id, name, date?.let { Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC).year }, plats, type, date != null, IgdbMeta.coverId(o))
        }
    }

    /** `games` rows as they came; null when the answer is not a list. */
    fun games(body: String): List<JSONObject>? {
        val a = array(body) ?: return null
        return List(a.length()) { a.optJSONObject(it) }.filterNotNull().filter { it.optLong("id", 0L) > 0 }
    }

    /** `game_time_to_beats` by game id. */
    fun timeToBeat(body: String): Map<Long, IgdbTtb>? {
        val a = array(body) ?: return null
        val out = HashMap<Long, IgdbTtb>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val id = long(o, "game_id") ?: continue
            fun sec(k: String) = (o.opt(k) as? Number)?.toInt()?.takeIf { it > 0 }
            out[id] = IgdbTtb(sec("hastily"), sec("normally"), sec("completely"), (o.opt("count") as? Number)?.toInt())
        }
        return out
    }

    /** `games` by slug: the first row's (id, name). */
    fun slug(body: String): Pair<Long, String?>? {
        val o = array(body)?.optJSONObject(0) ?: return null
        val id = long(o, "id")?.takeIf { it > 0 } ?: return null
        return id to (o.opt("name") as? String)?.takeIf { it.isNotBlank() }
    }
}

/** Our platform ids to IGDB's (`/v4/platforms`, looked up once on 2026-12-16 and kept here: no request at run time). */
object IgdbPlatforms {
    const val ANDROID = 34
    private val MAP = mapOf(
        "ps5" to setOf(167), "ps4" to setOf(48), "switch2" to setOf(508), "switch" to setOf(130),
        "xbox" to setOf(49, 169, 12), "ea" to setOf(6), "pc" to setOf(6), "steam" to setOf(6), "deck" to setOf(6), "mac" to setOf(14), "android" to setOf(ANDROID),
    )

    fun idsFor(platforms: Collection<String>): Set<Int> = platforms.flatMap { MAP[it].orEmpty() }.toSet()

    /** Short names of the platforms IGDB release dates are shown for; an unknown id is not shown. */
    val NAMES = mapOf(
        3 to "Linux", 4 to "N64", 5 to "Wii", 6 to "PC", 7 to "PS1", 8 to "PS2", 9 to "PS3", 11 to "Xbox", 12 to "Xbox 360", 13 to "DOS", 14 to "Mac", 18 to "NES", 19 to "SNES",
        20 to "DS", 21 to "GameCube", 22 to "GBC", 23 to "Dreamcast", 24 to "GBA", 29 to "Mega Drive", 33 to "Game Boy", 34 to "Android", 35 to "Game Gear", 37 to "3DS",
        38 to "PSP", 39 to "iOS", 41 to "Wii U", 46 to "Vita", 48 to "PS4", 49 to "Xbox One", 130 to "Switch", 137 to "New 3DS", 167 to "PS5", 169 to "Xbox Series X|S", 508 to "Switch 2",
    )
}

enum class IgdbConfidence { EXACT, NEAR, AMBIGUOUS, NONE }

class IgdbMatchResult(val game: IgdbCandidate?, val confidence: IgdbConfidence)

/**
 * Matching one of our game names to IGDB's search results, with the never-guess rules of [SgdbMatch]: a result is accepted only when it is the one whose name
 * equals ours after [SgdbMatch.normalise] (EXACT) or, failing that, after [SgdbMatch.loose] (NEAR). Only main games, standalone expansions, remakes, remasters,
 * expanded games and ports count ([IgdbApi.ACCEPTED_TYPES]); mods and fan projects never do, whatever their name. Several at the best level are narrowed
 * step by step, each step only when it leaves at least one: our release [year] when known, then overlap with our platforms ([platformIds]), then main
 * games over the other types, then games with a release date. One left is the match; more are AMBIGUOUS and give no match.
 */
object IgdbMatch {
    fun choose(name: String, year: Int?, platformIds: Set<Int>, candidates: List<IgdbCandidate>): IgdbMatchResult {
        val c = candidates.filter { it.type in IgdbApi.ACCEPTED_TYPES }.distinctBy { it.id }
        val n = SgdbMatch.normalise(name)
        if (n.isEmpty()) return IgdbMatchResult(null, IgdbConfidence.NONE)
        fun narrow(hits: List<IgdbCandidate>): List<IgdbCandidate> {
            var h = hits
            fun step(keep: (IgdbCandidate) -> Boolean) { if (h.size > 1) h = h.filter(keep).ifEmpty { h } }
            if (year != null) step { it.year == year }
            if (platformIds.isNotEmpty()) step { it.platforms.any { p -> p in platformIds } }
            step { it.type == 0 }
            step { it.dated }
            return h
        }
        fun level(pred: (IgdbCandidate) -> Boolean, conf: IgdbConfidence): IgdbMatchResult? {
            val hits = c.filter(pred)
            if (hits.isEmpty()) return null
            val h = narrow(hits)
            return if (h.size == 1) IgdbMatchResult(h[0], conf) else IgdbMatchResult(null, IgdbConfidence.AMBIGUOUS)
        }
        level({ SgdbMatch.normalise(it.name) == n }, IgdbConfidence.EXACT)?.let { return it }
        val l = SgdbMatch.loose(name)
        if (l.isNotEmpty()) level({ SgdbMatch.loose(it.name) == l }, IgdbConfidence.NEAR)?.let { return it }
        return IgdbMatchResult(null, IgdbConfidence.NONE)
    }

    /** The one IGDB game an external id points to, or null when it has none or points to several (then the name decides). */
    fun single(rows: List<IgdbExternal>): IgdbExternal? = rows.distinctBy { it.gameId }.singleOrNull()
}
