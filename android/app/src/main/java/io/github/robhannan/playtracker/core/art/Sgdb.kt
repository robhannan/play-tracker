package io.github.robhannan.playtracker.core.art

import io.github.robhannan.playtracker.core.HttpRequest
import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.HttpResult
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ArtRef
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Locale
import io.github.robhannan.playtracker.core.report.WebScripts

/**
 * SteamGridDB (steamgriddb.com/api/v2, Bearer key `steamgriddb.apikey`), the primary artwork source for every game (no `android.*`).
 * Requests and answers as seen on 2026-12-15 (see "Game artwork" in docs/PLAN.md section 8). The app never downloads an image: it stores the
 * address of SteamGridDB's `thumb` and the page's browser loads it.
 */
object SgdbApi {
    const val BASE = "https://www.steamgriddb.com/api/v2"

    /** `GET /games/steam/{appid}` -> `{"success":true,"data":{"id","name","release_date"?,"types":["steam"],"verified"}}`; 404 `{"success":false,"errors":["Game not found"]}`. */
    fun steamGame(appId: String) = "$BASE/games/steam/${appId.filter { it.isDigit() }}"

    /** `GET /search/autocomplete/{term}` -> `{"success":true,"data":[{id,name,types,verified,release_date?}, ...]}` (about 10, most relevant first; `[]` when nothing). */
    fun search(term: String) = "$BASE/search/autocomplete/" + URLEncoder.encode(cleanTerm(term), "UTF-8").replace("+", "%20")

    /** Posters ("grids") of a game: 600x900 (the Steam library size) or its 342x482 / 660x930 siblings, static only, no nsfw or humor, 8 at most (the default order is by score). */
    fun grids(id: Long) = "$BASE/grids/game/$id?dimensions=600x900,342x482,660x930&types=static&nsfw=false&humor=false&limit=8"
    fun landscape(id: Long) = "$BASE/grids/game/$id?dimensions=920x430,460x215&types=static&nsfw=false&humor=false&limit=8"
    fun heroes(id: Long) = "$BASE/heroes/game/$id?types=static&nsfw=false&humor=false&limit=8"
    fun logos(id: Long) = "$BASE/logos/game/$id?types=static&nsfw=false&humor=false&limit=8"

    /** Icons: square, static, no nsfw or humor, 8 at most; PNG or ICO (the pick prefers PNG), so no `mimes` filter that could hide a game's only icon. One small request per game. */
    fun icons(id: Long) = "$BASE/icons/game/$id?types=static&nsfw=false&humor=false&limit=8"

    fun images(role: ArtRole, id: Long) = when (role) { ArtRole.POSTER -> grids(id); ArtRole.BACKDROP -> heroes(id); ArtRole.LOGO -> logos(id); ArtRole.ICON -> icons(id); ArtRole.LANDSCAPE -> landscape(id) }

    /** A search term as the API takes it in a path: no trademark signs, no characters that mean something in a path, at most 100 characters. */
    fun cleanTerm(name: String): String =
        name.replace(Regex("[™®©/\\\\?#%]"), " ").replace(Regex("\\s+"), " ").trim().take(100)
}

/**
 * A SteamGridDB game id as the user gives it: digits, or an address like https://www.steamgriddb.com/game/5532594 (optionally with a slug, query or
 * fragment after the id). [JS] is the same rule for the page, so the form can say "not an id" without a round trip; the server parses again.
 */
object SgdbId {
    const val MAX_DIGITS = 10
    private val DIGITS = Regex("\\d{1,$MAX_DIGITS}")
    private val URL = Regex("(?i)(?:https?://)?(?:www\\.)?steamgriddb\\.com/game/(\\d{1,$MAX_DIGITS})(?:[/?#].*)?")

    fun fromLong(v: Long): Long? = v.takeIf { it in 1..9_999_999_999L }

    fun parse(text: String): Long? {
        val t = text.trim()
        val digits = if (DIGITS.matches(t)) t else URL.matchEntire(t)?.groupValues?.get(1) ?: return null
        return digits.toLongOrNull()?.let(::fromLong)
    }

    /** `function sgid(s)` returning the id as a number, or 0. Kept in step with [parse] (SgdbTest checks the pattern text). */
    /** The page script: `src/main/ts/sgdb-id.ts`, compiled by `tsc` at build time. */
    val JS: String get() = WebScripts.SGDB_ID

    fun searchUrl(name: String) = "https://www.steamgriddb.com/search/grids?term=" + java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
    fun gameUrl(id: Long) = "https://www.steamgriddb.com/game/$id"
}

data class SgdbGame(val id: Long, val name: String, val year: Int?, val verified: Boolean)

/** One grid, hero or logo of the API (author, notes, votes and ids are left out). [thumb] is the small copy on the same CDN. */
data class SgdbImage(
    val url: String, val thumb: String?, val width: Int, val height: Int, val style: String, val mime: String,
    val epilepsy: Boolean, val nsfw: Boolean, val humor: Boolean,
)

object SgdbParse {
    private fun year(epoch: Long?): Int? = epoch?.let { java.time.Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC).year }

    private fun game(o: JSONObject): SgdbGame? {
        val id = o.optLong("id", 0L)
        val name = (o.opt("name") as? String)?.trim().orEmpty()
        if (id <= 0 || name.isEmpty()) return null
        return SgdbGame(id, name, year(if (o.has("release_date") && !o.isNull("release_date")) o.optLong("release_date") else null), o.optBoolean("verified", false))
    }

    private fun root(body: String): JSONObject? =
        try { JSONObject(body).takeIf { it.optBoolean("success", false) } } catch (e: JSONException) { null }

    /** `games/steam/{id}`: the game, or null when the answer is not a success. */
    fun game(body: String): SgdbGame? = root(body)?.optJSONObject("data")?.let(::game)

    /** `search/autocomplete`: the candidates (null when the answer is not a success, an empty list when nothing matched). */
    fun search(body: String): List<SgdbGame>? {
        val a = root(body)?.optJSONArray("data") ?: return null
        return List(a.length()) { a.optJSONObject(it) }.mapNotNull { it?.let(::game) }
    }

    /** `grids|heroes|logos/game/{id}`: the images (null when the answer is not a success). */
    fun images(body: String): List<SgdbImage>? {
        val a: JSONArray = root(body)?.optJSONArray("data") ?: return null
        return List(a.length()) { a.optJSONObject(it) }.mapNotNull { o ->
            o ?: return@mapNotNull null
            val url = o.opt("url") as? String ?: return@mapNotNull null
            SgdbImage(
                url, (o.opt("thumb") as? String)?.ifEmpty { null }, o.optInt("width", 0), o.optInt("height", 0), o.optString("style", ""), o.optString("mime", ""),
                o.optBoolean("epilepsy", false), o.optBoolean("nsfw", false), o.optBoolean("humor", false),
            )
        }
    }
}

/** How sure a name match is. Only [EXACT] and [NEAR] are accepted; the rest is stored as "none" and checked again in 30 days. */
enum class Confidence { EXACT, NEAR, AMBIGUOUS, NONE }

class SgdbMatchResult(val game: SgdbGame?, val confidence: Confidence)

/**
 * Matching one of our game names to SteamGridDB's search results. Never guesses: a result is accepted only when it is the one result whose name equals ours
 * after [normalise] (EXACT) or, failing that, after [loose] (NEAR: edition and platform words and a leading "The" ignored). Two different results at the best
 * level are ambiguous (a release [year] of ours breaks the tie when it is known and only one result has it) and give no match.
 */
object SgdbMatch {
    fun normalise(s: String): String {
        var t = s.replace(Regex("[™®©]"), "")
        t = Normalizer.normalize(t, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "")
        t = t.lowercase(Locale.ROOT).replace("&", " and ").replace(Regex("['’`]"), "")
        t = t.replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        return t
    }

    private val EDITION = Regex("\\b(standard|deluxe|digital deluxe|digital|ultimate|complete|definitive|game of the year|goty|gold|premium|special|anniversary|launch|collectors|enhanced|directors cut|remastered) edition\\b")
    private val PLATFORM = "(nintendo switch 2|nintendo switch|switch 2|switch|ps5|ps4|playstation 5|playstation 4|xbox series x s|xbox series x|xbox one|xbox|pc|windows|steam)"
    private val PLATFORM_ED = Regex("\\b$PLATFORM (edition|version)\\b")
    private val PLATFORM_TAIL = Regex("\\b((for|on) )?$PLATFORM$")

    /** [normalise] without edition and platform words and without a leading "the". */
    fun loose(s: String): String {
        var t = normalise(s)
        t = EDITION.replace(t, " "); t = PLATFORM_ED.replace(t, " ")
        t = t.replace(Regex("\\s+"), " ").trim()
        PLATFORM_TAIL.find(t)?.takeIf { it.range.first > 0 }?.let { t = t.removeRange(it.range).trim() }
        t = t.removePrefix("the ").trim()
        return t
    }

    fun choose(name: String, year: Int?, candidates: List<SgdbGame>): SgdbMatchResult {
        val c = candidates.distinctBy { it.id }
        val n = normalise(name)
        if (n.isEmpty()) return SgdbMatchResult(null, Confidence.NONE)
        fun level(pred: (SgdbGame) -> Boolean, conf: Confidence): SgdbMatchResult? {
            var hits = c.filter(pred)
            if (hits.isEmpty()) return null
            if (hits.size > 1 && year != null) hits = hits.filter { it.year == year }.ifEmpty { hits }
            return if (hits.size == 1) SgdbMatchResult(hits[0], conf) else SgdbMatchResult(null, Confidence.AMBIGUOUS)
        }
        level({ normalise(it.name) == n }, Confidence.EXACT)?.let { return it }
        val l = loose(name)
        if (l.isNotEmpty()) level({ loose(it.name) == l }, Confidence.NEAR)?.let { return it }
        return SgdbMatchResult(null, Confidence.NONE)
    }
}

/**
 * What is stored for one chosen image: the address (SteamGridDB's thumb), its shape and its original size (the ratio matters, the pixels are the full image's).
 * [full] is the full image's address, kept for posters only (the game page's big poster; the 267x400 thumb looks soft there); "" when it is not on an
 * allowed host, null for the other roles.
 */
data class SgdbStored(val url: String, val shape: ArtShape, val width: Int, val height: Int, val full: String? = null)

/** Choosing one image of a few: the API's own order (by score) is kept; these rules only filter out the unsuitable and rank styles. */
object SgdbPick {
    private fun ok(i: SgdbImage) = !i.epilepsy && !i.nsfw && !i.humor && i.width > 0 && i.height > 0 && ArtUrls.normalize(i.thumb ?: i.url) != null

    private fun stored(i: SgdbImage, role: ArtRole): SgdbStored =
        SgdbStored(
            ArtUrls.normalize(i.thumb ?: i.url)!!, if (role == ArtRole.LOGO) ArtShape.LANDSCAPE else ArtShape.of(i.width, i.height), i.width, i.height,
            if (role == ArtRole.POSTER) ArtUrls.normalize(i.url) ?: "" else null,
        )

    /** The poster stored as [thumb], if it is still in [items] (so a backfill of its full address keeps the same picture). */
    fun samePoster(items: List<SgdbImage>, thumb: String): SgdbStored? =
        items.firstOrNull { ok(it) && ArtUrls.normalize(it.thumb ?: it.url) == thumb }?.let { stored(it, ArtRole.POSTER) }

    private fun <T> firstBy(items: List<T>, rank: (T) -> Int): T? = items.withIndex().minWithOrNull(compareBy({ rank(it.value) }, { it.index }))?.value

    /** Portrait grids (about 2:3); the plain "alternate" art first, textless "no_logo" last. */
    fun poster(items: List<SgdbImage>): SgdbStored? =
        firstBy(items.filter { ok(it) && it.height * 10 >= it.width * 13 && it.height * 10 <= it.width * 17 }) {
            when (it.style) { "alternate" -> 0; "no_logo" -> 2; else -> 1 }
        }?.let { stored(it, ArtRole.POSTER) }

    private fun landscapes(items: List<SgdbImage>) = items.filter {
        ok(it) && ((it.width == 920 && it.height == 430) || (it.width == 460 && it.height == 215))
    }

    /** Reuse each role's normal filters, including PNG previews for ICO files. */
    fun options(id: Long, role: ArtRole, items: List<SgdbImage>): List<ImageChoice> =
        items.mapNotNull { item ->
            val stored = pick(role, listOf(item)) ?: return@mapNotNull null
            val ref = ArtRef(stored.url, stored.width, stored.height, stored.full?.ifEmpty { null })
            ImageChoice.forImage(id, role, ref)
        }.distinctBy { it.ref?.src }.take(8)

    /** Prefer a titled grid, then the larger size, retaining score order for ties. */
    fun landscape(items: List<SgdbImage>): SgdbStored? =
        firstBy(landscapes(items)) {
            (if (it.style == "no_logo") 2 else 0) + (if (it.width == 920) 0 else 1)
        }?.let { stored(it, ArtRole.LANDSCAPE) }

    /** Wide heroes (at least 2:1). */
    fun backdrop(items: List<SgdbImage>): SgdbStored? =
        items.firstOrNull { ok(it) && it.width >= it.height * 2 }?.let { stored(it, ArtRole.BACKDROP) }

    /**
     * Logos about 1.5:1 to 8:1 first (the heading shows one at most 280x90), then any; the official ones first, black ones last (the detail band is dark).
     * A logo's thumb is a PNG with its alpha, 500 px wide or so.
     */
    fun logo(items: List<SgdbImage>): SgdbStored? {
        val good = items.filter { ok(it) && it.mime != "image/jpeg" }
        val wide = good.filter { it.width * 2 >= it.height * 3 && it.width <= it.height * 8 }
        return firstBy(wide.ifEmpty { good }) { when (it.style) { "official" -> 0; "black" -> 3; "white" -> 2; else -> 1 } }?.let { stored(it, ArtRole.LOGO) }
    }

    /**
     * Icons. Real answers (checked 16 Dec 2026, Portal 2): PNG icons are 512 to 1024 px squares with an `icon_thumb` PNG; ICO icons report 0 x 0 but carry
     * a PNG thumb (`…/32/256x256.png`), and the game's own "official" icon is often only an ICO. So an ICO counts (as a 256 px square) when it has a PNG
     * thumb. Order: the official style first (the game's real icon), then PNG over ICO, then the API's order. The stored address is always the thumb.
     */
    fun icon(items: List<SgdbImage>): SgdbStored? {
        val sq = items.mapNotNull { i ->
            val pngThumb = (i.thumb ?: i.url).lowercase().endsWith(".png")   // what gets stored is the thumb, else the image itself
            val sized = if (i.width <= 0 && i.height <= 0 && pngThumb) i.copy(width = 256, height = 256) else i
            sized.takeIf { ok(it) && pngThumb && it.width >= 24 && it.height * 10 >= it.width * 9 && it.height * 10 <= it.width * 11 }
        }
        return firstBy(sq) { (if (it.style == "official") 0 else 10) + (if (it.mime == "image/png") 0 else 1) }?.let { stored(it, ArtRole.ICON) }
    }

    fun pick(role: ArtRole, items: List<SgdbImage>): SgdbStored? = when (role) { ArtRole.POSTER -> poster(items); ArtRole.BACKDROP -> backdrop(items); ArtRole.LOGO -> logo(items); ArtRole.ICON -> icon(items); ArtRole.LANDSCAPE -> landscape(items) }
}

/** The stored match for a game's key (`sgdb_game`), as the planner sees it. */
data class SgdbMatchRow(val status: ArtStatus, val sgdbId: Long?, val name: String?, val tries: Int = 0, val nextTry: String? = null, val how: String? = null) {
    /** Set by the user on the game page: never matched again or overwritten by the automatic matching. */
    val byUser: Boolean get() = how == "user"
}

/**
 * The stored SteamGridDB image state for one role (`art`, origin sgdb). [url] is the stored address; [needsFull] marks an `ok` poster stored before
 * schema 19, which has no full-size address yet (the planner backfills it).
 */
data class SgdbRoleRow(val status: ArtStatus, val tries: Int = 0, val nextTry: String? = null, val url: String? = null, val needsFull: Boolean = false)

/**
 * One merged game as the SteamGridDB phase sees it. [key] is the key the rows are stored under (the match row's key if there is one, else the
 * game's best key). [steamAppId] is set when the game has a Steam key. [lastPlayed] is a local date `YYYY-MM-DD` or null.
 */
data class SgdbGameIn(
    val key: KeyRef, val name: String, val steamAppId: String?, val lastPlayed: String?, val match: SgdbMatchRow?, val roles: Map<ArtRole, SgdbRoleRow> = emptyMap(),
    val detailOnly: Boolean = false, val releaseYear: Int? = null,
)

sealed class SgdbTask {
    abstract val game: SgdbGameIn
    data class Resolve(override val game: SgdbGameIn) : SgdbTask()
    /** [backfill]: the role is already `ok` and only its full-size address is missing (see [SgdbRoleRow.needsFull]). */
    data class Fetch(override val game: SgdbGameIn, val role: ArtRole, val backfill: Boolean = false) : SgdbTask()
}

object SgdbPlanner {
    val RECENT: Duration = Duration.ofDays(30)
    val ACTIVE: Duration = Duration.ofDays(365)
    val NONE_RETRY: Duration = Duration.ofDays(30)

    /** After a failure: 2 h, 4 h, 8 h ... capped at a week. */
    fun backoff(tries: Int): Duration = Duration.ofHours(2L shl minOf(maxOf(tries - 1, 0), 8)).let { if (it > Duration.ofDays(7)) Duration.ofDays(7) else it }

    private fun daysSince(lastPlayed: String?, now: Instant): Long? {
        val d = try { java.time.LocalDate.parse(lastPlayed ?: return null) } catch (e: DateTimeParseException) { return null }
        return now.atZone(ZoneOffset.UTC).toLocalDate().toEpochDay() - d.toEpochDay()
    }

    private fun waitOver(next: String?, now: Instant): Boolean {
        val t = next?.let { try { Instant.parse(it) } catch (e: DateTimeParseException) { null } } ?: return true
        return !t.isAfter(now)
    }

    private fun tier(role: ArtRole, age: Long?): Int? {
        val recent = age != null && age <= RECENT.toDays()
        val active = age != null && age <= ACTIVE.toDays()
        if (role != ArtRole.POSTER && role != ArtRole.LANDSCAPE && !active) return null
        return (if (recent) 0 else 4) + when (role) { ArtRole.POSTER -> 0; ArtRole.LOGO -> 1; ArtRole.BACKDROP -> 2; ArtRole.ICON -> 3; ArtRole.LANDSCAPE -> 0 }
    }

    /**
     * The work for this run, in order: games played in the last 30 days first (poster, then logo, then backdrop), then the others; most recently played
     * first within a tier. Backdrops, logos and icons only for games played in the last 365 days; icons in their own group before landscape grids, so back-filling the icons of games matched earlier never delays a new game's match or poster. A game needs a [SgdbTask.Resolve] (once, ahead of its first
     * image) unless it has an `ok` match; one the user cleared, one with a "none" or failed match still waiting, and images that are `ok` or waiting are skipped.
     * The runner stops at its own caps, so the list is not cut here beyond [max].
     */
    fun plan(games: List<SgdbGameIn>, now: Instant, max: Int = 200): List<SgdbTask> {
        data class Item(val group: Int, val tier: Int, val last: String, val order: Int, val task: SgdbTask)
        val items = ArrayList<Item>()
        for (g in games) {
            val m = g.match
            if (m?.status == ArtStatus.CLEARED) continue
            val resolved = m?.status == ArtStatus.OK && m.sgdbId != null
            // The user's own match is never looked up again: a failed one (SteamGridDB said 404) waits for the user to pick another.
            if (!resolved && m != null && (m.byUser || !waitOver(m.nextTry, now))) continue
            val pinned = resolved && m!!.byUser
            // Games with a match and missing images come before any matching work (the user's pins first), so a pin is fetched on the very next run.
            val group = if (pinned) 0 else if (resolved) 1 else 2
            // Fill missing grids for every age, newest plays first, using the remaining hourly budget.
            val age = if (pinned) 0L else daysSince(g.lastPlayed, now)
            var firstTier: Int? = null
            for (role in ArtRole.entries) {
                // Saved games have no play date and only need the images used on the detail page.
                if (g.detailOnly && (role == ArtRole.ICON || role == ArtRole.LANDSCAPE)) continue
                val t = tier(role, if (g.detailOnly) 0L else age) ?: continue
                val r = g.roles[role]
                if (resolved && r?.status == ArtStatus.OK && r.needsFull) {
                    // Last of all: a poster that is already shown, only missing its full-size address (one grids request, the same picture kept).
                    items.add(Item(5, t, g.lastPlayed ?: "", 1, SgdbTask.Fetch(g, role, backfill = true)))
                    continue
                }
                if (r != null && (r.status == ArtStatus.OK || (r.status != ArtStatus.CLEARED && !waitOver(r.nextTry, now)))) continue
                val priority = when (role) {
                    ArtRole.ICON -> 3
                    ArtRole.LANDSCAPE -> 4
                    else -> group
                }
                items.add(Item(priority, t, g.lastPlayed ?: "", 1, SgdbTask.Fetch(g, role)))
                if (role != ArtRole.ICON) firstTier = minOf(firstTier ?: t, t)
            }
            if (!resolved && firstTier != null) items.add(Item(group, firstTier, g.lastPlayed ?: "", 0, SgdbTask.Resolve(g)))
        }
        return items.sortedWith(
            compareBy<Item> { it.group }.thenBy { it.tier }.thenByDescending { it.last }.thenBy { it.task.game.key.source }.thenBy { it.task.game.key.sourceGameId }.thenBy { it.order }
                .thenBy { (it.task as? SgdbTask.Fetch)?.role?.ordinal ?: -1 },
        ).take(max).map { it.task }
    }
}

/** One run's caps: requests, response bytes (decompressed, an upper bound of what crossed the wire), time. */
class SgdbLimits(val maxRequests: Int = 40, val maxBytes: Long = 200_000, val maxMs: Long = 20_000, private val clock: () -> Long = { System.currentTimeMillis() }) {
    private val started = clock()
    var requests = 0; private set
    var bytes = 0L; private set
    fun allows(): Boolean = requests < maxRequests && bytes < maxBytes && clock() - started < maxMs
    fun spent(responseBytes: Int) { requests++; bytes += responseBytes }

    companion object {
        /** The run's byte cap when the job has already received [rxSoFar] bytes: what is left under 0.95 MB of the whole run, at most 200 KB. */
        fun bytesFor(rxSoFar: Long, runCap: Long = 950_000, own: Long = 200_000): Long = minOf(own, maxOf(0L, runCap - maxOf(0L, rxSoFar)))
    }
}

/** What to store after a run. */
sealed class SgdbWrite {
    abstract val key: KeyRef
    data class Match(override val key: KeyRef, val status: ArtStatus, val sgdbId: Long?, val name: String?, val how: String, val tries: Int, val nextTry: String?, val at: String) : SgdbWrite()
    data class Art(override val key: KeyRef, val role: ArtRole, val status: ArtStatus, val stored: SgdbStored?, val tries: Int, val nextTry: String?, val at: String) : SgdbWrite()
    /** Only the full-size address of an `ok` image ("" when there is none to be had, so it is not asked for again). */
    data class Full(override val key: KeyRef, val role: ArtRole, val full: String, val at: String) : SgdbWrite()
}

/** [error] is a safe message (no key, no URL) or null; [blockUntil] asks the job to stay away until then (bad key, rate limit). */
class SgdbOutcome(val writes: List<SgdbWrite>, val requests: Int, val bytes: Long, val error: String?, val blockUntil: String?, val notes: List<String>) {
    val images: Int get() = writes.count { it is SgdbWrite.Art && it.status == ArtStatus.OK }
    val matched: Int get() = writes.count { it is SgdbWrite.Match && it.status == ArtStatus.OK }
}

object SgdbRun {
    const val KEY_REJECTED = "steamgriddb key rejected"
    const val GAP_MS = 300L
    val KEY_BLOCK: Duration = Duration.ofHours(12)
    val LIMIT_BLOCK_MIN: Duration = Duration.ofMinutes(15)

    private sealed class Reply {
        class Body(val text: String) : Reply()
        object NotFound : Reply()
        class Server(val status: Int) : Reply()
        class Bad(val status: Int) : Reply()
        object Rejected : Reply()
        class Limited(val retrySeconds: Long?) : Reply()
        class Net(val what: String) : Reply()
    }

    private class Stop(val error: String, val blockUntil: String?) : Exception()

    /**
     * Works through [plan] within [limits]. Requests are at least [GAP_MS] apart (the Http layer spaces them). A 401 or 403 (bad key) ends the run and asks for a
     * 12 h break; a 429 ends it and asks for a break of at least 15 minutes (or Retry-After); two server errors in a row end it; a network error ends it
     * without recording anything. A failed item is recorded with a backoff, a "none" with a 30 day wait. The key is only ever sent in the Authorization header.
     */
    fun run(http: Http, key: String, plan: List<SgdbTask>, now: Instant, limits: SgdbLimits = SgdbLimits(),
            onOptions: ((List<ImageChoice>) -> Unit)? = null): SgdbOutcome {
        val writes = ArrayList<SgdbWrite>()
        val notes = ArrayList<String>()
        val ids = HashMap<KeyRef, Long?>()          // resolved this run or stored; null = known not to resolve this run
        var serverErrors = 0
        var error: String? = null
        var blockUntil: String? = null
        val at = now.iso()

        fun call(url: String): Reply {
            val res = http.request(HttpRequest(url, headers = mapOf("Authorization" to "Bearer $key", "Accept" to "application/json"), minSpacingMs = GAP_MS, timeoutMs = 8_000))
            return when (res) {
                is HttpResult.Ok -> { limits.spent(res.body.length); serverErrors = 0; Reply.Body(res.body) }
                is HttpResult.RateLimited -> { limits.spent(0); Reply.Limited(res.retryAfterSeconds) }
                is HttpResult.NetworkError -> { limits.spent(0); Reply.Net(res.what) }
                is HttpResult.Failure -> { limits.spent(res.body.length); when {
                    res.status == 401 || res.status == 403 -> Reply.Rejected
                    res.status == 404 -> Reply.NotFound
                    res.status >= 500 -> Reply.Server(res.status)
                    else -> Reply.Bad(res.status)
                } }
            }
        }

        /** Turns an error reply into a stop (or null when the item should just be recorded as failed). */
        fun stopFor(r: Reply): Stop? = when (r) {
            is Reply.Rejected -> Stop(KEY_REJECTED, now.plus(KEY_BLOCK).toString())
            is Reply.Limited -> Stop("steamgriddb rate limited (429)", now.plus(maxOf(LIMIT_BLOCK_MIN, Duration.ofSeconds(r.retrySeconds ?: 0L))).toString())
            is Reply.Net -> Stop("steamgriddb network error (${r.what})", null)
            is Reply.Server -> { serverErrors++; if (serverErrors >= 2) Stop("steamgriddb server error (HTTP ${r.status})", null) else null }
            else -> null
        }

        fun failedMatch(g: SgdbGameIn) {
            val tries = (g.match?.tries ?: 0) + 1
            writes.add(SgdbWrite.Match(g.key, ArtStatus.FAILED, null, null, "failed", tries, now.plus(SgdbPlanner.backoff(tries)).toString(), at))
            ids[g.key] = null
        }

        try {
            for (t in plan) {
                if (!limits.allows()) { notes.add("budget reached"); break }
                val g = t.game
                when (t) {
                    is SgdbTask.Resolve -> {
                        var done = false
                        if (g.steamAppId != null) {
                            val r = call(SgdbApi.steamGame(g.steamAppId))
                            stopFor(r)?.let { throw it }
                            if (r is Reply.Body) {
                                val game = SgdbParse.game(r.text)
                                if (game != null) {
                                    writes.add(SgdbWrite.Match(g.key, ArtStatus.OK, game.id, game.name, "steam", 0, null, at)); ids[g.key] = game.id; done = true
                                } else { failedMatch(g); done = true }
                            } else if (r !is Reply.NotFound) { failedMatch(g); done = true }
                        }
                        if (!done) {
                            if (!limits.allows()) { notes.add("budget reached"); break }
                            val title = g.key.catalogueTitle(g.name)
                            val r = call(SgdbApi.search(title))
                            stopFor(r)?.let { throw it }
                            val list = (r as? Reply.Body)?.let { SgdbParse.search(it.text) }
                            if (list == null) failedMatch(g)
                            else {
                                val m = SgdbMatch.choose(title, g.releaseYear, list)
                                when (m.confidence) {
                                    Confidence.EXACT, Confidence.NEAR -> {
                                        writes.add(SgdbWrite.Match(g.key, ArtStatus.OK, m.game!!.id, m.game.name, m.confidence.name.lowercase(), 0, null, at)); ids[g.key] = m.game.id
                                    }
                                    else -> {
                                        writes.add(SgdbWrite.Match(g.key, ArtStatus.NONE, null, null, m.confidence.name.lowercase(), 0, now.plus(SgdbPlanner.NONE_RETRY).toString(), at)); ids[g.key] = null
                                    }
                                }
                            }
                        }
                    }
                    is SgdbTask.Fetch -> {
                        val id = if (ids.containsKey(g.key)) ids[g.key] else g.match?.takeIf { it.status == ArtStatus.OK }?.sgdbId
                        if (id == null) continue
                        val r = call(SgdbApi.images(t.role, id))
                        stopFor(r)?.let { throw it }
                        val tries = (g.roles[t.role]?.tries ?: 0) + 1
                        val list = (r as? Reply.Body)?.let { SgdbParse.images(it.text) }
                        if (list != null) onOptions?.invoke(SgdbPick.options(id, t.role, list))
                        if (t.backfill) {
                            // Never drops the poster in use: the same picture gets its full address, else a fresh pick replaces it, else it stays as it is.
                            // A server or other HTTP error writes nothing, so the next run asks again; a 404 or a bad body settles it ("").
                            if (r !is Reply.Body && r !is Reply.NotFound) continue
                            val same = list?.let { l -> g.roles[t.role]?.url?.let { SgdbPick.samePoster(l, it) } }
                            val fresh = if (same == null && list != null) SgdbPick.pick(t.role, list) else null
                            writes.add(when {
                                same != null -> SgdbWrite.Full(g.key, t.role, same.full ?: "", at)
                                fresh != null -> SgdbWrite.Art(g.key, t.role, ArtStatus.OK, fresh, 0, null, at)
                                else -> SgdbWrite.Full(g.key, t.role, "", at)
                            })
                            continue
                        }
                        when {
                            r is Reply.NotFound && g.match?.byUser == true -> {
                                // The id the user gave does not exist: say so once and stop asking (only the user can change it).
                                writes.add(SgdbWrite.Match(g.key, ArtStatus.FAILED, id, g.match.name, "user", (g.match.tries) + 1, null, at)); ids[g.key] = null
                            }
                            r is Reply.NotFound -> writes.add(SgdbWrite.Art(g.key, t.role, ArtStatus.NONE, null, 0, now.plus(SgdbPlanner.NONE_RETRY).toString(), at))
                            list == null -> writes.add(SgdbWrite.Art(g.key, t.role, ArtStatus.FAILED, null, tries, now.plus(SgdbPlanner.backoff(tries)).toString(), at))
                            else -> {
                                val s = SgdbPick.pick(t.role, list)
                                writes.add(
                                    if (s != null) SgdbWrite.Art(g.key, t.role, ArtStatus.OK, s, 0, null, at)
                                    else SgdbWrite.Art(g.key, t.role, ArtStatus.NONE, null, 0, now.plus(SgdbPlanner.NONE_RETRY).toString(), at),
                                )
                            }
                        }
                    }
                }
            }
        } catch (s: Stop) {
            error = s.error; blockUntil = s.blockUntil
        }
        return SgdbOutcome(writes, limits.requests, limits.bytes, error, blockUntil, notes)
    }
}
