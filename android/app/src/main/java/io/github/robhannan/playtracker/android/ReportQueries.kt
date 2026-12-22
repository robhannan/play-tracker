package io.github.robhannan.playtracker.android

import io.github.robhannan.playtracker.core.report.WantToPlay
import io.github.robhannan.playtracker.core.report.PlayedChoice
import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import android.content.Context
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.report.HiddenGame
import android.database.sqlite.SQLiteDatabase
import io.github.robhannan.playtracker.core.ach.Dlc
import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.report.AchView
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.Story
import io.github.robhannan.playtracker.core.ach.StoryOverrides
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.goals.GoalSheet
import io.github.robhannan.playtracker.core.goals.Goals
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.report.StoryBrief
import io.github.robhannan.playtracker.core.report.StoryChoice
import io.github.robhannan.playtracker.core.report.StoryChoiceKey
import io.github.robhannan.playtracker.core.report.StoryDetail
import io.github.robhannan.playtracker.core.derive.SessionSql
import io.github.robhannan.playtracker.core.derive.Totals
import io.github.robhannan.playtracker.core.sources.XboxEdition
import org.json.JSONObject
import io.github.robhannan.playtracker.core.art.ImageChoices
import io.github.robhannan.playtracker.core.report.ArtPick
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.GameDetail
import io.github.robhannan.playtracker.core.report.GamePage
import io.github.robhannan.playtracker.core.report.Html
import io.github.robhannan.playtracker.core.report.ReportFact
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.ReportCandidate
import io.github.robhannan.playtracker.core.report.ReportData
import io.github.robhannan.playtracker.core.report.ReportDay
import io.github.robhannan.playtracker.core.report.ReportGame
import io.github.robhannan.playtracker.core.report.ReportItem
import io.github.robhannan.playtracker.core.report.ReportKey
import io.github.robhannan.playtracker.core.report.ReportSession
import io.github.robhannan.playtracker.core.report.ReportSource
import io.github.robhannan.playtracker.core.report.ReportTotal
import io.github.robhannan.playtracker.core.report.Fmt
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.report.HeatUnk
import io.github.robhannan.playtracker.core.report.HeatPlay
import io.github.robhannan.playtracker.core.report.Heatmap
import io.github.robhannan.playtracker.core.report.Weeks
import io.github.robhannan.playtracker.core.report.ReplayInput
import io.github.robhannan.playtracker.core.report.ReplayUnlock
import io.github.robhannan.playtracker.core.report.Replay
import io.github.robhannan.playtracker.core.report.ReplayPage
import io.github.robhannan.playtracker.core.WebHooks
import io.github.robhannan.playtracker.core.iso
import java.time.Instant

/**
 * The report's queries (thin: SQL in, the data classes of core/report out) and the receiver's two hooks. Reads only, except
 * [ReportWeb.resolve], which runs in the main process (the only writer). Works on any db with the schema, so the debug
 * benchmark can time it on a scratch file.
 */
object ReportQueries {
    /** Everything the page shows. [expectedSources] are listed as "not run yet" until they have a run. */
    fun load(db: SQLiteDatabase, now: Instant, expectedSources: List<String> = emptyList()): ReportData {
        val today = Weeks.today(now)
        val since = Weeks.monday(today).minusDays(7).toString()
        val games = loadGames(db, null)
        val days = loadDays(db, since)
        val heat = loadHeat(db, today)
        val prefsByKey = Db.prefsByKey(db)
        val gamePrefs = games.mapNotNull { game ->
            val decisions = game.keys.flatMap { prefsByKey[it.ref].orEmpty() }
            if (decisions.isEmpty()) null else game.id to io.github.robhannan.playtracker.core.prefs.Prefs.current(decisions)
        }.toMap()
        val picks = imageChoices(db)
        val wanted = Db.wantedGames(db)
        val played = Db.playedGames(db).values.toList()
        val playedSgdb = Db.savedArtAll(db, played.map { it.artworkEntry.pageKey })
        return ReportData(
            now, games, days, loadSessions(db, since), loadTotals(db), loadSources(db, expectedSources), loadItems(db), loadArt(db, picks = picks), withGoals(loadAch(db), loadGoals(db)),
            heat.daily, loadTrackedSince(db), heat.imported, Db.igdbBriefs(db), heat.games, loadUnknownDays(db, today), loadStory(db), loadReportedLast(db), hiddenGames(db),
            loadSeenAt(db, since), wantedGames = wanted, savedPosters = savedPosters(db, picks), droppedKeys = Db.droppedKeys(db), gamePrefs = gamePrefs,
            wantReleases = wantReleases(db, wanted), playedGames = played, playedIgdb = Db.playedBriefs(db, played.map { it.igdbId }), pageSgdbLinked = pageSgdbLinked(db),
            playedArt = played.mapNotNull { p -> playedSgdb[p.artworkEntry.pageKey]?.let { p.pageKey to picks.applyTo(it) } }.toMap(), olderPlayDates = heat.olderPlayDates,
            recentManualFinishes = DbStoryStore(db).recentManualFinishes(today.minusDays(1).atStartOfDay(Totals.LONDON).toInstant()),
            playedPrefs = played.associate { it.pageKey to io.github.robhannan.playtracker.core.prefs.Prefs.current(prefsByKey[it.pageKey].orEmpty()) },
            playedCompletions = if (played.isEmpty()) emptyMap() else DbStoryStore(db).playedCompletions().mapValues { (_, r) ->
                StoryBrief(r.state, r.finishedAt, manual = true)
            },
        )
    }

    fun hiddenGames(db: SQLiteDatabase): List<HiddenGame> =
        Derive.hiddenGames(Db.visibilityDecisions(db)).entries.groupBy({ it.value }, { KeyRef(it.key.source, it.key.sourceGameId) })
            .map { (decision, keys) -> HiddenGame(decision.title ?: keys.first().sourceGameId, keys) }
            .sortedBy { it.name.lowercase() }

    /**
     * When each game's day-only play (Nintendo's daily minutes, platform totals) was last seen per platform since [since]: the latest `observed_at` of a
     * `daily` or `total` observation. Sources store these only when something changed (the dedupe key holds the minutes), so it is when new play arrived.
     */
    private fun loadSeenAt(db: SQLiteDatabase, since: String): Map<Pair<Int, String>, Instant> {
        val out = HashMap<Pair<Int, String>, Instant>()
        db.rawQuery(
            "SELECT g.game_id, o.platform, MAX(o.observed_at) FROM observations o JOIN game_aliases g ON g.source = o.source AND g.source_game_id = o.source_game_id " +
                "WHERE o.kind IN ('daily', 'total') AND o.source NOT LIKE 'import:%' AND o.platform IS NOT NULL AND o.observed_at >= ? GROUP BY g.game_id, o.platform",
            arrayOf(since),
        ).use { c ->
            while (c.moveToNext()) {
                val at = runCatching { Instant.parse(c.getString(2)) }.getOrNull() ?: continue
                out.merge(c.getInt(0) to c.getString(1), at) { a, b -> maxOf(a, b) }
            }
        }
        return out
    }

    /** Match the detail page's latest total per alias and platform, including dates before the heatmap window. */
    private fun loadReportedLast(db: SQLiteDatabase): Map<Int, java.time.LocalDate> {
        val out = HashMap<Int, java.time.LocalDate>()
        db.rawQuery(
            "SELECT g.game_id, o.payload FROM observations o JOIN game_aliases g ON g.source = o.source AND g.source_game_id = o.source_game_id " +
                "WHERE o.id IN (SELECT MAX(id) FROM observations WHERE kind = 'total' GROUP BY source, source_game_id, platform)",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val day = ReportFact.lastPlayedDay(c.getString(1)) ?: continue
                out.merge(c.getInt(0), day) { a, b -> maxOf(a, b) }
            }
        }
        return out
    }

    private class Heat(val daily: Map<java.time.LocalDate, Int>, val imported: Map<java.time.LocalDate, Int>, val games: Map<java.time.LocalDate, List<HeatPlay>>,
        val olderPlayDates: Map<Int, java.time.LocalDate>)

    /**
     * The year heatmap's play data in one grouped query over the last [Heatmap.WINDOW_DAYS] days: minutes per game, platform and day, tracked and imported (basis `import`,
     * Sony's data report) kept apart. From it: minutes per day with tracked play (key present = active), minutes per day of imported play (used only where
     * there is no tracked play), and the games of each day for its text.
     */
    private fun loadHeat(db: SQLiteDatabase, today: java.time.LocalDate): Heat {
        val since = today.minusDays((Heatmap.WINDOW_DAYS - 1).toLong())
        val older = HashMap<Int, java.time.LocalDate>()
        val daily = HashMap<java.time.LocalDate, Int>()
        val imported = HashMap<java.time.LocalDate, Int>()
        val games = HashMap<java.time.LocalDate, MutableList<HeatPlay>>()
        db.rawQuery(
            "SELECT date, game_id, basis = 'import', SUM(minutes), MAX(minutes_known), platform FROM play_days WHERE date >= ? OR substr(date, 6) = ? GROUP BY date, game_id, platform, basis = 'import'",
            arrayOf(since.toString(), today.toString().substring(5)),
        ).use { c ->
            while (c.moveToNext()) {
                val date = Fmt.parseDate(c.getString(0)) ?: continue
                // Only the spotlight uses matching calendar dates outside the heatmap.
                if (date < since) {
                    older.merge(c.getInt(1), date, ::maxOf)
                    continue
                }
                val imp = c.getInt(2) == 1
                val m = c.getInt(3)
                (if (imp) imported else daily).merge(date, m, Int::plus)
                games.getOrPut(date) { ArrayList() }.add(HeatPlay(c.getInt(1), m, c.getInt(4) == 1, imp, c.getString(5) ?: ""))
            }
        }
        return Heat(daily, imported, games, older)
    }

    /**
     * Evidence of play without time, per game and local day: earned achievements and trophies (Steam, PlayStation, Xbox, and Google Play Games under the phone's
     * `android` key: `ach_items`, earned with a time) and the last-played times the platforms reported (every distinct `last_played` of the stored `total` snapshots
     * of Steam, PSN, Xbox and `android`, the last one from Google Play Games, not just the latest). A day with the phone's sessions already has play, so it is not listed.
     * Two aggregate queries by game and UTC hour (some hundreds of rows, not one per item or snapshot, and no JSON function: the hour is cut out of the payload
     * text); [Heatmap.unknownDays] converts each hour to its Europe/London day.
     */
    private fun loadUnknownDays(db: SQLiteDatabase, today: java.time.LocalDate): Map<java.time.LocalDate, List<HeatUnk>> {
        val since = today.minusDays(Heatmap.WINDOW_DAYS.toLong()).toString()   // a day earlier than the window: UTC against London
        val ach = ArrayList<Heatmap.HourRow>()
        db.rawQuery(
            "SELECT g.game_id, substr(a.earned_at, 1, 13), COUNT(*) FROM ach_items a JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id " +
                "WHERE a.earned = 1 AND a.earned_at >= ? AND a.source IN ('steam', 'psn', 'xbox', 'android') GROUP BY g.game_id, substr(a.earned_at, 1, 13)", arrayOf(since),
        ).use { c -> while (c.moveToNext()) ach.add(Heatmap.HourRow(c.getInt(0), c.getString(1), c.getInt(2))) }
        val last = ArrayList<Heatmap.HourRow>()
        val tag = "\"last_played\":\""
        db.rawQuery(
            "SELECT g.game_id, substr(o.payload, instr(o.payload, ?) + ${tag.length}, 13) AS h FROM observations o JOIN game_aliases g ON g.source = o.source AND g.source_game_id = o.source_game_id " +
                "WHERE o.kind = 'total' AND o.source IN ('steam', 'psn', 'xbox', 'android') AND instr(o.payload, ?) > 0 GROUP BY g.game_id, h HAVING h >= ?", arrayOf(tag, tag, since),
        ).use { c -> while (c.moveToNext()) last.add(Heatmap.HourRow(c.getInt(0), c.getString(1))) }
        return Heatmap.unknownDays(ach, last)
    }

    /** The stored story answer of every game. Only collections and DLC need their members here. */
    private fun loadStory(db: SQLiteDatabase): Map<Int, StoryBrief> {
        val out = HashMap<Int, StoryBrief>()
        db.rawQuery("SELECT game_id, state, finished_at, manual, CASE WHEN instr(members, '\"campaign\"') > 0 OR instr(members, '\"dlc\"') > 0 THEN members END FROM story_result", null).use { c ->
            while (c.moveToNext()) StoryState.parse(c.getString(1))?.let { state ->
                val campaigns = if (c.isNull(4)) emptyList() else StoryResult.parseMembers(c.getString(4)).second.filter { it.campaign != null }
                out[c.getInt(0)] = StoryBrief(state, c.getString(2), c.getInt(3) == 1, campaigns, Dlc.decode(c.getString(4)))
            }
        }
        return out
    }

    /** Read the items once for both the achievement list and the story picker, even before a story result exists. */
    private fun loadItems(db: SQLiteDatabase, keys: List<ReportKey>): List<AchItem> = keys.flatMap { k ->
        db.rawQuery(
            "SELECT ach_id, name, earned, icon, icon_locked, grp, description, earned_at, hidden, rarity FROM ach_items " +
                "WHERE source = ? AND source_game_id = ? ORDER BY name COLLATE NOCASE, ach_id", arrayOf(k.source, k.sourceGameId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(AchItem(
                    k.source, k.sourceGameId, c.getString(0), c.getString(1), c.getString(6), c.getInt(2) == 1,
                    c.getString(7), rarity = if (c.isNull(9)) null else c.getDouble(9),
                    hidden = c.getInt(8) == 1, group = c.getString(5), icon = c.getString(3), iconLocked = c.getString(4),
                ))
            }
        }
    }

    private fun loadStoryDetail(db: SQLiteDatabase, items: List<AchItem>, gameId: Int): StoryDetail? {
        val r = DbStoryStore.result(db, gameId) ?: return null
        val groups = items.groupBy { it.source to it.sourceGameId }.map { (key, list) ->
            StoryChoiceKey(key.first, key.second, list.map {
                StoryChoice(it.achId, it.name, it.earned, it.icon, it.iconLocked, Story.isAdditional(it.group, it.name, it.description))
            })
        }
        return StoryDetail(r, groups)
    }

    /** The local date of the first run of any source: tracking began then, even if the first play came later. Null when nothing has run. */
    private fun loadTrackedSince(db: SQLiteDatabase): String? =
        db.rawQuery("SELECT MIN(started_at) FROM runs", null).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) runCatching { Instant.parse(c.getString(0)).atZone(Totals.LONDON).toLocalDate().toString() }.getOrNull() else null
        }

    /**
     * Everything a year's Replay needs (`core/report/Replay.kt`), cut to [year] on the local calendar. A handful of grouped or year-bounded queries: play days
     * (tracked and imported), exact sessions, unlocks, days known only from unlocks or reported last-played times, each game's first known play, finished
     * stories and lists completed in the year. UTC bounds carry a day's margin either side; [io.github.robhannan.playtracker.core.report.Replay.compute]
     * keeps only what falls in the local year.
     */
    fun loadReplay(db: SQLiteDatabase, now: Instant, year: Int): ReplayInput {
        val from = "$year-01-01"
        val to = "$year-12-31"
        val utcFrom = "${year - 1}-12-31"
        val utcTo = "${year + 1}-01-02"
        val days = db.rawQuery("SELECT game_id, platform, date, minutes, minutes_known, basis FROM play_days WHERE date >= ? AND date <= ?", arrayOf(from, to)).use { c ->
            val out = ArrayList<ReportDay>(c.count)
            while (c.moveToNext()) out.add(ReportDay(c.getInt(0), c.getString(1), c.getString(2), c.getInt(3), c.getInt(4) == 1, c.getString(5) ?: ""))
            out
        }
        val sessions = db.rawQuery("SELECT game_id, platform, start, end, basis FROM sessions WHERE game_id IS NOT NULL AND end IS NOT NULL AND start >= ? AND start < ?", arrayOf(utcFrom, utcTo)).use { c ->
            val out = ArrayList<ReportSession>()
            while (c.moveToNext()) out.add(ReportSession(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4)))
            out
        }
        val unlocks = ArrayList<ReplayUnlock>()
        val achHours = ArrayList<Heatmap.HourRow>()
        db.rawQuery(
            "SELECT g.game_id, i.name, i.earned_at, i.rarity, i.icon, i.source FROM ach_items i JOIN game_aliases g ON g.source = i.source AND g.source_game_id = i.source_game_id " +
                "WHERE i.earned = 1 AND i.earned_at >= ? AND i.earned_at < ?", arrayOf(utcFrom, utcTo),
        ).use { c ->
            while (c.moveToNext()) {
                val at = c.getString(2) ?: continue
                unlocks.add(ReplayUnlock(c.getInt(0), c.getString(1), at, if (c.isNull(3)) null else c.getDouble(3), c.getString(4), c.getString(5)))
                if (at.length >= 13) achHours.add(Heatmap.HourRow(c.getInt(0), at.substring(0, 13)))
            }
        }
        val last = ArrayList<Heatmap.HourRow>()
        val tag = "\"last_played\":\""
        db.rawQuery(
            "SELECT g.game_id, substr(o.payload, instr(o.payload, ?) + ${tag.length}, 13) AS h FROM observations o JOIN game_aliases g ON g.source = o.source AND g.source_game_id = o.source_game_id " +
                "WHERE o.kind = 'total' AND o.source IN ('steam', 'psn', 'xbox', 'android') AND instr(o.payload, ?) > 0 GROUP BY g.game_id, h HAVING h >= ? AND h < ?", arrayOf(tag, tag, utcFrom, utcTo),
        ).use { c -> while (c.moveToNext()) last.add(Heatmap.HourRow(c.getInt(0), c.getString(1))) }
        return ReplayInput(
            now, year, loadGames(db, null), days, sessions, unlocks, Heatmap.unknownDays(achHours, last), loadFirstSeen(db), loadFinished(db, year), loadCompleted(db, year, utcFrom, utcTo),
            loadArt(db), loadReplayYears(db), loadTrackedSince(db)?.let { Fmt.parseDate(it) },
        )
    }

    /**
     * Each game's earliest known play, any year: its first play day, a platform's first-played date, its first unlock. A game with play from before tracking
     * and no first-played date (a Steam lifetime, an Xbox "played") is old: it gets 1970-01-01, so a Replay never calls it new.
     */
    private fun loadFirstSeen(db: SQLiteDatabase): Map<Int, java.time.LocalDate> {
        val out = HashMap<Int, java.time.LocalDate>()
        fun put(id: Int, d: java.time.LocalDate?) { if (d != null) out.merge(id, d) { a, b -> if (a.isBefore(b)) a else b } }
        db.rawQuery("SELECT game_id, MIN(date) FROM play_days GROUP BY game_id", null).use { c -> while (c.moveToNext()) put(c.getInt(0), Fmt.parseDate(c.getString(1))) }
        db.rawQuery("SELECT game_id, first_played, minutes, at_least FROM lifetime_totals", null).use { c ->
            while (c.moveToNext()) {
                val first = if (c.isNull(1)) null else Fmt.localDate(c.getString(1), Totals.LONDON)
                val playedBefore = c.isNull(2) || c.getInt(2) > 0 || c.getInt(3) == 1
                put(c.getInt(0), first ?: if (playedBefore) java.time.LocalDate.of(1970, 1, 1) else null)
            }
        }
        db.rawQuery(
            "SELECT g.game_id, MIN(i.earned_at) FROM ach_items i JOIN game_aliases g ON g.source = i.source AND g.source_game_id = i.source_game_id WHERE i.earned = 1 AND i.earned_at IS NOT NULL GROUP BY g.game_id", null,
        ).use { c -> while (c.moveToNext()) put(c.getInt(0), Fmt.localDate(c.getString(1), Totals.LONDON)) }
        return out
    }

    /** The local date each game's story was finished, for games finished in [year]. */
    private fun loadFinished(db: SQLiteDatabase, year: Int): Map<Int, java.time.LocalDate> {
        val out = HashMap<Int, java.time.LocalDate>()
        db.rawQuery("SELECT game_id, finished_at FROM story_result WHERE state = 'finished' AND finished_at IS NOT NULL", null).use { c ->
            while (c.moveToNext()) Fmt.localDate(c.getString(1), Totals.LONDON)?.takeIf { it.year == year }?.let { out[c.getInt(0)] = it }
        }
        return out
    }

    /** Games with an achievement list completed (100%) whose last unlock falls in [year] on the local calendar. */
    private fun loadCompleted(db: SQLiteDatabase, year: Int, utcFrom: String, utcTo: String): Set<Int> =
        db.rawQuery(
            "SELECT g.game_id, a.last_unlock FROM achievements a JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id " +
                "WHERE a.status = 'ok' AND a.completed = 1 AND a.last_unlock >= ? AND a.last_unlock < ?", arrayOf(utcFrom, utcTo),
        ).use { c ->
            val out = HashSet<Int>()
            while (c.moveToNext()) if (Fmt.localDate(c.getString(1), Totals.LONDON)?.year == year) out.add(c.getInt(0))
            out
        }

    /** Every year with a play day or a dated unlock, newest first. */
    private fun loadReplayYears(db: SQLiteDatabase): List<Int> =
        db.rawQuery(
            "SELECT substr(date, 1, 4) FROM play_days UNION SELECT substr(earned_at, 1, 4) FROM ach_items WHERE earned = 1 AND earned_at IS NOT NULL", null,
        ).use { c -> val out = ArrayList<Int>(); while (c.moveToNext()) c.getString(0)?.toIntOrNull()?.let(out::add); out.sortedDescending() }

    /** What the SHIELD's own screen needs (core/report/TvStatus): this week's and last week's play days, the games played in them, and the sources. */
    fun loadStatus(db: SQLiteDatabase, now: Instant, expectedSources: List<String> = emptyList()): ReportData {
        val since = Weeks.monday(Weeks.today(now)).minusDays(7).toString()
        return ReportData(now, loadGames(db, since), loadDays(db, since), emptyList(), emptyList(), loadSources(db, expectedSources), emptyList())
    }

    fun imageChoices(db: SQLiteDatabase): ImageChoices {
        val picks = ImageChoices()
        db.rawQuery("SELECT payload FROM observations WHERE kind = 'art' ORDER BY observed_at, id", null).use { c ->
            while (c.moveToNext()) {
                val payload = runCatching { JSONObject(c.getString(0)) }.getOrNull() ?: continue
                picks.add(payload)
            }
        }
        return picks
    }

    /** Details IGDB had no game for (`{}`) or that do not parse are left out, so the pick's search year decides. */
    private fun wantReleases(db: SQLiteDatabase, wanted: List<WantToPlay>): Map<Long, Long?> {
        val ids = wanted.mapNotNull { it.igdbId }.distinct()
        if (ids.isEmpty()) return emptyMap()
        val out = HashMap<Long, Long?>()
        for (chunk in ids.chunked(500)) {
            db.rawQuery("SELECT id, json FROM igdb_meta WHERE id IN (${chunk.joinToString(",") { "?" }})", chunk.map { it.toString() }.toTypedArray()).use { c ->
                while (c.moveToNext()) IgdbMeta.parse(c.getString(1))?.let { out[c.getLong(0)] = it.released }
            }
        }
        return out
    }

    /** Start Playing and played-game keys linked to SteamGridDB: a match in use, or the user chose the platform art (as [ArtPick.choose] counts it). */
    private fun pageSgdbLinked(db: SQLiteDatabase): Set<KeyRef> = buildSet {
        db.rawQuery("SELECT source_game_id FROM sgdb_game WHERE source = ? AND (status = 'cleared' OR (status = 'ok' AND sgdb_id IS NOT NULL))", arrayOf(WantToPlay.PAGE_SOURCE)).use { c ->
            while (c.moveToNext()) add(KeyRef(WantToPlay.PAGE_SOURCE, c.getString(0)))
        }
    }

    private fun savedPosters(db: SQLiteDatabase, picks: ImageChoices): Map<KeyRef, ArtRef> = buildMap {
        db.rawQuery("SELECT source_game_id, sgdb_id FROM sgdb_game WHERE source = ? AND status = 'ok'", arrayOf(WantToPlay.PAGE_SOURCE)).use { c ->
            while (c.moveToNext()) {
                val key = KeyRef(WantToPlay.PAGE_SOURCE, c.getString(0))
                picks.poster(key, c.getLong(1))?.let { put(key, it) }
            }
        }
    }

    /**
     * The artwork of every game (or of [gameId] only): stored image addresses chosen per game from all its keys by [ArtPick] (SteamGridDB first, then the
     * platforms, then IGDB for Android).
     */
    fun loadArt(db: SQLiteDatabase, gameId: Int? = null, picks: ImageChoices = imageChoices(db)): Map<Int, GameArt> {
        val (rows, matches) = Db.artRows(db, gameId)
        val igdb = Db.igdbMatches(db, gameId)
        val icons = PhoneIcons.packages(db, gameId)
        val empty = GameArt()
        return (rows.keys + matches.keys + igdb.keys + icons.keys).associateWith {
            val art = ArtPick.choose(rows[it].orEmpty(), matches[it].orEmpty(), igdb[it].orEmpty()).withPhoneIcon(icons[it])
            picks.applyTo(art)
        }.filterValues { it != empty }
    }

    /** The achievement rows (status ok) of every game, or of [gameId] only, through `game_aliases`; a merged game collects the rows of all its keys. */
    /**
     * Each game's goal sheet (core/goals), from every stored `goal` decision grouped by the game its key belongs to now; with [gameId], only that game's.
     * A few hundred small rows at most, read whole.
     */
    fun loadGoals(db: SQLiteDatabase, gameId: Int? = null): Map<Int, GoalSheet> {
        val all = Db.goalDecisions(db)
        if (all.isEmpty()) return emptyMap()
        val owner = HashMap<KeyRef, Int?>()
        fun game(k: KeyRef): Int? = owner.getOrPut(k) {
            db.rawQuery("SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?", arrayOf(k.source, k.sourceGameId)).use { if (it.moveToFirst()) it.getInt(0) else null }
        }
        val out = HashMap<Int, GoalSheet>()
        for ((id, ds) in all.groupBy { game(it.decision.game) }) {
            if (id == null || (gameId != null && id != gameId)) continue
            Goals.sheet(ds)?.let { out[id] = it }
        }
        return out
    }

    /** The person's rating, favourite and bookmark of the game that has [keys] now, from the `pref` decisions that name any of them. */
    fun loadPrefs(db: SQLiteDatabase, keys: List<KeyRef>): io.github.robhannan.playtracker.core.prefs.GamePrefs {
        val prefs = Db.prefsByKey(db)
        return io.github.robhannan.playtracker.core.prefs.Prefs.current(keys.flatMap { prefs[it].orEmpty() })
    }

    /** The achievement rows with each goal sheet added as one more list (source `goals`), so the cards' marks, filters and 100% counts include it. */
    private fun withGoals(ach: Map<Int, List<AchRow>>, goals: Map<Int, GoalSheet>): Map<Int, List<AchRow>> {
        if (goals.isEmpty()) return ach
        val out = HashMap(ach)
        for ((id, s) in goals) out[id] = ach[id].orEmpty() + Goals.achRow(s, KeyRef("game", id.toString()))
        return out
    }

    fun loadAch(db: SQLiteDatabase, gameId: Int? = null): Map<Int, List<AchRow>> {
        val where = if (gameId == null) "" else " AND g.game_id = $gameId"   // an Int, never user text
        val out = HashMap<Int, MutableList<AchRow>>()
        db.rawQuery(
            "SELECT g.game_id, a.source, a.source_game_id, a.earned, a.total, a.points_earned, a.points_total, " +
                // A partial trophy fetch must never certify a base game. Match both counts to the summary.
                "CASE WHEN a.source = 'psn' AND a.earned < a.total THEN (" +
                "SELECT COUNT(*) = a.total AND SUM(i.earned) = a.earned AND COUNT(i.grp) BETWEEN 1 AND COUNT(*) - 1 " +
                "AND MIN(CASE WHEN i.grp IS NULL THEN i.earned ELSE 1 END) = 1 " +
                "FROM ach_items i WHERE i.source = a.source AND i.source_game_id = a.source_game_id) END, " +
                "a.last_unlock, a.detail_json, a.fetched_at, " +
                "d.first_unlock, d.last_unlock, d.unlock_days " +
                "FROM achievements a JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id " +
                "LEFT JOIN ach_dates d ON d.source = a.source AND d.source_game_id = a.source_game_id AND d.status = 'ok' WHERE a.status = 'ok'$where ORDER BY a.source, a.source_game_id",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val detail = if (c.isNull(9)) null else runCatching { JSONObject(c.getString(9)) }.getOrNull()
                if (c.getInt(7) == 1) detail?.put("base_done", 1)
                out.getOrPut(c.getInt(0)) { ArrayList() }.add(
                    AchRow(
                        c.getString(1), c.getString(2), c.getInt(3), if (c.isNull(4)) null else c.getInt(4), if (c.isNull(5)) null else c.getInt(5), if (c.isNull(6)) null else c.getInt(6),
                        c.getString(8) ?: (if (c.isNull(12)) null else c.getString(12)), detail, c.getString(10),
                        firstUnlock = if (c.isNull(11)) null else c.getString(11), unlockDays = if (c.isNull(13)) null else c.getInt(13),
                    ),
                )
            }
        }
        return out
    }

    // Use the Xbox alias's own match, not another edition merged into the same game.
    private fun xboxEditions(db: SQLiteDatabase, gameId: Int? = null): Map<Int, Set<XboxEdition>> {
        val hints = db.rawQuery("SELECT state FROM source_state WHERE source = 'xbox'", null).use {
            if (it.moveToFirst()) runCatching { JSONObject(it.getString(0)).optJSONObject("editions") }.getOrNull() else null
        }
        val editions = mutableMapOf<Int, MutableSet<XboxEdition>>()
        val where = if (gameId == null) "" else " AND a.game_id = $gameId"
        db.rawQuery(
            "SELECT a.game_id, a.source_game_id, o.title, m.json FROM game_aliases a " +
                "JOIN observations o ON o.source = a.source AND o.source_game_id = a.source_game_id " +
                "AND o.id IN (SELECT MAX(id) FROM observations WHERE source = 'xbox' AND platform = 'xbox' AND kind = 'total' GROUP BY source_game_id) " +
                "LEFT JOIN igdb_game i ON i.source = a.source AND i.source_game_id = a.source_game_id AND i.status = 'ok' " +
                "LEFT JOIN igdb_meta m ON m.id = i.igdb_id WHERE a.source = 'xbox'$where", null,
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getInt(0)
                val edition = XboxEdition.resolve(c.getString(2), c.getString(1), hints) {
                    IgdbMeta.parse(c.getString(3))?.releases.orEmpty().map { it.first }
                }
                if (edition != null) editions.getOrPut(id) { linkedSetOf() }.add(edition)
            }
        }
        return editions
    }

    private fun loadGames(db: SQLiteDatabase, playedSince: String?): List<ReportGame> {
        val names = LinkedHashMap<Int, String>()
        val where = if (playedSince == null) "" else " WHERE id IN (SELECT game_id FROM play_days WHERE date >= ? AND basis <> 'import')"
        db.rawQuery("SELECT id, name FROM games$where ORDER BY id", if (playedSince == null) null else arrayOf(playedSince)).use { c ->
            while (c.moveToNext()) names[c.getInt(0)] = c.getString(1)
        }
        if (playedSince != null) return names.map { ReportGame(it.key, it.value, emptyList()) }
        val keys = HashMap<Int, MutableList<ReportKey>>()
        db.rawQuery("SELECT game_id, source, source_game_id, how FROM game_aliases ORDER BY game_id, source, source_game_id", null).use { c ->
            while (c.moveToNext()) keys.getOrPut(c.getInt(0)) { ArrayList() }.add(ReportKey(c.getString(1), c.getString(2), c.getString(3)))
        }
        val trophies = DbStoryStore(db).trophies()
        val editions = xboxEditions(db)
        return names.map { (id, name) ->
            val aliases = keys[id].orEmpty()
            ReportGame(id, name, aliases, trophies.isNotEmpty() && StoryOverrides.manualPerfect(trophies, aliases.map { it.ref }.toSet()), editions[id].orEmpty())
        }
    }

    private fun loadDays(db: SQLiteDatabase, since: String): List<ReportDay> =
        db.rawQuery("SELECT game_id, platform, date, minutes, minutes_known FROM play_days WHERE date >= ? AND basis <> 'import'", arrayOf(since)).use { c ->
            val out = ArrayList<ReportDay>(c.count)
            while (c.moveToNext()) out.add(ReportDay(c.getInt(0), c.getString(1), c.getString(2), c.getInt(3), c.getInt(4) == 1))
            out
        }

    private fun loadSessions(db: SQLiteDatabase, sinceDate: String): List<ReportSession> =
        db.rawQuery(SessionSql.REPORT_SELECT, arrayOf(sinceDate)).use { c ->
            val out = ArrayList<ReportSession>()
            while (c.moveToNext()) out.add(ReportSession(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4)))
            out
        }

    private fun loadTotals(db: SQLiteDatabase, gameId: Int? = null): List<ReportTotal> {
        val where = if (gameId == null) "" else " WHERE game_id = $gameId"   // an Int, never user text
        val trackedWhere = if (gameId == null) " WHERE basis <> 'import'" else "$where AND basis <> 'import'"   // dated imports are part of the lifetime, not tracked play
        class Acc(var life: Int? = null, var atLeast: Boolean = false, var first: String? = null, var tracked: Int = 0, var since: String? = null, var last: String? = null, var days: Int = 0, var known: Boolean = false)
        val m = LinkedHashMap<Pair<Int, String>, Acc>()
        db.rawQuery("SELECT game_id, platform, minutes, first_played, at_least FROM lifetime_totals$where", null).use { c ->
            while (c.moveToNext()) m.getOrPut(c.getInt(0) to c.getString(1)) { Acc() }.apply { life = if (c.isNull(2)) null else c.getInt(2); first = c.getString(3); atLeast = c.getInt(4) == 1 }
        }
        db.rawQuery("SELECT game_id, platform, SUM(minutes), MIN(date), MAX(date), COUNT(*), MAX(minutes_known) FROM play_days$trackedWhere GROUP BY game_id, platform", null).use { c ->
            while (c.moveToNext()) m.getOrPut(c.getInt(0) to c.getString(1)) { Acc() }.apply { tracked = c.getInt(2); since = c.getString(3); last = c.getString(4); days = c.getInt(5); known = c.getInt(6) == 1 }
        }
        return m.map { (k, a) -> ReportTotal(k.first, k.second, a.life, a.tracked, a.first, a.last, a.since, a.atLeast, a.days, a.known) }
    }

    private fun loadSources(db: SQLiteDatabase, expected: List<String>): List<ReportSource> {
        val lastOk = HashMap<String, String>()
        db.rawQuery("SELECT source, MAX(started_at) FROM runs WHERE ok = 1 GROUP BY source", null).use { c -> while (c.moveToNext()) lastOk[c.getString(0)] = c.getString(1) }
        val out = LinkedHashMap<String, ReportSource>()
        db.rawQuery(
            "SELECT source, started_at, ok, error, count FROM runs r WHERE rowid = " +
                "(SELECT rowid FROM runs WHERE source = r.source ORDER BY started_at DESC, rowid DESC LIMIT 1) ORDER BY source",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val s = c.getString(0)
                out[s] = ReportSource(s, lastOk[s], c.getString(1), c.getInt(2) == 1, c.getString(3), if (c.isNull(4)) null else c.getInt(4))
            }
        }
        for (e in expected) if (e !in out) out[e] = ReportSource(e, null, null, null, null, null)
        return out.values.sortedBy { it.name }
    }

    /** Unknown-game intervals (WP8 writes them to `sessions` with basis `unknown_game`); empty until then. */
    private fun loadItems(db: SQLiteDatabase): List<ReportItem> {
        val rows = db.rawQuery(
            "SELECT platform, start, end FROM sessions WHERE basis = 'unknown_game' AND game_id IS NULL ORDER BY start DESC LIMIT 50", null,
        ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getString(2))) } }
        return rows.map { (platform, start, end) ->
            val cands = db.rawQuery(
                "SELECT g.name, a.source, a.source_game_id FROM play_days p JOIN games g ON g.id = p.game_id JOIN game_aliases a ON a.game_id = g.id " +
                    "WHERE p.platform = ? AND p.date = ? AND p.basis <> 'import' GROUP BY g.id ORDER BY g.name",
                arrayOf(platform, start.take(10)),
            ).use { c -> buildList { while (c.moveToNext()) add(ReportCandidate(c.getString(0), KeyRef(c.getString(1), c.getString(2)))) } }
            ReportItem(platform, start, end, cands)
        }
    }

    /**
     * One game's detail page data, found through any of its source keys (`game_aliases`), or null when no game has that key. Reads only
     * this game's rows: its play days (all of them), its newest [GameDetail.MAX_SESSIONS] sessions, and for each of its keys the latest stored
     * total per platform (one grouped query per key; nothing is fetched).
     */
    fun loadGame(db: SQLiteDatabase, now: Instant, key: KeyRef): GameDetail? {
        val gameId = db.rawQuery("SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?", arrayOf(key.source, key.sourceGameId))
            .use { if (it.moveToFirst()) it.getInt(0) else return null }
        val name = db.rawQuery("SELECT name FROM games WHERE id = ?", arrayOf(gameId.toString())).use { if (it.moveToFirst()) it.getString(0) else return null }
        val id = arrayOf(gameId.toString())
        val keys = db.rawQuery("SELECT source, source_game_id, how FROM game_aliases WHERE game_id = ? ORDER BY source, source_game_id", id).use { c ->
            buildList { while (c.moveToNext()) add(ReportKey(c.getString(0), c.getString(1), c.getString(2))) }
        }
        val allDays = db.rawQuery("SELECT platform, date, minutes, minutes_known, basis FROM play_days WHERE game_id = ? ORDER BY date DESC", id).use { c ->
            buildList { while (c.moveToNext()) add(ReportDay(gameId, c.getString(0), c.getString(1), c.getInt(2), c.getInt(3) == 1, c.getString(4))) }
        }
        val (importedDays, days) = allDays.partition { it.basis == "import" }
        val sessionCount = db.rawQuery("SELECT COUNT(*) FROM sessions WHERE game_id = ?", id).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val sessions = db.rawQuery(
            "SELECT platform, start, end, basis FROM sessions WHERE game_id = ? ORDER BY start DESC LIMIT ${GameDetail.MAX_SESSIONS}", id,
        ).use { c -> buildList { while (c.moveToNext()) add(ReportSession(gameId, c.getString(0), c.getString(1), c.getString(2), c.getString(3))) } }
        val goals = loadGoals(db, gameId)
        val facts = ArrayList<ReportFact>()
        for (k in keys) {
            db.rawQuery(
                "SELECT platform, title, observed_at, payload FROM observations WHERE id IN " +
                    "(SELECT MAX(id) FROM observations WHERE source = ? AND source_game_id = ? AND kind = 'total' GROUP BY platform)",
                arrayOf(k.source, k.sourceGameId),
            ).use { c ->
                while (c.moveToNext()) ReportFact.parse(k.source, k.sourceGameId, c.getString(0), c.getString(1), c.getString(2), c.getString(3))?.let(facts::add)
            }
        }
        val perfect = StoryOverrides.manualPerfect(DbStoryStore(db).trophies(), keys.map { it.ref }.toSet())
        val items = loadItems(db, keys)
        val art = loadArt(db, gameId)[gameId]
        val editions = if (keys.any { it.source == "xbox" }) xboxEditions(db, gameId)[gameId].orEmpty() else emptySet()
        return GameDetail(now, ReportGame(gameId, name, keys, perfect, editions), loadTotals(db, gameId), days, sessions, sessionCount, facts, art, withGoals(loadAch(db, gameId), goals)[gameId].orEmpty(), importedDays, Db.igdbDetail(db, gameId), loadStoryDetail(db, items, gameId), goals = goals[gameId], achievementItems = items, prefs = loadPrefs(db, keys.map { it.ref }),
            wanted = WantToPlay.match(Db.wantedGames(db), name, art?.igdbId))
    }

    fun isKnownKey(db: SQLiteDatabase, k: KeyRef): Boolean =
        db.rawQuery("SELECT 1 FROM game_aliases WHERE source = ? AND source_game_id = ?", arrayOf(k.source, k.sourceGameId)).use { it.moveToFirst() }

    fun gameName(db: SQLiteDatabase, k: KeyRef): String? =
        db.rawQuery(
            "SELECT name FROM games JOIN game_aliases ON games.id = game_aliases.game_id WHERE source = ? AND source_game_id = ?",
            arrayOf(k.source, k.sourceGameId),
        ).use { if (it.moveToFirst()) it.getString(0) else null }

    /** The latest `observed_at` among stored report decisions, or null. New decisions are stamped after it so they sort last. */
    fun lastDecisionAt(db: SQLiteDatabase): String? =
        db.rawQuery("SELECT MAX(observed_at) FROM observations WHERE kind IN ('alias', 'assign', 'visibility')", null).use { if (it.moveToFirst()) it.getString(0) else null }
}

/** The receiver's report hooks: render the page, and store a decision then rebuild before answering. */
object ReportWeb {
    private val resolveLock = Any()

    /** What Settings may show for each setup key ([io.github.robhannan.playtracker.core.setup.Setup.shown]); the Steam ID falls back to the build's. */
    private fun setupShown(c: Context, secrets: KeystoreSecrets): Map<String, String?> =
        io.github.robhannan.playtracker.core.setup.Setup.SHOWN_KEYS.associateWith { key ->
            if (key == io.github.robhannan.playtracker.core.setup.Setup.STEAM_ID) Sources.steamId(c).ifEmpty { null }
            else io.github.robhannan.playtracker.core.setup.Setup.shown(key, secrets.get(key))
        }

    fun hooks(c: Context): WebHooks {
        val app = c.applicationContext
        val secrets = KeystoreSecrets.get(app)
        val setup = io.github.robhannan.playtracker.core.setup.SetupActions(
            object : io.github.robhannan.playtracker.core.setup.SetupStore {
                override fun get(key: String) = secrets.get(key)
                override fun put(key: String, value: String) = secrets.put(key, value)
                override fun remove(key: String) = secrets.remove(key)
            },
            UrlHttp(5_000, 8_000), { Instant.now() },
            changed = { key ->
                // The key name only, never the value.
                Journal.log("settings: $key saved")
                if (key != "tailscale.host") runCatching { CollectJob.bookSoon(app, "settings: $key saved") }
            },
        )
        return WebHooks(
            page = { csrf ->
                Html.render(ReportQueries.load(Db.get(app).readableDatabase, Instant.now(), Sources.enabled(app).map { it.name } + "derive"), csrf, setup = setupShown(app, secrets))
            },
            setup = { body -> setup.save(body) },
            nintendoSignIn = { body -> setup.nintendo(body) },
            readIcon = { PhoneIcons.read(Db.get(app).readableDatabase, it) },
            storeIcon = { pkg, bytes -> PhoneIcons.store(Db.get(app).writableDatabase, pkg, bytes) },
            resolve = { actions -> resolve(app, actions) },
            replayCover = { id ->
                val art = ReportQueries.loadArt(Db.get(app).readableDatabase, id)[id]
                ReplayCover.get((art?.poster ?: art?.backdrop)?.src)
            },
            replay = { year ->
                val now = Instant.now()
                val y = year ?: Replay.defaultYear(now)
                val input = ReportQueries.loadReplay(Db.get(app).readableDatabase, now, y)
                ReplayPage.render(Replay.compute(input), input)
            },
            achievements = { key -> ReportQueries.loadGame(Db.get(app).readableDatabase, Instant.now(), key)?.let { AchView.page(it) } },
            game = { key, csrf ->
                val db = Db.get(app).readableDatabase
                val detail = if (key.source == WantToPlay.PAGE_SOURCE) {
                    // Only look up an id from an active saved entry, never an arbitrary URL parameter.
                    Db.wantedGames(db).singleOrNull { it.pageKey == key }?.let { entry ->
                        val metadata = entry.igdbId?.let { IgdbPhase.savedDetail(app, it) }
                        val art = SgdbPhase.savedArt(app, entry, metadata?.info?.steamUrl)
                        entry.detail(Instant.now(), metadata, ReportQueries.imageChoices(db).applyTo(art))
                    }
                } else if (key.source == PlayedChoice.PAGE_SOURCE) {
                    Db.playedGames(db).values.singleOrNull { it.pageKey == key }?.let { entry ->
                        val metadata = IgdbPhase.savedDetail(app, entry.igdbId)
                        // Opening the page is a request: fetch missing SteamGridDB art now (a few requests at most), as Start Playing pages do.
                        val art = SgdbPhase.savedArt(app, entry.artworkEntry, metadata?.info?.steamUrl)
                        entry.detail(Instant.now(), metadata, ReportQueries.loadPrefs(db, listOf(key)),
                            DbStoryStore(db).playedCompletions()[key], ReportQueries.imageChoices(db).applyTo(art))
                    }
                } else ReportQueries.loadGame(db, Instant.now(), key)
                detail?.let { GamePage.render(it, csrf) }
            },
            artChoice = { c ->
                Db.get(app).storeArtChoice(c).also {
                    Journal.log(if (c.imageChoice != null) "art: ${c.imageChoice?.role?.wire} updated for $it key(s)" else if (c.igdb != null) "art: IGDB game ${(c.igdb as? io.github.robhannan.playtracker.core.igdb.IgdbRef.Id)?.id ?: "by address"} set by the user for $it key(s)" else if (c.sgdbId != null) "art: SteamGridDB game ${c.sgdbId} set by the user for $it key(s)" else "art: ${if (c.usePlatform) "platform" else "SteamGridDB"} chosen for $it key(s)")
                }
            },
            artOptions = { id, role -> SgdbPhase.artOptions(app, id, role) },
            discover = { DiscoverStore.report(Db.get(app), it, IgdbPhase.configured(app)) },
            bulkPlayed = { DiscoverStore.bulk(app, it) },
            gameSearch = { DiscoverStore.search(Db.get(app).readableDatabase, IgdbPhase.toolbarSearch(app, it)) },
            wantSearch = { IgdbPhase.search(app, it) },
            continueChoice = { Db.get(app).storeContinue(it) },
            wantMove = { Db.get(app).moveWant(it) },
            wantChoice = { Db.get(app).storeWant(it) },
            goalChoice = { d ->
                synchronized(resolveLock) {
                    val (gameId, story) = Db.get(app).storeGoal(d)
                    Journal.log("goals: ${d.javaClass.simpleName.lowercase()} set by the user for a game" + if (story) ", story updated" else "")
                    if (story) StoryRunner.forGame(app, gameId)
                }
            },
            prefChoice = { d ->
                Db.get(app).storePref(d)
                Journal.log("prefs: ${d.pref.wire} set by the user for a game")
            },
            storyChoice = { o ->
                synchronized(resolveLock) {
                    val db = Db.get(app)
                    if (o.game.source == PlayedChoice.PAGE_SOURCE) {
                        db.storePlayedCompletion(o)
                    } else {
                        val gameId = db.storeStoryOverride(o)
                        if (!o.action.isTrophy) StoryRunner.forGame(app, gameId)
                    }
                    Journal.log("story: ${o.action.wire} set by the user for a game")
                }
            },
        )
    }

    /**
     * Stores the decisions and runs derive **synchronously** before returning, so the reload that follows the 200 shows the change
     * (the once-a-minute debounce is for the stream of Mac and TV posts, not for a person clicking). Requests are serialised.
     * Decisions are stamped one second apart starting after every stored decision, so their order is the order they were made in.
     */
    private fun resolve(c: Context, all: List<io.github.robhannan.playtracker.core.report.ResolveAction>): Int = synchronized(resolveLock) {
        val db = Db.get(c)
        // A merge with a game added by hand on one side folds that entry into the tracked game (Db.attachPlayed); it has no keys to alias.
        val (attach, actions) = all.partition {
            it is io.github.robhannan.playtracker.core.report.ResolveAction.Merge && (it.a.source == PlayedChoice.PAGE_SOURCE || it.b.source == PlayedChoice.PAGE_SOURCE)
        }
        var attached = 0
        for (m in attach.filterIsInstance<io.github.robhannan.playtracker.core.report.ResolveAction.Merge>()) {
            val played = if (m.a.source == PlayedChoice.PAGE_SOURCE) m.a else m.b
            val tracked = if (played == m.a) m.b else m.a
            if (tracked.source == PlayedChoice.PAGE_SOURCE) throw InvalidObservation("Pick a tracked game for one side")
            val (gameId, story) = db.attachPlayed(played, tracked)
            if (story) StoryRunner.forGame(c, gameId)
            Journal.log("resolve: a game added by hand was merged into a tracked game")
            attached++
        }
        if (actions.isEmpty()) return attached
        val rdb = db.readableDatabase
        val last = ReportQueries.lastDecisionAt(rdb)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val now = Instant.now()
        val start = if (last != null && !last.isBefore(now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))) last.plusSeconds(1) else now
        val hidden by lazy { ReportQueries.hiddenGames(rdb).flatMap { it.keys }.toSet() }
        val obs = Resolve.toObservations(
            actions, start, { ReportQueries.isKnownKey(rdb, it) },
            isHidden = { it in hidden }, gameName = { ReportQueries.gameName(rdb, it) },
        )
        val r = db.insertObservations(obs)
        Journal.log("resolve: stored ${r.stored} decision(s) (${actions.joinToString(",") { it.javaClass.simpleName }})")
        DeriveRunner.runNow(c)
        r.stored + attached
    }
}
