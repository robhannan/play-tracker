package io.github.robhannan.playtracker.android

import android.database.sqlite.SQLiteDatabase
import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.igdb.*
import io.github.robhannan.playtracker.core.prefs.Prefs
import io.github.robhannan.playtracker.core.report.DiscoverView
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.PlayedChoice
import io.github.robhannan.playtracker.core.report.WantToPlay
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneOffset

/** Only the collection job contacts IGDB. Opening Discover reads the last successful batches. */
internal object DiscoverStore {
    private const val CACHE = "discover"
    private const val HIDDEN = "discover_hidden"

    // The dialog can mark or dismiss titles outside the feeds. Only accept titles returned by IGDB.
    private val recent = linkedMapOf<Long, Discovery>()

    @Synchronized
    fun search(sql: SQLiteDatabase, hits: List<Discovery>): String {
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

    fun due(db: Db, day: LocalDate) = db.getState("discover_date")?.optString("day") != day.toString()

    private fun platforms(sql: SQLiteDatabase): Set<Int> {
        val names = mutableListOf<String>()
        sql.rawQuery("SELECT platform FROM lifetime_totals UNION SELECT platform FROM play_days", null).use {
            while (it.moveToNext()) names.add(it.getString(0))
        }
        return IgdbPlatforms.idsFor(names)
    }

    private fun tastes(sql: SQLiteDatabase): List<Taste> {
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

    @Synchronized
    fun report(db: Db, body: String, configured: Boolean): String {
        val request = runCatching { JSONObject(body) }.getOrNull() ?: throw InvalidObservation("Invalid Discover request")
        if (request.has("editPlayed")) {
            val id = request.opt("editPlayed").toString().toLongOrNull() ?: throw InvalidObservation("Invalid game id")
            val entry = Db.playedGames(db.readableDatabase)[id] ?: throw InvalidObservation("Game is no longer marked as played")
            val selected = PlayedChoice.platforms(request)
            if (entry.platforms != selected) db.storePlayed(entry.copy(platforms = selected))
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
                db.storePlayed(choice)
                played[id] = choice
            } else if (!mark) {
                played.remove(id)?.let { db.storePlayed(it.copy(played = false)) }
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
        return DiscoverView.render(cache, available, tastes(sql), hidden, LocalDate.now(ZoneOffset.UTC), configured, played.mapValues { it.value.title })
    }
}
