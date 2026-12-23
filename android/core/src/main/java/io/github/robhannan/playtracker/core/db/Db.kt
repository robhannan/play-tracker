package io.github.robhannan.playtracker.core.db

import io.github.robhannan.playtracker.core.report.ContinueChoice
import io.github.robhannan.playtracker.core.report.PlayedChoice
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryOverride
import io.github.robhannan.playtracker.core.ach.StoryOverrides
import io.github.robhannan.playtracker.core.report.WantToPlay
import io.github.robhannan.playtracker.core.ExportSource
import io.github.robhannan.playtracker.core.IngestResult
import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.RowSizes
import io.github.robhannan.playtracker.core.StoredRow
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.XboxDates
import io.github.robhannan.playtracker.core.art.ArtDecisions
import io.github.robhannan.playtracker.core.art.ArtHint
import io.github.robhannan.playtracker.core.art.SgdbUserRow
import io.github.robhannan.playtracker.core.art.StoredArt
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.art.ArtOrigin
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.SgdbGameIn
import io.github.robhannan.playtracker.core.art.SgdbMatchRow
import io.github.robhannan.playtracker.core.art.SgdbRoleRow
import io.github.robhannan.playtracker.core.art.SgdbWrite
import io.github.robhannan.playtracker.core.igdb.IgdbGameIn
import io.github.robhannan.playtracker.core.igdb.IgdbPlan
import io.github.robhannan.playtracker.core.igdb.IgdbPlanner
import io.github.robhannan.playtracker.core.igdb.IgdbMatchRow
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.igdb.IgdbBrief
import io.github.robhannan.playtracker.core.igdb.IgdbPin
import io.github.robhannan.playtracker.core.igdb.IgdbPins
import io.github.robhannan.playtracker.core.igdb.IgdbRef
import io.github.robhannan.playtracker.core.igdb.IgdbWrite
import io.github.robhannan.playtracker.core.igdb.StoredIgdbPin
import io.github.robhannan.playtracker.core.report.IgdbDetail
import io.github.robhannan.playtracker.core.report.IgdbMatchInfo
import io.github.robhannan.playtracker.core.report.IgdbPick
import io.github.robhannan.playtracker.core.report.ArtRow
import io.github.robhannan.playtracker.core.report.ArtPick
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.PlatformIcons
import io.github.robhannan.playtracker.core.report.PlayedPlatforms
import io.github.robhannan.playtracker.core.report.SgdbMatchInfo
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.derive.DeriveResult
import io.github.robhannan.playtracker.core.derive.SessionSql
import org.json.JSONObject
import java.time.Instant

class RunRow(
    val source: String, val startedAt: String, val finishedAt: String?, val ok: Boolean,
    val error: String?, val count: Int?, val cpuMs: Long?, val rxBytes: Long? = null, val txBytes: Long? = null,
)

/** databases/play.db, schema 4.2. Version 1 is the whole schema; later changes add entries to [MIGRATIONS] (2: test-data cleanup, 3: runs.rx_bytes and tx_bytes, 4: lifetime_totals.at_least, 5: the `art` table, 6: the `achievements` table, 7: `art` holds image URLs only, plus `sgdb_game`, 8: `ach_dates`, 9: drop `ach_dates` "none" rows, 10: drop the WP0 test session, 11: existing art choices and SteamGridDB pins become `art` observations, 12: IGDB game details, `igdb_game` and `igdb_meta`, 13: `ach_items`, per-achievement items for story completion, 14: `story_result`, the precomputed story answer per game, 15: `ach_items.icon` and `icon_locked`, achievement icon addresses, 16: rebuild exact sessions, 17: IGDB covers, 18: Android icons, 19: `art.full_url`, SteamGridDB's full-size poster). */
class Db(private val opener: SqlOpener, private val artClock: () -> Instant = Instant::now) : ExportSource {
    /** The open database (core/db/SqlDb.java): on the SHIELD Android's SQLite (android/AndroidSql.kt), on the home server JDBC (WP15). */
    val readableDatabase: SqlDb get() = opener.readable
    val writableDatabase: SqlDb get() = opener.writable

    /** Backup (WP10): ids and byte sizes of the rows after [since]; only these two columns' worth of data is read. */
    override fun sizes(since: Long, n: Int): RowSizes {
        val ids = LongArray(n)
        val bytes = IntArray(n)
        var i = 0
        readableDatabase.rawQuery(
            "SELECT id, length(CAST(source AS BLOB)) + length(CAST(kind AS BLOB)) + length(CAST(observed_at AS BLOB)) + ifnull(length(CAST(source_game_id AS BLOB)), 0) + " +
                "ifnull(length(CAST(title AS BLOB)), 0) + ifnull(length(CAST(platform AS BLOB)), 0) + length(CAST(payload AS BLOB)) + ifnull(length(CAST(dedupe_key AS BLOB)), 0) " +
                "FROM observations WHERE id > ? ORDER BY id LIMIT ?",
            arrayOf(since.toString(), n.toString()),
        ).use { c -> while (c.moveToNext() && i < n) { ids[i] = c.getLong(0); bytes[i] = c.getInt(1); i++ } }
        return RowSizes(ids.copyOf(i), bytes.copyOf(i))
    }

    /** Backup (WP10): streams the rows in the id range from a cursor, one row in memory at a time. */
    override fun forEachRow(since: Long, upTo: Long, each: (StoredRow) -> Unit) {
        readableDatabase.rawQuery(
            "SELECT id, source, kind, observed_at, source_game_id, title, platform, payload, dedupe_key FROM observations WHERE id > ? AND id <= ? ORDER BY id",
            arrayOf(since.toString(), upTo.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                each(StoredRow(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6), c.getString(7), c.getString(8)))
            }
        }
    }

    /** INSERT OR IGNORE on dedupe_key; reports what was stored and what was already there. */
    fun insertObservations(list: List<Observation>): IngestResult {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val r = insertIn(db, list)
            db.setTransactionSuccessful()
            return r
        } finally {
            db.endTransaction()
        }
    }

    /** One source's observations and its new state, atomically. */
    fun commitSource(source: String, list: List<Observation>, state: JSONObject): IngestResult {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val r = insertIn(db, list)
            db.execSQL(
                "INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state",
                arrayOf(source, state.toString()),
            )
            db.setTransactionSuccessful()
            return r
        } finally {
            db.endTransaction()
        }
    }

    private fun insertIn(db: SqlDb, list: List<Observation>): IngestResult = insertRows(db, list)

    /**
     * `POST /v1/art` (the report's artwork controls): stores the choice as `art` observations (one per key, stamped after every earlier one) and applies it
     * to the tables, in one transaction. Returns the number of keys handled.
     */
    fun storeArtChoice(choice: Resolve.ArtChoice, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val last = db.rawQuery("SELECT MAX(observed_at) FROM observations WHERE kind = 'art'", null).use { if (it.moveToFirst()) it.getString(0) else null }
                ?.let { runCatching { Instant.parse(it) }.getOrNull() }
            val start = if (last != null && !last.isBefore(now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))) last.plusSeconds(1) else now
            val image = choice.imageChoice
            val igdb = choice.igdb
            insertIn(db, when {
                image != null -> image.observations(choice.keys, start, newId)
                igdb != null -> IgdbPins.toObservations(choice.keys, igdb, start, newId)
                else -> ArtDecisions.toObservations(choice, start, newId)
            })
            replayArt()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return choice.keys.size
    }

    /**
     * `POST /v1/story` (the report's story controls): checks the decision names this game's own keys, stores it as a `story` observation stamped after every
     * earlier one (so it is the latest), and returns the id of the game it is about. Throws [InvalidObservation] for a key no game has or an achievement of
     * another game. The caller recomputes that game's result.
     */
    fun storeStoryOverride(o: io.github.robhannan.playtracker.core.ach.StoryOverride, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }): Int {
        val db = writableDatabase
        val gameId = db.rawQuery("SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?", arrayOf(o.game.source, o.game.sourceGameId))
            .use { if (it.moveToFirst()) it.getInt(0) else throw InvalidObservation("unknown game key") }
        val own = HashSet<Pair<String, String>>()
        db.rawQuery("SELECT source, source_game_id FROM game_aliases WHERE game_id = ?", arrayOf(gameId.toString())).use { while (it.moveToNext()) own.add(it.getString(0) to it.getString(1)) }
        for (a in listOfNotNull(o.ach) + o.also + o.campaigns.mapNotNull { it.alternate }) if ((a.source to a.sourceGameId) !in own) throw InvalidObservation("achievement is not one of this game's")
        db.beginTransaction()
        try {
            val last = db.rawQuery("SELECT MAX(observed_at) FROM observations WHERE kind = 'story'", null).use { if (it.moveToFirst()) it.getString(0) else null }
                ?.let { runCatching { Instant.parse(it) }.getOrNull() }
            val start = if (last != null && !last.isBefore(now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))) last.plusSeconds(1) else now
            insertIn(db, listOf(io.github.robhannan.playtracker.core.ach.StoryOverrides.toObservation(o, start, newId)))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return gameId
    }

    fun storePlayedCompletion(o: io.github.robhannan.playtracker.core.ach.StoryOverride, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }) = storeListDecision(Kind.STORY, now) { db, at ->
        if (o.action != StoryAction.FINISHED && o.action != StoryAction.RESET) throw InvalidObservation("Invalid completion action")
        if (playedGames(db).values.none { it.pageKey == o.game }) throw InvalidObservation("unknown game key")
        listOf(StoryOverrides.toObservation(o, at, newId))
    }

    /**
     * "Merge two games by hand" with a game added by hand on one side: folds the played entry [played] into the tracked game of [tracked], in one
     * transaction, as decisions the game page could make itself. Its platforms join the tracked game's most-played platform's "played on" set; its
     * rating and favourite carry over when the tracked game has none; its Completed carries over when the tracked game isn't completed; then the
     * entry is removed (as "not played"), so the Library shows one game. Returns the tracked game's id and whether a story decision was stored.
     */
    fun attachPlayed(played: KeyRef, tracked: KeyRef, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }): Pair<Int, Boolean> {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val entry = playedGames(db).values.firstOrNull { it.pageKey == played } ?: throw InvalidObservation("unknown game key")
            val gameId = db.rawQuery("SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?", arrayOf(tracked.source, tracked.sourceGameId))
                .use { if (it.moveToFirst()) it.getInt(0) else throw InvalidObservation("unknown game key") }
            val keys = db.rawQuery("SELECT source, source_game_id FROM game_aliases WHERE game_id = ?", arrayOf(gameId.toString()))
                .use { c -> buildList { while (c.moveToNext()) add(KeyRef(c.getString(0), c.getString(1))) } }
            val byKey = prefsByKey(db)
            val current = io.github.robhannan.playtracker.core.prefs.Prefs.current(keys.flatMap { byKey[it].orEmpty() })
            val carried = io.github.robhannan.playtracker.core.prefs.Prefs.current(byKey[played].orEmpty())
            val prefs = mutableListOf<io.github.robhannan.playtracker.core.prefs.PrefDecision>()
            if (entry.platforms.isNotEmpty()) {
                // The tracked platform with the most time; its current "played on" set (or what it shows as by default) plus the entry's platforms.
                val platform = db.rawQuery(
                    "SELECT platform, SUM(m) FROM (SELECT platform, COALESCE(minutes, 0) AS m FROM lifetime_totals WHERE game_id = ? " +
                        "UNION ALL SELECT platform, minutes FROM play_days WHERE game_id = ?) GROUP BY platform ORDER BY SUM(m) DESC",
                    arrayOf(gameId.toString(), gameId.toString()),
                ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }.firstOrNull { it in PlatformIcons.IDS }
                if (platform != null) {
                    val base = current.platformOverrides[platform] ?: setOfNotNull(PlayedPlatforms.trackedId(platform))
                    val merged = base + entry.platforms.filter { it in PlayedPlatforms.ids }
                    if (merged != base) prefs.add(io.github.robhannan.playtracker.core.prefs.PrefDecision(tracked, platform, merged))
                }
            }
            if (current.rating == 0 && carried.rating > 0)
                prefs.add(io.github.robhannan.playtracker.core.prefs.PrefDecision(tracked, io.github.robhannan.playtracker.core.prefs.Pref.RATING, carried.rating))
            if (!current.favourite && carried.favourite)
                prefs.add(io.github.robhannan.playtracker.core.prefs.PrefDecision(tracked, io.github.robhannan.playtracker.core.prefs.Pref.FAVOURITE, 1))
            val finished = DbStoryStore(db).playedCompletions()[played]?.state == io.github.robhannan.playtracker.core.ach.StoryState.FINISHED
            val story = finished && DbStoryStore.result(db, gameId)?.state != io.github.robhannan.playtracker.core.ach.StoryState.FINISHED
            val prefAt = stampAfter(db, Kind.PREF, now)
            insertIn(db, prefs.map { io.github.robhannan.playtracker.core.prefs.Prefs.toObservation(it, prefAt, newId) } +
                listOfNotNull(if (story) StoryOverrides.toObservation(StoryOverride(tracked, StoryAction.FINISHED), stampAfter(db, Kind.STORY, now), newId) else null) +
                entry.copy(played = false).observation(stampAfter(db, Kind.PLAYED, now), newId()))
            db.setTransactionSuccessful()
            return gameId to story
        } finally {
            db.endTransaction()
        }
    }

    fun storePlayed(choice: PlayedChoice, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }) =
        storeListDecision(Kind.PLAYED, now) { _, at -> listOf(choice.observation(at, newId())) }

    /**
     * "Add played games": one transaction; games already marked played are left as they are. Each new game in [completed] also gets the same
     * undated "finished" story decision as the game page's Completed control ([storePlayedCompletion]). Returns how many games were stored.
     */
    fun storePlayedMany(
        choices: List<PlayedChoice>, completed: Set<Long> = emptySet(),
        now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() },
    ): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val played = playedGames(db).keys
            val fresh = choices.filter { it.played && it.igdbId !in played }.distinctBy { it.igdbId }
            val at = stampAfter(db, Kind.PLAYED, now)
            val finishedAt = stampAfter(db, Kind.STORY, now)
            insertIn(db, fresh.map { it.observation(at, newId()) } +
                fresh.filter { it.igdbId in completed }.map { StoryOverrides.toObservation(StoryOverride(it.pageKey, StoryAction.FINISHED), finishedAt, newId) })
            db.setTransactionSuccessful()
            return fresh.size
        } finally {
            db.endTransaction()
        }
    }

    fun storeWant(choice: WantToPlay, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }) =
        storeListDecision(Kind.WANT, now) { _, at -> listOf(choice.observation(at, newId())) }

    fun moveWant(move: WantToPlay.Move, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }) =
        storeListDecision(Kind.WANT, now) { db, at -> listOf(move.observation(wantedGames(db), at, newId())) }

    fun storeContinue(choice: ContinueChoice, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }) =
        storeListDecision(Kind.DROP, now) { db, at ->
        // Resolve the link inside the transaction, so a later merge, split or rebuild keeps the decision on its source keys.
        val keys = db.rawQuery(
            "SELECT source, source_game_id FROM game_aliases WHERE game_id = (SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?)",
            arrayOf(choice.game.source, choice.game.sourceGameId),
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(KeyRef(cursor.getString(0), cursor.getString(1))) }
        }
        if (keys.isEmpty()) throw InvalidObservation("unknown game key")
        keys.map { choice.copy(game = it).observation(at, newId()) }
    }

    private fun storeListDecision(kind: Kind, now: Instant = Instant.now(), rows: (SqlDb, Instant) -> List<Observation>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            insertIn(db, rows(db, stampAfter(db, kind, now)))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** The time for a new decision of [kind]: [now], or one second after the latest stored one when that is not earlier (so the newest decision sorts last). */
    private fun stampAfter(db: SqlDb, kind: Kind, now: Instant): Instant {
        val last = db.rawQuery("SELECT MAX(observed_at) FROM observations WHERE kind = ?", arrayOf(kind.wire)).use { if (it.moveToFirst()) it.getString(0) else null }
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }
        return if (last != null && !last.isBefore(now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))) last.plusSeconds(1) else now
    }

    /**
     * `POST /v1/goals`: stores a goal decision for the game of its key, in one transaction. Progress must name a goal of the game's current list. A new list,
     * or progress on a story goal, also stores the story decision the list implies when it differs from the one in force ([Goals.storyDecision]). Returns the
     * game id and whether a story decision was stored (the caller then recomputes that game's story).
     */
    fun storeGoal(d: io.github.robhannan.playtracker.core.goals.GoalDecision, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }): Pair<Int, Boolean> {
        val goals = io.github.robhannan.playtracker.core.goals.Goals
        val db = writableDatabase
        val gameId = db.rawQuery("SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?", arrayOf(d.game.source, d.game.sourceGameId))
            .use { if (it.moveToFirst()) it.getInt(0) else throw InvalidObservation("unknown game key") }
        val keys = HashSet<io.github.robhannan.playtracker.core.report.KeyRef>()
        db.rawQuery("SELECT source, source_game_id FROM game_aliases WHERE game_id = ?", arrayOf(gameId.toString())).use {
            while (it.moveToNext()) keys.add(io.github.robhannan.playtracker.core.report.KeyRef(it.getString(0), it.getString(1)))
        }
        var story = false
        db.beginTransaction()
        try {
            val stored = goalDecisions(db).filter { it.decision.game in keys }
            val before = goals.sheet(stored)
            if (d is io.github.robhannan.playtracker.core.goals.GoalDecision.Progress) {
                if (before == null) throw InvalidObservation("this game has no goals")
                if (before.goals.none { it.def.id == d.goal }) throw InvalidObservation("unknown goal")
            }
            val obs = goals.toObservation(d, stampAfter(db, Kind.GOAL, now), newId)
            insertIn(db, listOf(obs))
            if (goals.touchesStory(d, before)) {
                val after = goals.sheet(stored + io.github.robhannan.playtracker.core.goals.StoredGoal(Long.MAX_VALUE, obs.observedAt, d))
                val want = after?.let { goals.storyDecision(it, d.game) }
                if (want != null) {
                    val current = io.github.robhannan.playtracker.core.ach.StoryOverrides.latestFor(DbStoryStore(db).overrides(), keys)
                    if (goals.storyDiffers(want, current)) {
                        insertIn(db, listOf(io.github.robhannan.playtracker.core.ach.StoryOverrides.toObservation(want, stampAfter(db, Kind.STORY, now), newId)))
                        story = true
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return gameId to story
    }

    /**
     * `POST /v1/prefs`: stores a preference for the game of its key, stamped after every earlier one (so it is the latest). Throws
     * [InvalidObservation] for a key no game has.
     */
    fun storePref(d: io.github.robhannan.playtracker.core.prefs.PrefDecision, now: Instant = Instant.now(), newId: () -> String = { java.util.UUID.randomUUID().toString() }) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val known = if (d.trackedPlatform != null) {
                db.rawQuery(
                    "SELECT 1 FROM game_aliases a WHERE a.source = ? AND a.source_game_id = ? AND (" +
                        "EXISTS (SELECT 1 FROM lifetime_totals WHERE game_id = a.game_id AND platform = ?) OR " +
                        "EXISTS (SELECT 1 FROM play_days WHERE game_id = a.game_id AND platform = ?) OR " +
                        "EXISTS (SELECT 1 FROM observations WHERE source = a.source AND source_game_id = a.source_game_id AND kind = 'total' AND platform = ?))",
                    arrayOf(d.game.source, d.game.sourceGameId, d.trackedPlatform, d.trackedPlatform, d.trackedPlatform),
                ).use { it.moveToFirst() }
            } else if (d.game.source == PlayedChoice.PAGE_SOURCE) {
                playedGames(db).values.any { it.pageKey == d.game }
            } else db.rawQuery("SELECT 1 FROM game_aliases WHERE source = ? AND source_game_id = ?", arrayOf(d.game.source, d.game.sourceGameId))
                .use { it.moveToFirst() }
            if (!known) throw InvalidObservation("unknown game key")
            insertIn(db, listOf(io.github.robhannan.playtracker.core.prefs.Prefs.toObservation(d, stampAfter(db, Kind.PREF, now), newId)))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Brings `sgdb_game` and the SteamGridDB `art` rows in line with the stored `art` observations: for each key whose latest decision is newer than what
     * was applied (`source_state` `art_applied`, the highest observation id handled), the pin or art choice is applied as [pinSgdb] / [setArtChoice]
     * do. Idempotent (a second call finds nothing newer and does nothing); a restore that brings the observations back is followed by a call. One cheap query when
     * there is nothing to do. Returns how many keys it applied.
     */
    fun replayArt(): Int {
        val db = writableDatabase
        val applied = getState(ART_APPLIED)?.optLong("id", 0L) ?: 0L
        val appliedIgdb = getState(IGDB_APPLIED)?.optLong("id", 0L) ?: 0L
        val rows = ArrayList<StoredArt>()
        val pins = ArrayList<StoredIgdbPin>()
        db.rawQuery("SELECT id, observed_at, payload FROM observations WHERE kind = 'art' ORDER BY id", null).use { c ->
            while (c.moveToNext()) {
                val o = try { JSONObject(c.getString(2)) } catch (e: org.json.JSONException) { continue }
                val d = ArtDecisions.parse(o)
                if (d != null) rows.add(StoredArt(c.getLong(0), c.getString(1), d))
                else IgdbPins.parse(o)?.let { pins.add(StoredIgdbPin(c.getLong(0), c.getString(1), it)) }
            }
        }
        val top = rows.maxOfOrNull { it.id } ?: 0L
        val topIgdb = pins.maxOfOrNull { it.id } ?: 0L
        if (top <= applied && topIgdb <= appliedIgdb) return 0
        val todo = if (top > applied) ArtDecisions.pending(rows, applied) else emptyList()
        val todoIgdb = if (topIgdb > appliedIgdb) IgdbPins.pending(pins, appliedIgdb) else emptyList()
        db.beginTransaction()
        try {
            for (d in todo) {
                val sgdbId = d.sgdbId
                if (sgdbId != null) pinSgdb(listOf(d.key), sgdbId) else setArtChoice(listOf(d.key), d.usePlatform)
            }
            for (p in todoIgdb) pinIgdb(listOf(p.key), p.ref)
            if (top > applied) putState(ART_APPLIED, JSONObject().put("id", top))
            if (topIgdb > appliedIgdb) putState(IGDB_APPLIED, JSONObject().put("id", topIgdb))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return todo.size + todoIgdb.size
    }

    fun getState(source: String): JSONObject? =
        readableDatabase.rawQuery("SELECT state FROM source_state WHERE source = ?", arrayOf(source)).use {
            if (it.moveToFirst()) runCatching { JSONObject(it.getString(0)) }.getOrNull() else null
        }

    fun recordRun(source: String, startedAt: String, finishedAt: String, ok: Boolean, error: String?, count: Int?, cpuMs: Long?, rxBytes: Long? = null, txBytes: Long? = null) {
        // As Android's insert(): a failure to record a run is not the run's failure, so it is dropped (the run still happened).
        runCatching {
            writableDatabase.execSQL(
                "INSERT INTO runs(source, started_at, finished_at, ok, error, count, cpu_ms, rx_bytes, tx_bytes) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(source, startedAt, finishedAt, if (ok) 1L else 0L, error, count?.toLong(), cpuMs, rxBytes, txBytes),
            )
        }
    }

    /** The most recent run of each source. */
    fun lastRuns(): List<RunRow> = readableDatabase.rawQuery(
        "SELECT source, started_at, finished_at, ok, error, count, cpu_ms FROM runs r WHERE rowid = " +
            "(SELECT rowid FROM runs WHERE source = r.source ORDER BY started_at DESC, rowid DESC LIMIT 1) ORDER BY source",
        null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(
                RunRow(
                    c.getString(0), c.getString(1), c.getString(2), c.getInt(3) == 1,
                    c.getString(4), if (c.isNull(5)) null else c.getInt(5), if (c.isNull(6)) null else c.getLong(6),
                ),
            )
        }
    }

    // ---- artwork (the `art` table; see core/art/Art.kt) ----

    /** Records the platform URLs sources reported. A row whose URL is unchanged is not written at all. */
    fun upsertArtHints(hints: List<ArtHint>) {
        if (hints.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement(
                "INSERT INTO art(source, source_game_id, role, origin, url, shape, status) VALUES(?, ?, ?, 'platform', ?, ?, 'ok') " +
                    "ON CONFLICT(source, source_game_id, role, origin) DO UPDATE SET url = excluded.url, shape = excluded.shape WHERE art.url <> excluded.url",
            ).use { st ->
                for (h in hints) {
                    st.bindString(1, h.source); st.bindString(2, h.sourceGameId); st.bindString(3, h.role.wire); st.bindString(4, h.url); st.bindString(5, h.shape.wire)
                    st.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun putState(name: String, state: JSONObject) {
        writableDatabase.execSQL("INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state", arrayOf(name, state.toString()))
    }

    // ---- SteamGridDB (tables `sgdb_game` and `art` rows with origin 'sgdb'; see core/art/Sgdb.kt) ----

    /** The picker needs only one matched key, without planning artwork for the whole library. */
    fun artworkGame(id: Long): SgdbGameIn? = readableDatabase.rawQuery(
        "SELECT source, source_game_id, name FROM sgdb_game WHERE sgdb_id = ? AND status = 'ok' LIMIT 1",
        arrayOf(id.toString()),
    ).use { c ->
        if (!c.moveToFirst()) return@use null
        val match = SgdbMatchRow(ArtStatus.OK, id, c.getString(2))
        SgdbGameIn(KeyRef(c.getString(0), c.getString(1)), match.name.orEmpty(), null, null, match)
    }

    /**
     * Every merged game with what the SteamGridDB phase needs: name, last played date, Steam appid (a Steam key, if any), and the stored match and image
     * states. A game's rows live under one of its keys: the key of its best match row (ok first), else its best key (Steam, PSN, Xbox, Nintendo, then the rest).
     */
    fun sgdbGames(): List<SgdbGameIn> {
        val db = readableDatabase
        class G(val id: Int, val name: String, val last: String?) { val keys = ArrayList<KeyRef>() }
        val games = LinkedHashMap<Int, G>()
        db.rawQuery("SELECT g.id, g.name, (SELECT MAX(p.date) FROM play_days p WHERE p.game_id = g.id) FROM games g", null).use { c ->
            while (c.moveToNext()) games[c.getInt(0)] = G(c.getInt(0), c.getString(1), c.getString(2))
        }
        db.rawQuery("SELECT game_id, source, source_game_id FROM game_aliases", null).use { c ->
            while (c.moveToNext()) games[c.getInt(0)]?.keys?.add(KeyRef(c.getString(1), c.getString(2)))
        }
        val matches = HashMap<KeyRef, Triple<ArtStatus, SgdbMatchRow, String?>>()
        db.rawQuery("SELECT source, source_game_id, status, sgdb_id, name, tries, next_try, how FROM sgdb_game", null).use { c ->
            while (c.moveToNext()) matches[KeyRef(c.getString(0), c.getString(1))] = Triple(
                ArtStatus.parse(c.getString(2)), SgdbMatchRow(ArtStatus.parse(c.getString(2)), if (c.isNull(3)) null else c.getLong(3), c.getString(4), c.getInt(5), c.getString(6), c.getString(7)), null,
            )
        }
        val roles = HashMap<KeyRef, HashMap<ArtRole, SgdbRoleRow>>()
        db.rawQuery("SELECT source, source_game_id, role, status, tries, next_try, url, full_url IS NULL FROM art WHERE origin = 'sgdb'", null).use { c ->
            while (c.moveToNext()) {
                val role = ArtRole.parse(c.getString(2)) ?: continue
                roles.getOrPut(KeyRef(c.getString(0), c.getString(1))) { HashMap() }[role] = sgdbRoleRow(role, ArtStatus.parse(c.getString(3)), c.getInt(4), c.getString(5), c.getString(6), c.getInt(7) == 1)
            }
        }
        fun rank(k: KeyRef) = when (k.source) { "steam" -> 0; "psn" -> 1; "xbox" -> 2; "nintendo" -> 3; else -> 9 }
        val keyOrder = compareBy<KeyRef>({ rank(it) }, { it.source }, { it.sourceGameId })
        val tracked = games.values.filter { it.keys.isNotEmpty() }.map { g ->
            val ks = g.keys.sortedWith(keyOrder)
            val withMatch = ks.filter { matches.containsKey(it) }
            val matchKey = withMatch.firstOrNull { matches[it]!!.first == ArtStatus.CLEARED }
                ?: withMatch.firstOrNull { matches[it]!!.first == ArtStatus.OK && matches[it]!!.second.byUser }
                ?: withMatch.firstOrNull { matches[it]!!.first == ArtStatus.OK } ?: withMatch.firstOrNull()
            val key = matchKey ?: ks.first()
            val steam = ks.firstOrNull { it.source == "steam" && it.sourceGameId.isNotEmpty() && it.sourceGameId.all(Char::isDigit) }?.sourceGameId
            SgdbGameIn(key, g.name, steam, g.last, matches[key]?.second, roles[key].orEmpty())
        }
        val saved = wantedGames(db).mapNotNull { entry ->
            val id = entry.igdbId ?: return@mapNotNull null
            val key = entry.pageKey
            val match = matches[key]?.second
            val steam = if (match == null) cachedInfo(db, id)?.steamUrl else null
            entry.artworkInput(steam, match, roles[key].orEmpty())
        }
        val savedKeys = saved.mapTo(hashSetOf()) { it.key }
        val historical = playedGames(db).values.mapNotNull { played ->
            val entry = played.artworkEntry
            val key = entry.pageKey
            if (key in savedKeys) return@mapNotNull null
            val match = matches[key]?.second
            val info = if (match == null) cachedInfo(db, played.igdbId) else null
            entry.artworkInput(info?.steamUrl, match, roles[key].orEmpty()).copy(scope = SgdbGameIn.Scope.HISTORICAL, releaseYear = info?.releaseDate?.year)
        }
        return tracked + saved + historical
    }

    /** Start Playing has no game_aliases row. Read just the match and images for its saved key. */
    fun savedArt(entry: WantToPlay, steamUrl: String?): Pair<SgdbGameIn, GameArt> {
        val db = readableDatabase
        val key = entry.pageKey
        val args = arrayOf(key.source, key.sourceGameId)
        val match = db.rawQuery("SELECT status, sgdb_id, name, tries, next_try, how FROM sgdb_game WHERE source = ? AND source_game_id = ?", args).use { c ->
            if (!c.moveToFirst()) null else SgdbMatchRow(ArtStatus.parse(c.getString(0)), if (c.isNull(1)) null else c.getLong(1), c.getString(2), c.getInt(3), c.getString(4), c.getString(5))
        }
        val roles = mutableMapOf<ArtRole, SgdbRoleRow>()
        val rows = mutableListOf<ArtRow>()
        db.rawQuery("SELECT role, status, tries, next_try, url, shape, w, h, full_url FROM art WHERE source = ? AND source_game_id = ? AND origin = 'sgdb'", args).use { c ->
            while (c.moveToNext()) {
                val role = ArtRole.parse(c.getString(0)) ?: continue
                val status = ArtStatus.parse(c.getString(1))
                roles[role] = sgdbRoleRow(role, status, c.getInt(2), c.getString(3), c.getString(4), c.isNull(8))
                if (status == ArtStatus.OK) rows.add(ArtRow(key.source, key.sourceGameId, role, ArtOrigin.SGDB, c.getString(4), ArtShape.parse(c.getString(5)) ?: continue, c.getInt(6), c.getInt(7), c.getString(8)?.ifEmpty { null }))
            }
        }
        val info = match?.let { SgdbMatchInfo(key.source, key.sourceGameId, it.status, it.sgdbId, it.name, it.how) }
        return entry.artworkInput(steamUrl, match, roles) to ArtPick.choose(rows, listOfNotNull(info))
    }

    /** A stored SteamGridDB role; an `ok` poster without a `full_url` (stored before schema 19) needs its full-size address. */
    private fun sgdbRoleRow(role: ArtRole, status: ArtStatus, tries: Int, nextTry: String?, url: String?, fullMissing: Boolean) =
        SgdbRoleRow(status, tries, nextTry, url, needsFull = role == ArtRole.POSTER && status == ArtStatus.OK && fullMissing)

    /** Stores a run's results in one transaction. A new or changed match for a key drops that key's old SteamGridDB images (they belong to the old match). */
    fun commitSgdb(writes: List<SgdbWrite>) {
        if (writes.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (w in writes) when (w) {
                is SgdbWrite.Match -> {
                    val (old, oldHow) = db.rawQuery("SELECT sgdb_id, how FROM sgdb_game WHERE source = ? AND source_game_id = ?", arrayOf(w.key.source, w.key.sourceGameId))
                        .use { if (it.moveToFirst()) (if (it.isNull(0)) null else it.getLong(0)) to it.getString(1) else null to null }
                    if (oldHow == "user" && w.how != "user") continue   // the user's choice (a pin, or "use platform art") is never overwritten by automatic matching
                    if (old != null && old != w.sgdbId) db.execSQL("DELETE FROM art WHERE origin = 'sgdb' AND source = ? AND source_game_id = ?", arrayOf(w.key.source, w.key.sourceGameId))
                    db.execSQL(
                        "INSERT INTO sgdb_game(source, source_game_id, sgdb_id, name, how, status, tries, next_try, checked_at) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                            "ON CONFLICT(source, source_game_id) DO UPDATE SET sgdb_id = excluded.sgdb_id, name = excluded.name, how = excluded.how, status = excluded.status, " +
                            "tries = excluded.tries, next_try = excluded.next_try, checked_at = excluded.checked_at WHERE sgdb_game.status <> 'cleared'",
                        arrayOf<Any?>(w.key.source, w.key.sourceGameId, w.sgdbId, w.name, w.how, w.status.wire, w.tries, w.nextTry, w.at),
                    )
                }
                is SgdbWrite.Art -> db.execSQL(
                    "INSERT INTO art(source, source_game_id, role, origin, url, shape, w, h, status, tries, next_try, checked_at, full_url) VALUES(?, ?, ?, 'sgdb', ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                        "ON CONFLICT(source, source_game_id, role, origin) DO UPDATE SET url = excluded.url, shape = excluded.shape, w = excluded.w, h = excluded.h, " +
                        "status = excluded.status, tries = excluded.tries, next_try = excluded.next_try, checked_at = excluded.checked_at, full_url = excluded.full_url",
                    arrayOf<Any?>(
                        w.key.source, w.key.sourceGameId, w.role.wire, w.stored?.url ?: "", w.stored?.shape?.wire ?: ArtShape.SQUARE.wire, w.stored?.width, w.stored?.height,
                        w.status.wire, w.tries, w.nextTry, w.at,
                        // A poster with no full image settles as "" (never asked again); other roles, and anything not found, keep NULL.
                        if (w.role == ArtRole.POSTER) w.stored?.let { it.full ?: "" } else null,
                    ),
                )
                is SgdbWrite.Full -> db.execSQL(
                    "UPDATE art SET full_url = ?, checked_at = ? WHERE origin = 'sgdb' AND source = ? AND source_game_id = ? AND role = ? AND status = 'ok'",
                    arrayOf<Any?>(w.full, w.at, w.key.source, w.key.sourceGameId, w.role.wire),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * The user says the game of [keys] is SteamGridDB game [sgdbId]. For each key: the match row becomes `ok`, how `user` (replacing any earlier match or "use
     * platform art" choice), tries 0 and due now, and the key's SteamGridDB images are deleted so the old match's pictures do not linger; the next
     * SteamGridDB run fetches the new ones (core/art/Sgdb.kt puts pins first). Returns the number of keys handled.
     */
    fun pinSgdb(keys: List<KeyRef>, sgdbId: Long): Int {
        val db = writableDatabase
        var n = 0
        db.beginTransaction()
        try {
            for (k in keys) {
                val a = arrayOf<Any?>(k.source, k.sourceGameId)
                db.execSQL("DELETE FROM art WHERE origin = 'sgdb' AND source = ? AND source_game_id = ?", a)
                db.execSQL(
                    "INSERT INTO sgdb_game(source, source_game_id, sgdb_id, name, how, status, tries, next_try, checked_at) " +
                        "VALUES(?, ?, ?, NULL, 'user', 'ok', 0, ?4, ?4) " +
                        "ON CONFLICT(source, source_game_id) DO UPDATE SET sgdb_id = excluded.sgdb_id, name = NULL, how = 'user', status = 'ok', tries = 0, " +
                        "next_try = excluded.next_try, checked_at = excluded.checked_at",
                    arrayOf<Any?>(k.source, k.sourceGameId, sgdbId, artClock().iso()),
                )
                n++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    /**
     * The user's choice for the game of [keys]: [usePlatform] marks every key `cleared` (SteamGridDB is not asked and its art is hidden; a row that has a
     * match keeps its id and name so the page can still say which game it was), the reverse puts matched rows back to `ok` and forgets rows that had none.
     * Returns the number of keys handled.
     */
    fun setArtChoice(keys: List<KeyRef>, usePlatform: Boolean): Int {
        val db = writableDatabase
        var n = 0
        db.beginTransaction()
        try {
            for (k in keys) {
                val a = arrayOf(k.source, k.sourceGameId)
                if (usePlatform) {
                    db.execSQL(
                        "INSERT INTO sgdb_game(source, source_game_id, status, how, checked_at) VALUES(?, ?, 'cleared', 'user', ?) " +
                            "ON CONFLICT(source, source_game_id) DO UPDATE SET status = 'cleared', next_try = NULL", a + artClock().iso(),
                    )
                } else {
                    db.execSQL("UPDATE sgdb_game SET status = 'ok', next_try = NULL WHERE status = 'cleared' AND sgdb_id IS NOT NULL AND source = ? AND source_game_id = ?", a)
                    db.execSQL("DELETE FROM sgdb_game WHERE status = 'cleared' AND sgdb_id IS NULL AND source = ? AND source_game_id = ?", a)
                }
                n++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    // ---- IGDB (tables `igdb_game` and `igdb_meta`; see core/igdb) ----

    /** The PSN concept id of each PSN title id, from the latest `total` of each (one grouped query over the PSN totals; only asked when a PSN game is unmatched). */
    private fun psnConcepts(): Map<String, Long> {
        val out = HashMap<String, Long>()
        readableDatabase.rawQuery(
            "SELECT source_game_id, payload FROM observations WHERE id IN (SELECT MAX(id) FROM observations WHERE source = 'psn' AND kind = 'total' GROUP BY source_game_id)", null,
        ).use { c ->
            while (c.moveToNext()) {
                val id = runCatching { JSONObject(c.getString(1)).optLong("concept_id", 0L) }.getOrDefault(0L)
                if (id > 0) out[c.getString(0)] = id
            }
        }
        return out
    }

    /**
     * Every merged game with what the IGDB phase needs: name, last played date, the external ids IGDB can map (Steam appid, PSN concept id, 360 title id), our
     * platforms, the stored match and when its details were fetched. A game's row lives under one of its keys: the key of its best match row (the user's first),
     * else its best key (Steam, PSN, Xbox, Nintendo, then the rest).
     */
    fun igdbPlan(now: Instant): IgdbPlan {
        val db = readableDatabase
        class G(val id: Int, val name: String, val last: String?) { val keys = ArrayList<KeyRef>(); val platforms = HashSet<String>() }
        val games = LinkedHashMap<Int, G>()
        db.rawQuery("SELECT g.id, g.name, (SELECT MAX(p.date) FROM play_days p WHERE p.game_id = g.id) FROM games g", null).use { c ->
            while (c.moveToNext()) games[c.getInt(0)] = G(c.getInt(0), c.getString(1), c.getString(2))
        }
        db.rawQuery("SELECT game_id, source, source_game_id FROM game_aliases", null).use { c ->
            while (c.moveToNext()) games[c.getInt(0)]?.keys?.add(KeyRef(c.getString(1), c.getString(2)))
        }
        db.rawQuery("SELECT game_id, platform FROM lifetime_totals UNION SELECT game_id, platform FROM play_days GROUP BY game_id, platform", null).use { c ->
            while (c.moveToNext()) games[c.getInt(0)]?.platforms?.add(c.getString(1))
        }
        val matches = HashMap<KeyRef, IgdbMatchRow>()
        db.rawQuery("SELECT source, source_game_id, status, igdb_id, name, tries, next_try, how FROM igdb_game", null).use { c ->
            while (c.moveToNext()) matches[KeyRef(c.getString(0), c.getString(1))] =
                IgdbMatchRow(ArtStatus.parse(c.getString(2)), if (c.isNull(3)) null else c.getLong(3), c.getString(4), c.getInt(5), c.getString(6), c.getString(7))
        }
        val fetched = HashMap<Long, String>()
        // Details trimmed by an older IgdbMeta.VERSION count as never fetched, so they are asked for again (a `{}`, IGDB had no such game, keeps its time)
        db.rawQuery("SELECT id, CASE WHEN json = '{}' OR json LIKE ? THEN fetched_at ELSE '' END FROM igdb_meta", arrayOf("{\"v\":${IgdbMeta.VERSION},%")).use { c ->
            while (c.moveToNext()) fetched[c.getLong(0)] = c.getString(1)
        }
        fun rank(k: KeyRef) = when (k.source) { "steam" -> 0; "psn" -> 1; "xbox" -> 2; "nintendo" -> 3; else -> 9 }
        val keyOrder = compareBy<KeyRef>({ rank(it) }, { it.source }, { it.sourceGameId })
        val chosen = games.values.filter { it.keys.isNotEmpty() }.map { g ->
            val ks = g.keys.sortedWith(keyOrder)
            val withMatch = ks.filter { matches.containsKey(it) }
            val matchKey = withMatch.firstOrNull { matches[it]!!.byUser && matches[it]!!.status == ArtStatus.OK }
                ?: withMatch.firstOrNull { matches[it]!!.status == ArtStatus.OK } ?: withMatch.firstOrNull { matches[it]!!.byUser } ?: withMatch.firstOrNull()
            g to (matchKey ?: ks.first())
        }
        val needConcept = chosen.any { (g, k) -> matches[k]?.status != ArtStatus.OK && g.keys.any { it.source == "psn" } }
        val concepts = if (needConcept) psnConcepts() else emptyMap()
        val tracked = chosen.map { (g, key) ->
            val ks = g.keys.sortedWith(keyOrder)
            val steam = ks.firstOrNull { it.source == "steam" && it.sourceGameId.isNotEmpty() && it.sourceGameId.all(Char::isDigit) }?.sourceGameId
            val concept = ks.firstOrNull { it.source == "psn" && concepts.containsKey(it.sourceGameId) }?.let { concepts[it.sourceGameId] }
            val xbox = ks.firstOrNull { it.source == "xbox" && it.sourceGameId.isNotEmpty() && it.sourceGameId.length <= 10 && it.sourceGameId.all(Char::isDigit) }?.sourceGameId?.toLongOrNull()?.takeIf { it in 1..0xFFFFFFFFL }
            val m = matches[key]
            IgdbGameIn(key, g.name, steam, concept, xbox, g.platforms, g.last, m, m?.igdbId?.let { fetched[it] })
        }
        // Start Playing picks and games marked as played from IGDB: their details give the Games list a release date and genres.
        val saved = (wantedGames(db).mapNotNull { it.igdbId } + playedGames(db).keys).distinct().associateWith { fetched[it] }
        val upcoming = HashSet<Long>()
        db.rawQuery("SELECT id FROM igdb_meta WHERE json <> '{}' AND (released IS NULL OR released > ?)", arrayOf(now.atZone(java.time.ZoneOffset.UTC).toLocalDate().toString())).use { c ->
            while (c.moveToNext()) upcoming.add(c.getLong(0))
        }
        return IgdbPlanner.plan(tracked, now, saved, upcoming)
    }

    /** Stores a run's results in one transaction. An automatic match never replaces the user's pin; details replace the id's earlier row. */
    fun commitIgdb(writes: List<IgdbWrite>) {
        if (writes.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (w in writes) when (w) {
                is IgdbWrite.Match -> {
                    val oldHow = db.rawQuery("SELECT how FROM igdb_game WHERE source = ? AND source_game_id = ?", arrayOf(w.key.source, w.key.sourceGameId))
                        .use { if (it.moveToFirst()) it.getString(0) else null }
                    if (oldHow == "user" && w.how != "user") continue
                    db.execSQL(
                        "INSERT INTO igdb_game(source, source_game_id, igdb_id, name, how, status, tries, next_try, checked_at) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                            "ON CONFLICT(source, source_game_id) DO UPDATE SET igdb_id = excluded.igdb_id, name = excluded.name, how = excluded.how, status = excluded.status, " +
                            "tries = excluded.tries, next_try = excluded.next_try, checked_at = excluded.checked_at",
                        arrayOf<Any?>(w.key.source, w.key.sourceGameId, w.igdbId, w.name, w.how, w.status.wire, w.tries, w.nextTry, w.at),
                    )
                }
                is IgdbWrite.Meta -> db.execSQL(
                    "INSERT OR REPLACE INTO igdb_meta(id, json, fetched_at, genres, released, cover_id) VALUES(?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>(w.igdbId, w.json, w.at, w.genres, w.released, w.coverId),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * The user says the game of [keys] is IGDB game [ref] (an id, or the slug of an igdb.com address, looked up by the next run). For each key the match row becomes
     * `ok`, how `user`, tries 0 (a slug keeps the slug in `name` and no id until looked up), replacing any earlier match. Returns the number of keys handled.
     */
    fun pinIgdb(keys: List<KeyRef>, ref: IgdbRef): Int {
        val db = writableDatabase
        val id = (ref as? IgdbRef.Id)?.id
        val slug = (ref as? IgdbRef.Slug)?.slug
        db.beginTransaction()
        try {
            for (k in keys) db.execSQL(
                "INSERT INTO igdb_game(source, source_game_id, igdb_id, name, how, status, tries, next_try, checked_at) " +
                    "VALUES(?, ?, ?, ?, 'user', 'ok', 0, NULL, ?) " +
                    "ON CONFLICT(source, source_game_id) DO UPDATE SET igdb_id = excluded.igdb_id, name = excluded.name, how = 'user', status = 'ok', tries = 0, " +
                    "next_try = NULL, checked_at = excluded.checked_at",
                arrayOf<Any?>(k.source, k.sourceGameId, id, slug, artClock().iso()),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return keys.size
    }

    // ---- achievements (the `achievements` table; see core/ach/Ach.kt) ----

    /**
     * Stores achievement rows (an upsert per source key; a row that says the same as the stored one is not written, so the hourly Xbox rows cost no
     * writes while nothing moves) and, in the same transaction, the achievement state rows ([states]: `source_state` name -> JSON, e.g. `ach:steam`).
     */
    fun commitAch(rows: List<AchRow>, states: Map<String, JSONObject> = emptyMap()) {
        if (rows.isEmpty() && states.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (rows.isNotEmpty()) db.compileStatement(
                "INSERT INTO achievements(source, source_game_id, earned, total, points_earned, points_total, completed, last_unlock, detail_json, fetched_at, status) " +
                    "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(source, source_game_id) DO UPDATE SET earned = excluded.earned, total = excluded.total, " +
                    "points_earned = excluded.points_earned, points_total = excluded.points_total, completed = excluded.completed, last_unlock = excluded.last_unlock, " +
                    "detail_json = excluded.detail_json, fetched_at = excluded.fetched_at, status = excluded.status " +
                    "WHERE achievements.earned IS NOT excluded.earned OR achievements.total IS NOT excluded.total OR achievements.points_earned IS NOT excluded.points_earned " +
                    "OR achievements.points_total IS NOT excluded.points_total OR achievements.completed IS NOT excluded.completed OR achievements.last_unlock IS NOT excluded.last_unlock " +
                    "OR achievements.detail_json IS NOT excluded.detail_json OR achievements.status IS NOT excluded.status",
            ).use { st ->
                for (r in rows) {
                    st.clearBindings()
                    st.bindString(1, r.source); st.bindString(2, r.sourceGameId); st.bindLong(3, r.earned.toLong())
                    r.total.let { if (it == null) st.bindNull(4) else st.bindLong(4, it.toLong()) }
                    r.pointsEarned.let { if (it == null) st.bindNull(5) else st.bindLong(5, it.toLong()) }
                    r.pointsTotal.let { if (it == null) st.bindNull(6) else st.bindLong(6, it.toLong()) }
                    st.bindLong(7, if (r.completed) 1 else 0)
                    if (r.lastUnlock == null) st.bindNull(8) else st.bindString(8, r.lastUnlock)
                    if (r.detail == null) st.bindNull(9) else st.bindString(9, r.detail.toString())
                    st.bindString(10, r.fetchedAt); st.bindString(11, r.status)
                    st.executeInsert()
                }
            }
            for ((name, state) in states) db.execSQL(
                "INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state", arrayOf(name, state.toString()),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Stores achievement items (an upsert per item; a refetch keeps the stored rarity when the new answer has none) and the items state, in one transaction.
     */
    fun commitAchItems(items: List<io.github.robhannan.playtracker.core.ach.AchItem>, states: Map<String, JSONObject> = emptyMap()) {
        if (items.isEmpty() && states.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (items.isNotEmpty()) db.compileStatement(
                "INSERT INTO ach_items(source, source_game_id, ach_id, name, description, earned, earned_at, rarity, hidden, grp, fetched_at, icon, icon_locked) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT(source, source_game_id, ach_id) DO UPDATE SET name = excluded.name, description = excluded.description, earned = excluded.earned, " +
                    "earned_at = excluded.earned_at, rarity = COALESCE(excluded.rarity, ach_items.rarity), hidden = excluded.hidden, grp = excluded.grp, fetched_at = excluded.fetched_at, " +
                    "icon = COALESCE(excluded.icon, ach_items.icon), icon_locked = COALESCE(excluded.icon_locked, ach_items.icon_locked)",
            ).use { st ->
                for (i in items) {
                    st.clearBindings()
                    st.bindString(1, i.source); st.bindString(2, i.sourceGameId); st.bindString(3, i.achId); st.bindString(4, i.name)
                    if (i.description == null) st.bindNull(5) else st.bindString(5, i.description)
                    st.bindLong(6, if (i.earned) 1 else 0)
                    if (i.earnedAt == null) st.bindNull(7) else st.bindString(7, i.earnedAt)
                    i.rarity.let { if (it == null) st.bindNull(8) else st.bindDouble(8, it) }
                    st.bindLong(9, if (i.hidden) 1 else 0)
                    if (i.group == null) st.bindNull(10) else st.bindString(10, i.group)
                    st.bindString(11, i.fetchedAt)
                    if (i.icon == null) st.bindNull(12) else st.bindString(12, i.icon)
                    if (i.iconLocked == null) st.bindNull(13) else st.bindString(13, i.iconLocked)
                    st.executeInsert()
                }
            }
            for ((name, state) in states) db.execSQL(
                "INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state", arrayOf(name, state.toString()),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** What a Google Play Games push stored: [observations] its `total` rows (new and duplicate), [newItems] achievements not stored before. */
    class GpgStored(val observations: IngestResult, val newItems: Int)

    /**
     * A Google Play Games push (`POST /v1/gpg`, WP14 part B; [io.github.robhannan.playtracker.core.ach.AchGpg]) in **one** transaction: its last-played `total`
     * observations through the normal insert (INSERT OR IGNORE on `dedupe_key`), its achievement rows ([commitAch]) and items ([commitAchItems]), which join it
     * (Android nests transactions: a failure in any part rolls back all of it).
     */
    fun commitGpg(p: io.github.robhannan.playtracker.core.ach.AchGpg.Parsed): GpgStored {
        val db = writableDatabase
        db.beginTransaction()
        try {
            fun items() = db.rawQuery("SELECT COUNT(*) FROM ach_items WHERE source = ?", arrayOf(io.github.robhannan.playtracker.core.ach.AchGpg.SOURCE)).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            val before = items()
            val r = insertIn(db, p.totals)
            commitAch(p.rows)
            commitAchItems(p.items)
            val after = items()
            db.setTransactionSuccessful()
            return GpgStored(r, after - before)
        } finally {
            db.endTransaction()
        }
    }

    /** Sets the icons of items of one key (Steam's schema), by `ach_id`, and stores the items state. */
    fun commitIcons(source: String, sourceGameId: String, byAchId: Map<String, Pair<String?, String?>>, state: JSONObject? = null) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement("UPDATE ach_items SET icon = COALESCE(?, icon), icon_locked = COALESCE(?, icon_locked) WHERE source = ? AND source_game_id = ? AND ach_id = ?").use { st ->
                for ((id, ic) in byAchId) {
                    st.clearBindings()
                    if (ic.first == null) st.bindNull(1) else st.bindString(1, ic.first)
                    if (ic.second == null) st.bindNull(2) else st.bindString(2, ic.second)
                    st.bindString(3, source); st.bindString(4, sourceGameId); st.bindString(5, id); st.executeUpdateDelete()
                }
            }
            if (state != null) db.execSQL(
                "INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state",
                arrayOf(io.github.robhannan.playtracker.core.ach.AchItemsPlan.STATE, state.toString()),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Sets the rarity of items of one key (Steam's global percentages), by `ach_id`. */
    fun commitRarity(source: String, sourceGameId: String, byAchId: Map<String, Double>, state: JSONObject? = null) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement("UPDATE ach_items SET rarity = ? WHERE source = ? AND source_game_id = ? AND ach_id = ?").use { st ->
                for ((id, r) in byAchId) { st.clearBindings(); st.bindDouble(1, r); st.bindString(2, source); st.bindString(3, sourceGameId); st.bindString(4, id); st.executeUpdateDelete() }
            }
            if (state != null) db.execSQL(
                "INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state",
                arrayOf(io.github.robhannan.playtracker.core.ach.AchItemsPlan.STATE, state.toString()),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Every achievement summary row with achievements (status ok) as an item candidate: its earned count and total, the last day any game it belongs to was
     * played (`play_days` through `game_aliases`; null when never), and for PSN `npCommunicationId|platform` from the summary's detail.
     */
    fun achItemCands(): List<io.github.robhannan.playtracker.core.ach.ItemCand> =
        readableDatabase.rawQuery(
            "SELECT a.source, a.source_game_id, a.earned, a.total, a.detail_json, " +
                "(SELECT MAX(p.date) FROM game_aliases g JOIN play_days p ON p.game_id = g.game_id WHERE g.source = a.source AND g.source_game_id = a.source_game_id) " +
                "FROM achievements a WHERE a.status = 'ok'", null,
        ).use { c ->
            val out = ArrayList<io.github.robhannan.playtracker.core.ach.ItemCand>()
            while (c.moveToNext()) {
                val extra = if (c.getString(0) == "psn") c.getString(4)?.let { d -> runCatching { JSONObject(d) }.getOrNull() }?.let { d ->
                    val nps = d.optJSONArray("nps")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } }.orEmpty()
                    "${nps.joinToString(",").ifEmpty { d.optString("np") }}|${d.optString("plat")}"
                } else null
                out.add(io.github.robhannan.playtracker.core.ach.ItemCand(c.getString(0), c.getString(1), c.getString(5), c.getInt(2), if (c.isNull(3)) null else c.getInt(3), extra))
            }
            out
        }

    /** What `ach_dates` holds per Xbox title id, for the planner. */
    fun achDatesStored(): Map<String, XboxDates.Stored> =
        readableDatabase.rawQuery("SELECT source_game_id, earned, status, fetched_at FROM ach_dates WHERE source = 'xbox'", null).use { c ->
            val out = HashMap<String, XboxDates.Stored>()
            while (c.moveToNext()) out[c.getString(0)] = XboxDates.Stored(c.getInt(1), c.getString(2), runCatching { Instant.parse(c.getString(3)).epochSecond }.getOrDefault(0L))
            out
        }

    /** Stores the rows (replacing a title's earlier one) in one transaction. */
    fun commitAchDates(rows: List<XboxDates.DateRow>) {
        if (rows.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement(
                "INSERT OR REPLACE INTO ach_dates(source, source_game_id, earned, status, first_unlock, last_unlock, unlock_days, fetched_at) VALUES('xbox', ?, ?, ?, ?, ?, ?, ?)",
            ).use { st ->
                for (r in rows) {
                    st.clearBindings()
                    st.bindString(1, r.titleId); st.bindLong(2, r.earned.toLong()); st.bindString(3, r.status)
                    if (r.first == null) st.bindNull(4) else st.bindString(4, r.first)
                    if (r.last == null) st.bindNull(5) else st.bindString(5, r.last)
                    st.bindLong(6, r.days.toLong()); st.bindString(7, r.fetchedAt)
                    st.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deriveSignature(): String = signature(readableDatabase)

    fun readDeriveInput(): List<Observation> = readDeriveInput(readableDatabase)

    /** Drops and refills the derived tables from [result] in one transaction, and keeps [signature] (what it was derived from) with them. */
    fun replaceDerived(result: DeriveResult, signature: String) = replaceDerived(writableDatabase, result, signature)

    fun observationCount(): Long = readableDatabase.rawQuery("SELECT COUNT(*) FROM observations", null).use { it.moveToFirst(); it.getLong(0) }

    companion object {
        const val VERSION = 19

        /** A new database: version 1, then every migration, so a fresh database gets the later additive changes too (v2 deletes nothing on an empty db). */
        fun create(db: SqlDb) {
            SCHEMA_V1.forEach(db::execSQL)
            upgrade(db, 1, VERSION)
        }

        /** Runs the migrations after [oldVersion] up to [newVersion] (the opener's transaction holds them). Files are the opener's business (android/AndroidSql.kt). */
        fun upgrade(db: SqlDb, oldVersion: Int, newVersion: Int) {
            for (v in oldVersion + 1..newVersion) {
                (MIGRATIONS[v] ?: throw IllegalStateException("no migration to $v")).invoke(db)
            }
        }
        private val DERIVE_KINDS = Derive.KINDS.joinToString(",") { "'${it.wire}'" }

        /** Version the grouping rules so existing libraries rebuild once even without new observations. */
        fun signature(db: SqlDb): String =
            db.rawQuery("SELECT COUNT(*), COALESCE(MAX(id), 0) FROM observations WHERE kind IN ($DERIVE_KINDS)", null).use { it.moveToFirst(); "v2:${it.getLong(0)}:${it.getLong(1)}" }

        fun derivedSignature(db: SqlDb): String? =
            db.rawQuery("SELECT state FROM source_state WHERE source = 'derive'", null).use {
                if (it.moveToFirst()) runCatching { JSONObject(it.getString(0)).optString("sig") }.getOrNull() else null
            }

        /**
         * The observations derive needs (totals, dailies, sessions, alias decisions), in id order. Each row comes back as one string
         * (fields joined with the unit separator U+001F, which JSON text never contains raw): one JNI call a row instead of seven is
         * what makes a year of data read in a second on the SHIELD. An empty id, title or platform reads as null; `dedupe_key` isn't read.
         */
        fun readDeriveInput(db: SqlDb): List<Observation> = readKinds(db, DERIVE_KINDS)

        fun visibilityDecisions(db: SqlDb): List<Observation> = readKinds(db, "'visibility'")

        /** Every stored goal decision (kind `goal`), in id order; unreadable payloads are skipped. */
        fun goalDecisions(db: SqlDb): List<io.github.robhannan.playtracker.core.goals.StoredGoal> {
            val out = ArrayList<io.github.robhannan.playtracker.core.goals.StoredGoal>()
            db.rawQuery("SELECT id, observed_at, payload FROM observations WHERE kind = 'goal' ORDER BY id", null).use { c ->
                while (c.moveToNext()) {
                    val o = try { JSONObject(c.getString(2)) } catch (e: org.json.JSONException) { continue }
                    io.github.robhannan.playtracker.core.goals.Goals.parse(o)?.let { out.add(io.github.robhannan.playtracker.core.goals.StoredGoal(c.getLong(0), c.getString(1), it)) }
                }
            }
            return out
        }

        // Keep the original Played key for its page. A later platform match inherits the same decisions by IGDB id.
        fun prefsByKey(db: SqlDb): Map<KeyRef, List<io.github.robhannan.playtracker.core.prefs.StoredPref>> {
            val groups = prefDecisions(db).groupBy { it.decision.game }.toMutableMap()
            if (groups.keys.none { it.source == PlayedChoice.PAGE_SOURCE }) return groups
            val active = playedGames(db).values.associateBy { it.pageKey }
            groups.keys.removeAll { it.source == PlayedChoice.PAGE_SOURCE && it !in active }
            val ids = active.values.filter { it.pageKey in groups }.associateBy { it.igdbId }
            if (ids.isEmpty()) return groups
            db.rawQuery("SELECT source, source_game_id, igdb_id FROM igdb_game WHERE status='ok' AND igdb_id IN (${ids.keys.joinToString(",")})", null).use { c ->
                while (c.moveToNext()) {
                    val key = KeyRef(c.getString(0), c.getString(1))
                    val entry = ids.getValue(c.getLong(2))
                    groups[key] = groups[key].orEmpty() + groups.getValue(entry.pageKey)
                }
            }
            return groups
        }

        private fun prefDecisions(db: SqlDb): List<io.github.robhannan.playtracker.core.prefs.StoredPref> {
            val out = ArrayList<io.github.robhannan.playtracker.core.prefs.StoredPref>()
            db.rawQuery("SELECT id, observed_at, payload FROM observations WHERE kind = 'pref' ORDER BY id", null).use { c ->
                while (c.moveToNext()) {
                    val o = try { JSONObject(c.getString(2)) } catch (e: org.json.JSONException) { continue }
                    io.github.robhannan.playtracker.core.prefs.Prefs.parse(o)?.let { out.add(io.github.robhannan.playtracker.core.prefs.StoredPref(c.getLong(0), c.getString(1), it)) }
                }
            }
            return out
        }

        fun droppedKeys(db: SqlDb) = ContinueChoice.dropped(readKinds(db, "'drop'"))

        fun playedGames(db: SqlDb): Map<Long, PlayedChoice> = PlayedChoice.entries(readKinds(db, "'played'"))

        fun wantedGames(db: SqlDb): List<WantToPlay> = WantToPlay.entries(readKinds(db, "'want'"))

        private fun readKinds(db: SqlDb, kindsSql: String): List<Observation> =
            db.rawQuery(
                "SELECT source||char(31)||kind||char(31)||observed_at||char(31)||ifnull(source_game_id,'')||char(31)||ifnull(title,'')||char(31)||ifnull(platform,'')||char(31)||payload " +
                    "FROM observations WHERE kind IN ($kindsSql) ORDER BY id",
                null,
            ).use { c ->
                val out = ArrayList<Observation>(c.count)
                val kinds = Kind.entries.associateBy { it.wire }
                val same = HashMap<String, String>()  // sources, ids and platforms repeat on many rows: one String object each
                fun share(s: String): String? = if (s.isEmpty()) null else same.getOrPut(s) { s }
                while (c.moveToNext()) {
                    val row = c.getString(0)
                    val cut = IntArray(6)
                    var from = 0
                    var ok = true
                    for (i in 0 until 6) { val at = row.indexOf('\u001F', from); if (at < 0) { ok = false; break }; cut[i] = at; from = at + 1 }
                    if (!ok) continue
                    val kind = kinds[row.substring(cut[0] + 1, cut[1])] ?: continue
                    val payload = try { JSONObject(row.substring(cut[5] + 1)) } catch (e: org.json.JSONException) { continue }
                    out.add(
                        Observation(
                            share(row.substring(0, cut[0]))!!, kind, row.substring(cut[1] + 1, cut[2]), share(row.substring(cut[2] + 1, cut[3])),
                            row.substring(cut[3] + 1, cut[4]).ifEmpty { null }, share(row.substring(cut[4] + 1, cut[5])), payload, null,
                        ),
                    )
                }
                out
            }

        fun replaceDerived(db: SqlDb, r: DeriveResult, signature: String) {
            db.beginTransaction()
            try {
                for (t in listOf("games", "game_aliases", "play_days", "lifetime_totals")) db.execSQL("DELETE FROM $t")
                db.execSQL(SessionSql.DELETE_DERIVED)  // only derive's own rows: WP8's inferred / unknown_game rows stay
                db.compileStatement("INSERT INTO games(id, name) VALUES(?, ?)").use { st ->
                    for (g in r.games) { st.bindLong(1, g.id.toLong()); st.bindString(2, g.name); st.executeInsert() }
                }
                db.compileStatement("INSERT INTO game_aliases(source, source_game_id, game_id, how) VALUES(?, ?, ?, ?)").use { st ->
                    for (a in r.aliases) { st.bindString(1, a.source); st.bindString(2, a.sourceGameId); st.bindLong(3, a.gameId.toLong()); st.bindString(4, a.how); st.executeInsert() }
                }
                // The big table goes in as multi-row literal statements: far fewer JNI calls than binding six values a row.
                for (chunk in r.playDays.chunked(200)) {
                    val sql = StringBuilder("INSERT INTO play_days(game_id, platform, date, minutes, minutes_known, basis) VALUES ")
                    chunk.forEachIndexed { i, d ->
                        if (i > 0) sql.append(',')
                        sql.append('(').append(d.gameId).append(',').append(Sql.quote(d.platform)).append(',').append(Sql.quote(d.date))
                            .append(',').append(d.minutes).append(',').append(if (d.minutesKnown) 1 else 0).append(',').append(Sql.quote(d.basis)).append(')')
                    }
                    db.execSQL(sql.toString())
                }
                db.compileStatement("INSERT INTO lifetime_totals(game_id, platform, minutes, first_played, as_of, at_least) VALUES(?, ?, ?, ?, ?, ?)").use { st ->
                    for (l in r.lifetime) {
                        st.bindLong(1, l.gameId.toLong()); st.bindString(2, l.platform)
                        l.minutes.let { if (it == null) st.bindNull(3) else st.bindLong(3, it.toLong()) }
                        if (l.firstPlayed == null) st.bindNull(4) else st.bindString(4, l.firstPlayed)
                        st.bindString(5, l.asOf); st.bindLong(6, if (l.atLeast) 1 else 0); st.executeInsert()
                    }
                }
                for (sql in SessionSql.inserts(r.sessions)) db.execSQL(sql)
                db.execSQL(
                    "INSERT INTO source_state(source, state) VALUES('derive', ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state",
                    arrayOf(JSONObject().put("sig", signature).toString()),
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        /**
         * Version 2: a one-off exception to "observations are append-only", removing test data that was never real play:
         * everything from the debug-only fake source (a dummy row an hour, plus its runs and state) and the three
         * `wp7-debounce-test:` alias rows posted by hand in WP7. Also forgets the derive signature so the derived tables are rebuilt.
         */
        val MIGRATION_V2_SQL = listOf(
            "DELETE FROM observations WHERE source = 'fake'",
            "DELETE FROM observations WHERE kind = 'alias' AND dedupe_key LIKE 'wp7-debounce-test:%'",
            "DELETE FROM runs WHERE source = 'fake'",
            "DELETE FROM source_state WHERE source IN ('fake', 'derive')",
        )

        /** Version 3: bytes received and sent by the app's uid during each run (additive; null for older runs). */
        val MIGRATION_V3_SQL = listOf(
            "ALTER TABLE runs ADD COLUMN rx_bytes INTEGER",
            "ALTER TABLE runs ADD COLUMN tx_bytes INTEGER",
        )

        /** Version 4: lifetime_totals.at_least (a lower bound, for imports); forgets the derive signature so the derived tables are rebuilt. */
        val MIGRATION_V4_SQL = listOf(
            "ALTER TABLE lifetime_totals ADD COLUMN at_least INTEGER NOT NULL DEFAULT 0",
            "DELETE FROM source_state WHERE source = 'derive'",
        )

        /** Version 5: artwork (4.2 `art`): one row per source key and role (poster, backdrop, logo); not observations, not exported. Additive. */
        val MIGRATION_V5_SQL = listOf(
            """CREATE TABLE IF NOT EXISTS art (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, role TEXT NOT NULL,
              url TEXT NOT NULL, shape TEXT NOT NULL,
              status TEXT NOT NULL DEFAULT 'pending',
              file TEXT, bytes INTEGER, w INTEGER, h INTEGER, fetched_at TEXT,
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT,
              PRIMARY KEY (source, source_game_id, role)
            )""",
        )

        /**
         * Version 6: achievements and trophies (4.2 `achievements`): one row per source key, `status` 'ok' or 'none' (the game has none). Not observations, not
         * exported (a restore refetches them), not touched by derive. Additive.
         */
        val MIGRATION_V6_SQL = listOf(
            """CREATE TABLE IF NOT EXISTS achievements (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              earned INTEGER NOT NULL, total INTEGER, points_earned INTEGER, points_total INTEGER,
              completed INTEGER NOT NULL DEFAULT 0, last_unlock TEXT, detail_json TEXT,
              fetched_at TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'ok',
              PRIMARY KEY (source, source_game_id)
            )""",
        )

        /**
         * Version 7: artwork becomes image URLs only (the page's browser loads them; nothing is downloaded). `art` is rebuilt without the file columns and
         * with an `origin` ('platform' for the hints of versions 5 and 6, 'sgdb' for SteamGridDB) in its key, keeping the URLs it had; `sgdb_game` holds the
         * SteamGridDB match per game key. The files of the old cache are deleted by [Db.onUpgrade]. Not observations, not exported.
         */
        val MIGRATION_V7_SQL = listOf(
            """CREATE TABLE art_v7 (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, role TEXT NOT NULL,
              origin TEXT NOT NULL DEFAULT 'platform',
              url TEXT NOT NULL DEFAULT '', shape TEXT NOT NULL DEFAULT 'square', w INTEGER, h INTEGER,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id, role, origin)
            )""",
            "INSERT INTO art_v7(source, source_game_id, role, origin, url, shape, status) SELECT source, source_game_id, role, 'platform', url, shape, 'ok' FROM art",
            "DROP TABLE art",
            "ALTER TABLE art_v7 RENAME TO art",
            "DELETE FROM runs WHERE source = 'art'",
            """CREATE TABLE IF NOT EXISTS sgdb_game (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              sgdb_id INTEGER, name TEXT, how TEXT,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id)
            )""",
        )

        /** The loader of [Db.artRows], on any database handle (the report reads through its own). */
        fun artRows(db: SqlDb, gameId: Int?): Pair<Map<Int, List<ArtRow>>, Map<Int, List<SgdbMatchInfo>>> {
            val where = if (gameId == null) "" else " WHERE g.game_id = $gameId"   // an Int, never user text
            val rows = HashMap<Int, MutableList<ArtRow>>()
            db.rawQuery(
                "SELECT g.game_id, a.source, a.source_game_id, a.role, a.origin, a.url, a.shape, a.w, a.h, a.full_url FROM art a " +
                    "JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id${if (where.isEmpty()) " WHERE" else "$where AND"} a.status = 'ok' AND a.url <> ''",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val role = ArtRole.parse(c.getString(3)) ?: continue
                    rows.getOrPut(c.getInt(0)) { ArrayList() }.add(
                        ArtRow(c.getString(1), c.getString(2), role, ArtOrigin.parse(c.getString(4)), c.getString(5), ArtShape.parse(c.getString(6)) ?: ArtShape.SQUARE, if (c.isNull(7)) 0 else c.getInt(7), if (c.isNull(8)) 0 else c.getInt(8),
                            c.getString(9)?.ifEmpty { null }),
                    )
                }
            }
            val matches = HashMap<Int, MutableList<SgdbMatchInfo>>()
            db.rawQuery(
                "SELECT g.game_id, m.source, m.source_game_id, m.status, m.sgdb_id, m.name, m.how FROM sgdb_game m " +
                    "JOIN game_aliases g ON g.source = m.source AND g.source_game_id = m.source_game_id$where",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    matches.getOrPut(c.getInt(0)) { ArrayList() }.add(
                        SgdbMatchInfo(c.getString(1), c.getString(2), ArtStatus.parse(c.getString(3)), if (c.isNull(4)) null else c.getLong(4), c.getString(5), c.getString(6)),
                    )
                }
            }
            return rows to matches
        }

        /**
         * Version 8: `ach_dates`, rough "when played" dates for Xbox titles of unknown play time, from the unlock times of their earned achievements (one fetch
         * per title, see core/ach/XboxDates.kt): first and last unlock (ISO UTC), the number of distinct unlock days (local, LocalZone), the earned count at the
         * fetch (a refetch happens only when it rises), and `status` ok | none (answered, no dated unlock) | failed. Not observations, not exported, not derived,
         * never play days. Additive.
         */
        val MIGRATION_V8_SQL = listOf(
            """CREATE TABLE IF NOT EXISTS ach_dates (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              earned INTEGER NOT NULL, status TEXT NOT NULL,
              first_unlock TEXT, last_unlock TEXT, unlock_days INTEGER NOT NULL DEFAULT 0,
              fetched_at TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id)
            )""",
        )

        /**
         * Version 9: forget `ach_dates` rows with status "none". The first version stored "none" for a title whose 360 list it never got to ask (budget spent
         * after an empty One list), and "none" is never asked again; the titles are asked once more, 360 list first. Personal data is untouched.
         */
        val MIGRATION_V9_SQL = listOf("DELETE FROM ach_dates WHERE status = 'none'")

        /**
         * Version 10: the made-up Mac session from the WP0 receiver check (source mac, dedupe_key acc-test-1, game "T") left in the live database. Its
         * observation goes, and clearing the derive state makes the next run rebuild the derived tables without it (as version 2 did).
         */
        val MIGRATION_V10_SQL = listOf(
            "DELETE FROM observations WHERE source = 'mac' AND dedupe_key = 'acc-test-1'",
            "DELETE FROM source_state WHERE source = 'derive'",
        )

        /**
         * Version 12: IGDB game details (4.2 `igdb_game`, `igdb_meta`). `igdb_game` is the IGDB match per game key (like `sgdb_game`; the user's pins are also `art` observations
         * with `use` igdb and come back by [Db.replayArt]); `igdb_meta` is one trimmed JSON per IGDB id (core/igdb/IgdbMeta.kt) with its genres and first release date
         * in columns for the Games list. Not observations, not exported (a restore refetches), not derived. Additive.
         */
        val MIGRATION_V12_SQL = listOf(
            """CREATE TABLE IF NOT EXISTS igdb_game (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL,
              igdb_id INTEGER, name TEXT, how TEXT,
              status TEXT NOT NULL DEFAULT 'ok',
              tries INTEGER NOT NULL DEFAULT 0, next_try TEXT, checked_at TEXT,
              PRIMARY KEY (source, source_game_id)
            )""",
            """CREATE TABLE IF NOT EXISTS igdb_meta (
              id INTEGER PRIMARY KEY, json TEXT NOT NULL, fetched_at TEXT NOT NULL,
              genres TEXT, released TEXT
            )""",
        )

        /**
         * Version 13: `ach_items`, one row per achievement or trophy of a source key (core/ach/AchItems.kt), the input of story completion (core/ach/Story.kt). Not
         * observations, not exported (a restore refetches), not derived. `grp` is the PSN trophy group (NULL = base game). About 220 bytes a row. Additive.
         */
        val MIGRATION_V13_SQL = listOf(
            """CREATE TABLE IF NOT EXISTS ach_items (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, ach_id TEXT NOT NULL,
              name TEXT NOT NULL, description TEXT,
              earned INTEGER NOT NULL DEFAULT 0, earned_at TEXT, rarity REAL, hidden INTEGER NOT NULL DEFAULT 0,
              grp TEXT, fetched_at TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id, ach_id)
            ) WITHOUT ROWID""",
        )

        /**
         * Version 14: `story_result`, one row per derived game id: the story answer precomputed from `ach_items`, IGDB details and the `story` observations (4.2). Not
         * observations, not exported, not touched by derive; `sig` is the signature of the inputs the row was computed from (core/ach/StoryResults.kt), so a recompute
         * only redoes the games whose inputs changed. Additive; the table starts empty and the first recompute fills it.
         */
        val MIGRATION_V14_SQL = listOf(
            """CREATE TABLE IF NOT EXISTS story_result (
              game_id INTEGER PRIMARY KEY,
              state TEXT NOT NULL, confidence TEXT, manual INTEGER NOT NULL DEFAULT 0,
              ach_name TEXT, finished_at TEXT, members TEXT, why TEXT NOT NULL DEFAULT '', sig TEXT NOT NULL
            )""",
        )

        /**
         * Version 15: the icon address of each achievement (`icon`, an allow-listed image URL; the browser loads it, nothing is downloaded) and Steam's grey
         * variant (`icon_locked`). NULL until the items are re-fetched (PSN, Xbox) or the Steam schema is read (backfill, core/ach/AchItems.kt `iconPlan`). Additive.
         */
        val MIGRATION_V15_SQL = listOf(
            "ALTER TABLE ach_items ADD COLUMN icon TEXT",
            "ALTER TABLE ach_items ADD COLUMN icon_locked TEXT",
        )

        /**
         * Version 16: derive now writes the `exact` rows of `sessions` (Mac agent and phone sessions; the table was never filled before). No schema change:
         * forgetting the derive signature makes the next run rebuild once, so the sessions already stored as observations appear without waiting for a new one.
         */
        val MIGRATION_V16_SQL = listOf("DELETE FROM source_state WHERE source = 'derive'")

        // Recheck old Android name matches and misses once. Keep pins and refresh their details for the new field.
        val MIGRATION_V17_SQL = listOf(
            "ALTER TABLE igdb_meta ADD COLUMN cover_id TEXT",
            "UPDATE igdb_meta SET fetched_at = '' WHERE id IN (SELECT igdb_id FROM igdb_game WHERE source = 'android')",
            "DELETE FROM igdb_game WHERE source = 'android' AND how IS NOT 'user'",
        )

        val MIGRATION_V18_SQL = listOf(
            "CREATE TABLE IF NOT EXISTS android_icons (package TEXT PRIMARY KEY, png BLOB NOT NULL) WITHOUT ROWID",
        )

        /**
         * Version 19: `art.full_url`, the full-size image of a SteamGridDB poster (the stored `url` is the 267x400 thumb, soft on the game page's big poster).
         * NULL on rows stored before it: the SteamGridDB phase backfills those last, one grids request each, keeping the same picture (core/art/Sgdb.kt). Additive.
         */
        val MIGRATION_V19_SQL = listOf(
            "ALTER TABLE art ADD COLUMN full_url TEXT",
        )

        /** The stored IGDB matches of every game (or of [gameId] only), through `game_aliases`. */
        fun igdbMatches(db: SqlDb, gameId: Int?): Map<Int, List<IgdbMatchInfo>> {
            val where = if (gameId == null) "" else " WHERE g.game_id = $gameId"   // an Int, never user text
            val out = HashMap<Int, MutableList<IgdbMatchInfo>>()
            db.rawQuery(
                "SELECT g.game_id, m.source, m.source_game_id, m.status, m.igdb_id, m.name, m.how, i.cover_id FROM igdb_game m " +
                    "LEFT JOIN igdb_meta i ON i.id = m.igdb_id AND m.source = 'android' " +
                    "JOIN game_aliases g ON g.source = m.source AND g.source_game_id = m.source_game_id$where",
                null,
            ).use { c ->
                while (c.moveToNext()) out.getOrPut(c.getInt(0)) { ArrayList() }.add(
                    IgdbMatchInfo(c.getString(1), c.getString(2), ArtStatus.parse(c.getString(3)), if (c.isNull(4)) null else c.getLong(4), c.getString(5), c.getString(6), c.getString(7)),
                )
            }
            return out
        }

        /** Genres and first release date of every game that has stored IGDB details: one query, no JSON parsed (the Games list's filter and sort). */
        fun igdbBriefs(db: SqlDb): Map<Int, IgdbBrief> {
            val out = HashMap<Int, IgdbBrief>()
            db.rawQuery(
                "SELECT a.game_id, m.genres, m.released FROM igdb_game g JOIN igdb_meta m ON m.id = g.igdb_id " +
                    "JOIN game_aliases a ON a.source = g.source AND a.source_game_id = g.source_game_id WHERE g.status = 'ok' " +
                    "ORDER BY a.game_id, CASE WHEN g.how = 'user' THEN 0 ELSE 1 END, " +
                    // the same match as the game page (IgdbPick.select), so the card's date and genres are the ones the page shows
                    "$IGDB_SOURCE_RANK, g.source, g.source_game_id",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getInt(0)
                    if (!out.containsKey(id)) out[id] = IgdbMeta.brief(c.getString(1), c.getString(2))
                }
            }
            return out
        }

        /**
         * SteamGridDB art for saved-page keys (Start Playing and played games share the `start` key by IGDB id), in two queries for the whole set,
         * picked as [savedArt] picks one game's. Keys with no match row are left out.
         */
        fun savedArtAll(db: SqlDb, keys: Collection<KeyRef>): Map<KeyRef, GameArt> {
            val wanted = keys.toHashSet()
            if (wanted.isEmpty()) return emptyMap()
            val source = WantToPlay.PAGE_SOURCE
            val infos = HashMap<KeyRef, SgdbMatchInfo>()
            db.rawQuery("SELECT source_game_id, status, sgdb_id, name, how FROM sgdb_game WHERE source = ?", arrayOf(source)).use { c ->
                while (c.moveToNext()) {
                    val key = KeyRef(source, c.getString(0))
                    if (key in wanted) infos[key] = SgdbMatchInfo(source, key.sourceGameId, ArtStatus.parse(c.getString(1)), if (c.isNull(2)) null else c.getLong(2), c.getString(3), c.getString(4))
                }
            }
            if (infos.isEmpty()) return emptyMap()
            val rows = HashMap<KeyRef, MutableList<ArtRow>>()
            db.rawQuery("SELECT source_game_id, role, url, shape, w, h, full_url FROM art WHERE source = ? AND origin = 'sgdb' AND status = 'ok'", arrayOf(source)).use { c ->
                while (c.moveToNext()) {
                    val key = KeyRef(source, c.getString(0))
                    if (key !in infos) continue
                    val role = ArtRole.parse(c.getString(1)) ?: continue
                    val shape = ArtShape.parse(c.getString(3)) ?: continue
                    rows.getOrPut(key) { ArrayList() }.add(ArtRow(source, key.sourceGameId, role, ArtOrigin.SGDB, c.getString(2), shape, c.getInt(4), c.getInt(5), c.getString(6)?.ifEmpty { null }))
                }
            }
            return infos.mapValues { (key, info) -> ArtPick.choose(rows[key].orEmpty(), listOf(info)) }
        }

        /** Genres and first release date by IGDB id, for the given ids that have stored details (games marked as played from IGDB). */
        fun playedBriefs(db: SqlDb, ids: Collection<Long>): Map<Long, IgdbBrief> {
            val out = HashMap<Long, IgdbBrief>()
            for (chunk in ids.distinct().chunked(500)) {
                db.rawQuery("SELECT id, genres, released FROM igdb_meta WHERE id IN (${chunk.joinToString(",") { "?" }})", chunk.map { it.toString() }.toTypedArray()).use { c ->
                    while (c.moveToNext()) out[c.getLong(0)] = IgdbMeta.brief(c.getString(1), c.getString(2))
                }
            }
            return out
        }

        /** The given IGDB ids, in order, with no `igdb_meta` row at all (a `{}` row is a cached miss and counts as present). */
        fun igdbMetaMissing(db: SqlDb, ids: Collection<Long>): List<Long> {
            val wanted = ids.distinct()
            val present = HashSet<Long>()
            for (chunk in wanted.chunked(500)) {
                db.rawQuery("SELECT id FROM igdb_meta WHERE id IN (${chunk.joinToString(",") { "?" }})", chunk.map { it.toString() }.toTypedArray()).use { c ->
                    while (c.moveToNext()) present.add(c.getLong(0))
                }
            }
            return wanted.filter { it !in present }
        }

        /** SQL rank of an `igdb_game g` row's key, the order IgdbPick.select uses: every pick of a merged game's IGDB match must agree with the game page. */
        const val IGDB_SOURCE_RANK = "CASE g.source WHEN 'steam' THEN 0 WHEN 'psn' THEN 1 WHEN 'xbox' THEN 2 WHEN 'nintendo' THEN 3 ELSE 9 END"

        /** One game's IGDB data for its page: the match in use, its details, and which similar games and DLC are in the library (null when nothing is stored for the game). */
        fun igdbDetail(db: SqlDb, gameId: Int): IgdbDetail? {
            val matches = igdbMatches(db, gameId)[gameId].orEmpty()
            val sel = IgdbPick.select(matches) ?: return null
            return cachedDetail(db, sel.igdbId, gameId, sel, matches)
        }

        fun savedIgdbDetail(db: SqlDb, id: Long) = cachedDetail(db, id, 0, null, emptyList())

        private fun cachedInfo(db: SqlDb, id: Long) =
            db.rawQuery("SELECT json FROM igdb_meta WHERE id = ?", arrayOf(id.toString())).use { if (it.moveToFirst()) IgdbMeta.parse(it.getString(0)) else null }

        private fun cachedDetail(db: SqlDb, igdbId: Long?, gameId: Int, sel: IgdbMatchInfo?, matches: List<IgdbMatchInfo>): IgdbDetail {
            val info = igdbId?.let { cachedInfo(db, it) }
            val ids = (info?.similar.orEmpty() + info?.addons.orEmpty()).map { it.id }.distinct()
            return IgdbDetail(sel, info, libraryKeys(db, ids, gameId), matches)
        }

        fun libraryKeys(db: SqlDb, ids: List<Long>, gameId: Int = 0): Map<Long, KeyRef> {
            val library = HashMap<Long, KeyRef>()
            if (ids.isNotEmpty()) {
                db.rawQuery(
                    "SELECT m.igdb_id, m.source, m.source_game_id FROM igdb_game m JOIN game_aliases a ON a.source = m.source AND a.source_game_id = m.source_game_id " +
                        "WHERE m.status = 'ok' AND a.game_id <> $gameId AND m.igdb_id IN (${ids.joinToString(",")}) ORDER BY m.source, m.source_game_id",   // Longs, never user text
                    null,
                ).use { c -> while (c.moveToNext()) library.putIfAbsent(c.getLong(0), KeyRef(c.getString(1), c.getString(2))) }
            }
            return library
        }

        /** INSERT OR IGNORE on dedupe_key, inside whatever transaction the caller has open. */
        fun insertRows(db: SqlDb, list: List<Observation>): IngestResult {
            if (list.isEmpty()) return IngestResult(0, 0)
            var stored = 0
            db.compileStatement(
                "INSERT OR IGNORE INTO observations(source, kind, observed_at, source_game_id, title, platform, payload, dedupe_key) VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { st ->
                fun text(i: Int, v: String?) = if (v == null) st.bindNull(i) else st.bindString(i, v)
                for (o in list) {
                    st.clearBindings()
                    text(1, o.source); text(2, o.kind.wire); text(3, o.observedAt); text(4, o.sourceGameId)
                    text(5, o.title); text(6, o.platform); text(7, o.payload.toString()); text(8, o.dedupeKey)
                    if (st.executeInsert() != -1L) stored++
                }
            }
            return IngestResult(stored, list.size - stored)
        }

        const val ART_APPLIED = "art_applied"
        const val IGDB_APPLIED = "igdb_applied"

        /**
         * Version 11: every `sgdb_game` row the user decided (a hand pin, or "use the platforms' art") gets one `art` observation (core/art/ArtDecision.kt), so
         * the backup holds them. The tables already reflect them, so the applied marker is set to the highest id: nothing is replayed (and no image refetched).
         */
        fun migrateV11(db: SqlDb) {
            val rows = ArrayList<SgdbUserRow>()
            db.rawQuery("SELECT source, source_game_id, sgdb_id, how, status FROM sgdb_game WHERE how = 'user' OR status = 'cleared'", null).use { c ->
                while (c.moveToNext()) rows.add(SgdbUserRow(c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getLong(2), c.getString(3), c.getString(4)))
            }
            if (rows.isEmpty()) return
            val at = Instant.now()
            insertRows(db, ArtDecisions.fromExistingRows(rows, at))
            val max = db.rawQuery("SELECT MAX(id) FROM observations WHERE kind = 'art'", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
            db.execSQL(
                "INSERT INTO source_state(source, state) VALUES(?, ?) ON CONFLICT(source) DO UPDATE SET state = excluded.state",
                arrayOf(ART_APPLIED, JSONObject().put("id", max).toString()),
            )
        }

        val MIGRATIONS: Map<Int, (SqlDb) -> Unit> = mapOf(
            2 to { db -> MIGRATION_V2_SQL.forEach(db::execSQL) },
            3 to { db -> MIGRATION_V3_SQL.forEach(db::execSQL) },
            4 to { db -> MIGRATION_V4_SQL.forEach(db::execSQL) },
            5 to { db -> MIGRATION_V5_SQL.forEach(db::execSQL) },
            6 to { db -> MIGRATION_V6_SQL.forEach(db::execSQL) },
            7 to { db -> MIGRATION_V7_SQL.forEach(db::execSQL) },
            8 to { db -> MIGRATION_V8_SQL.forEach(db::execSQL) },
            9 to { db -> MIGRATION_V9_SQL.forEach(db::execSQL) },
            10 to { db -> MIGRATION_V10_SQL.forEach(db::execSQL) },
            11 to { db -> migrateV11(db) },
            12 to { db -> MIGRATION_V12_SQL.forEach(db::execSQL) },
            13 to { db -> MIGRATION_V13_SQL.forEach(db::execSQL) },
            14 to { db -> MIGRATION_V14_SQL.forEach(db::execSQL) },
            15 to { db -> MIGRATION_V15_SQL.forEach(db::execSQL) },
            16 to { db -> MIGRATION_V16_SQL.forEach(db::execSQL) },
            17 to { db -> MIGRATION_V17_SQL.forEach(db::execSQL) },
            18 to { db -> MIGRATION_V18_SQL.forEach(db::execSQL) },
            19 to { db -> MIGRATION_V19_SQL.forEach(db::execSQL) },
        )

        val SCHEMA_V1 = listOf(
            """CREATE TABLE observations (
              id          INTEGER PRIMARY KEY,
              source      TEXT NOT NULL,
              kind        TEXT NOT NULL,
              observed_at TEXT NOT NULL,
              source_game_id TEXT,
              title       TEXT,
              platform    TEXT,
              payload     TEXT NOT NULL,
              dedupe_key  TEXT UNIQUE
            )""",
            "CREATE TABLE games (id INTEGER PRIMARY KEY, name TEXT NOT NULL)",
            """CREATE TABLE game_aliases (
              source TEXT NOT NULL, source_game_id TEXT NOT NULL, game_id INTEGER NOT NULL,
              how TEXT NOT NULL,
              PRIMARY KEY (source, source_game_id)
            )""",
            """CREATE TABLE play_days (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, date TEXT NOT NULL,
              minutes INTEGER NOT NULL,
              minutes_known INTEGER NOT NULL,
              basis TEXT NOT NULL,
              PRIMARY KEY (game_id, platform, date)
            )""",
            """CREATE TABLE lifetime_totals (
              game_id INTEGER NOT NULL, platform TEXT NOT NULL, minutes INTEGER, first_played TEXT, as_of TEXT NOT NULL,
              PRIMARY KEY (game_id, platform)
            )""",
            """CREATE TABLE sessions (
              id INTEGER PRIMARY KEY, game_id INTEGER, platform TEXT NOT NULL, start TEXT NOT NULL, end TEXT,
              basis TEXT NOT NULL
            )""",
            """CREATE TABLE runs (source TEXT NOT NULL, started_at TEXT NOT NULL, finished_at TEXT, ok INTEGER NOT NULL,
                               error TEXT, count INTEGER, cpu_ms INTEGER)""",
            "CREATE TABLE source_state (source TEXT PRIMARY KEY, state TEXT NOT NULL)",
        )
    }
}
