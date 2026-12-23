// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.db.SqlDb
import io.github.robhannan.playtracker.core.db.ReportQueries
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.igdb.*
import io.github.robhannan.playtracker.core.prefs.Prefs
import io.github.robhannan.playtracker.core.report.BulkPlayedView
import io.github.robhannan.playtracker.core.report.DiscoverView
import io.github.robhannan.playtracker.core.report.PlayedPlatforms
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.PlayedChoice
import io.github.robhannan.playtracker.core.report.WantToPlay
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** One IGDB request the person asked for ([IgdbPhase.ask]); the API suite supplies fixture answers. */
interface IgdbAsk {
    fun <T> ask(endpoint: String, query: String, parse: (String) -> T?): T
}

/** Only the collection job contacts IGDB. Opening Discover reads the last successful batches. */
object DiscoverStore {
    private const val CACHE = "discover"
    private const val HIDDEN = "discover_hidden"

    // The dialog can mark or dismiss titles outside the feeds. Only accept titles returned by IGDB.
    private val recent = linkedMapOf<Long, Discovery>()

    @Synchronized
    fun search(sql: SqlDb, hits: List<Discovery>): String {
        if (hits.isEmpty()) return ""
        for (hit in hits) {
            recent.remove(hit.id)
            recent[hit.id] = hit
        }
        while (recent.size > 60) recent.remove(recent.keys.first())
        val library = Db.libraryKeys(sql, hits.map { it.id }).toMutableMap()
        for (entry in Db.playedGames(sql).values) library.putIfAbsent(entry.igdbId, entry.pageKey)
        for (entry in Db.wantedGames(sql)) entry.igdbId?.let { library.putIfAbsent(it, entry.pageKey) }

        // Only title-match a game with no IGDB match on any of its aliases.
        val names = hits.filterNot { it.id in library }.map { WantToPlay.key(it.info.name) }.toSet()
        val unmatched = mutableMapOf<Int, Pair<String, KeyRef>>()
        if (names.isNotEmpty()) sql.rawQuery(
            "SELECT g.id, g.name, a.source, a.source_game_id FROM games g JOIN game_aliases a ON a.game_id=g.id " +
                "WHERE g.id NOT IN (SELECT k.game_id FROM game_aliases k JOIN igdb_game m " +
                "ON k.source=m.source AND k.source_game_id=m.source_game_id WHERE m.status='ok') " +
                "ORDER BY a.source, a.source_game_id", null,
        ).use { rows ->
            while (rows.moveToNext()) {
                val name = WantToPlay.key(rows.getString(1))
                if (name in names) unmatched.putIfAbsent(rows.getInt(0), name to KeyRef(rows.getString(2), rows.getString(3)))
            }
        }
        return DiscoverView.search(hits, library, unmatched.values.groupBy({ it.first }, { it.second }))
    }

    // Games the "Add played games" dialog showed. A save names only these, so every stored title and cover came from IGDB.
    private val offered = object : LinkedHashMap<Long, IgdbCandidate>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, IgdbCandidate>?) = size > 2000
    }

    private fun offer(games: Collection<IgdbCandidate>) = synchronized(offered) { for (g in games) { offered.remove(g.id); offered[g.id] = g } }

    private fun owned(sql: SqlDb, ids: List<Long>): Map<Long, String> {
        val out = HashMap<Long, String>()
        Db.libraryKeys(sql, ids.distinct()).keys.forEach { out[it] = "In library" }
        Db.playedGames(sql).keys.forEach { if (it in ids) out[it] = "Played" }
        return out
    }

    /** `POST /v1/played/bulk`: `browse` a platform's page, `match` pasted lines from `start` ([BulkPlayed.CHUNK] at a time), or `save` the ticked games. */
    fun bulk(c: Host, body: String): String = bulk(c.db, body, object : IgdbAsk {
        override fun <T> ask(endpoint: String, query: String, parse: (String) -> T?): T = IgdbPhase.ask(c, endpoint, query, parse)
    }, savedDetails = { IgdbPhase.savedDetails(c, it) })

    /** [bulk] with the IGDB request, the saved-details fetch, the clock and the decision ids supplied (the API suite's fixtures). */
    fun bulk(
        db: Db, body: String, igdb: IgdbAsk, savedDetails: (List<Long>) -> Unit,
        now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() },
    ): String {
        val request = runCatching { JSONObject(body) }.getOrNull() ?: throw InvalidObservation("Invalid request")
        when {
            request.has("browse") -> {
                val platform = request.optInt("browse", -1)
                val offset = request.optInt("offset", 0)
                val query = BulkPlayed.browseQuery(platform, offset, request.optString("filter").take(100))
                val games = igdb.ask("games", query, BulkPlayed::browseResults)
                offer(games)
                val html = BulkPlayedView.browse(games, platform, owned(db.readableDatabase, games.map { it.id }))
                val more = games.size >= BulkPlayed.PAGE && offset + BulkPlayed.PAGE <= BulkPlayed.MAX_OFFSET
                return JSONObject().put("html", html).put("more", more).toString()
            }
            request.has("match") -> {
                val default = request.optString("platform").toIntOrNull()?.also { if (it !in PlayedPlatforms.ids || it <= 0) throw InvalidObservation("Unknown platform") }
                val lines = BulkPlayed.parse(request.optString("match").take(40_000), default)
                if (lines.isEmpty()) throw InvalidObservation("Paste at least one game")
                val start = request.optInt("start", 0)
                if (start !in lines.indices) throw InvalidObservation("Invalid line")
                val chunk = lines.subList(start, minOf(lines.size, start + BulkPlayed.CHUNK))
                val results = igdb.ask("multiquery", BulkPlayed.matchQuery(chunk)) { BulkPlayed.matchResults(it, chunk) }
                offer(results.flatMap { it.candidates })
                val html = BulkPlayedView.matches(results, start, owned(db.readableDatabase, results.flatMap { r -> r.candidates.map { it.id } }))
                val next = start + chunk.size
                return JSONObject().put("html", html).put("total", lines.size).put("next", if (next < lines.size) next else JSONObject.NULL).toString()
            }
            request.has("save") -> {
                val saves = BulkPlayed.saves(request)
                val choices = saves.map { save ->
                    val game = synchronized(offered) { offered[save.id] } ?: throw InvalidObservation("A game is no longer available. Search again.")
                    PlayedChoice(save.id, game.name.take(WantToPlay.MAX_TITLE), true, game.coverId?.takeIf(IgdbMeta.imageId::matches), save.platforms)
                }
                val completed = saves.filter { it.completed }.map { it.id }.toSet()
                val stored = db.storePlayedMany(choices, completed, now, newId)
                // The page reloads after this answer: fetch the details the Library sorts and filters by now, not at the next hourly job.
                savedDetails(choices.map { it.igdbId })
                return JSONObject().put("stored", stored).toString()
            }
            else -> throw InvalidObservation("Invalid request")
        }
    }

    fun due(db: Db, day: LocalDate) = db.getState("discover_date")?.optString("day") != day.toString()

    private fun platforms(sql: SqlDb): Set<Int> {
        val names = mutableListOf<String>()
        sql.rawQuery("SELECT platform FROM lifetime_totals UNION SELECT platform FROM play_days", null).use {
            while (it.moveToNext()) names.add(it.getString(0))
        }
        return IgdbPlatforms.idsFor(names)
    }

    private fun tastes(sql: SqlDb): List<Taste> {
        val prefs = Db.prefsByKey(sql)
        if (prefs.isEmpty()) return emptyList()
        val groups = mutableMapOf<Int, MutableList<KeyRef>>()
        sql.rawQuery("SELECT game_id, source, source_game_id FROM game_aliases", null).use {
            while (it.moveToNext()) groups.getOrPut(it.getInt(0)) { mutableListOf() }.add(KeyRef(it.getString(1), it.getString(2)))
        }
        val ratings = groups.mapValues { (_, keys) -> Prefs.current(keys.flatMap { prefs[it].orEmpty() }) }
            .filterValues { it.favourite || it.rating in 1..2 || it.rating >= 4 }
        val manual = prefs.filterKeys { it.source == PlayedChoice.PAGE_SOURCE }.mapKeys { it.key.sourceGameId.toLong() }
            .mapValues { Prefs.current(it.value) }.filterValues { it.favourite || it.rating in 1..2 || it.rating >= 4 }
        val historical = mutableListOf<Taste>()
        if (manual.isNotEmpty()) {
            sql.rawQuery(
                "SELECT id, json FROM igdb_meta WHERE id IN (${manual.keys.joinToString(",")}) AND NOT EXISTS " +
                    "(SELECT 1 FROM igdb_game g JOIN game_aliases a ON a.source=g.source AND a.source_game_id=g.source_game_id " +
                    "WHERE g.status='ok' AND g.igdb_id=igdb_meta.id)", null,
            ).use { c ->
                while (c.moveToNext()) IgdbMeta.parse(c.getString(1))?.let { historical.add(Taste(it, manual.getValue(c.getLong(0)))) }
            }
        }
        if (ratings.isEmpty()) return historical
        val result = mutableMapOf<Int, Taste>()
        sql.rawQuery(
            "SELECT a.game_id, m.json FROM game_aliases a JOIN igdb_game g ON g.source=a.source AND g.source_game_id=a.source_game_id " +
                "JOIN igdb_meta m ON m.id=g.igdb_id WHERE g.status='ok' AND a.game_id IN (${ratings.keys.joinToString(",")}) " +
                "ORDER BY a.game_id, CASE WHEN g.how='user' THEN 0 ELSE 1 END, ${Db.IGDB_SOURCE_RANK}, g.source, g.source_game_id", null,
        ).use {
            while (it.moveToNext()) {
                val id = it.getInt(0)
                if (id !in result) IgdbMeta.parse(it.getString(1))?.let { info -> result[id] = Taste(info, ratings.getValue(id)) }
            }
        }
        return result.values + historical
    }

    fun refresh(db: Db, day: LocalDate, ask: (String, String) -> String?) {
        val cache = db.getState(CACHE) ?: JSONObject()
        val sql = db.readableDatabase
        Discover.refresh(cache, day, platforms(sql), tastes(sql), ask)
        db.putState(CACHE, cache)
        if (cache.optString("day") == day.toString()) db.putState("discover_date", JSONObject().put("day", day.toString()))
    }

    fun report(db: Db, body: String, configured: Boolean): String = report(db, body, configured, LocalDate.now(ZoneOffset.UTC))

    /** [report] on a given UTC day, clock and decision ids (the API suite's fixtures). */
    @Synchronized
    fun report(
        db: Db, body: String, configured: Boolean, today: LocalDate,
        now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() },
    ): String {
        val request = runCatching { JSONObject(body) }.getOrNull() ?: throw InvalidObservation("Invalid Discover request")
        if (request.has("editPlayed")) {
            val id = request.opt("editPlayed").toString().toLongOrNull() ?: throw InvalidObservation("Invalid game id")
            val entry = Db.playedGames(db.readableDatabase)[id] ?: throw InvalidObservation("Game is no longer marked as played")
            val selected = PlayedChoice.platforms(request)
            if (entry.platforms != selected) db.storePlayed(entry.copy(platforms = selected), now, newId)
            return ""
        }
        val hidden = db.getState(HIDDEN) ?: JSONObject()
        val cache = db.getState(CACHE) ?: JSONObject()
        val sql = db.readableDatabase
        val games = Discover.games(cache, platforms(sql))
        val played = Db.playedGames(sql).toMutableMap()
        if (request.has("played") || request.has("unplay")) {
            val mark = request.has("played")
            val id = request.opt(if (mark) "played" else "unplay").toString().toLongOrNull()
                ?: throw InvalidObservation("Invalid game id")
            if (mark && id !in played) {
                val game = games.find { it.id == id } ?: recent[id] ?: throw InvalidObservation("Game no longer available")
                val selected = if (request.has("platforms")) PlayedChoice.platforms(request) else emptySet()
                val choice = PlayedChoice(id, game.info.name, true, game.cover, selected)
                db.storePlayed(choice, now, newId)
                played[id] = choice
            } else if (!mark) {
                played.remove(id)?.let { db.storePlayed(it.copy(played = false), now, newId) }
            }
            // A preview opening the new game page does not need refreshed shelves.
            if (mark && request.optBoolean("open")) return ""
        } else if (request.has("dismiss")) {
            val id = request.opt("dismiss").toString().toLongOrNull()
            val game = games.find { it.id == id } ?: recent[id] ?: throw InvalidObservation("Game no longer available")
            hidden.put(game.id.toString(), game.info.name)
            db.putState(HIDDEN, hidden)
        } else if (request.has("restore")) {
            hidden.remove(request.optString("restore"))
            db.putState(HIDDEN, hidden)
        }
        val ids = mutableSetOf<Long>()
        val names = mutableSetOf<String>()
        sql.rawQuery("SELECT DISTINCT igdb_id FROM igdb_game WHERE status='ok'", null).use {
            while (it.moveToNext()) ids.add(it.getLong(0))
        }
        sql.rawQuery("SELECT name FROM games", null).use {
            while (it.moveToNext()) names.add(WantToPlay.key(it.getString(0)))
        }
        ReportQueries.hiddenGames(sql).forEach { names.add(WantToPlay.key(it.name)) }
        Db.wantedGames(sql).forEach { it.igdbId?.let(ids::add); names.add(WantToPlay.key(it.title)) }
        val available = games.filterNot { it.id in ids || WantToPlay.key(it.info.name) in names || hidden.has(it.id.toString()) }
        return DiscoverView.render(cache, available, tastes(sql), hidden, today, configured, played.mapValues { it.value.title })
    }
}
