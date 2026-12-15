package io.github.robhannan.playtracker.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.robhannan.playtracker.core.derive.Totals
import io.github.robhannan.playtracker.core.report.Html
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
import io.github.robhannan.playtracker.core.report.Resolve
import io.github.robhannan.playtracker.core.report.Weeks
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
        return ReportData(now, games, days, loadSessions(db, since), loadTotals(db), loadSources(db, expectedSources), loadItems(db))
    }

    /** Just what the TV's one-line summary of this week needs: this week's play days and the names of the games in them. */
    fun loadWeek(db: SQLiteDatabase, now: Instant): ReportData {
        val since = Weeks.monday(Weeks.today(now)).toString()
        val days = loadDays(db, since)
        return ReportData(now, loadGames(db, since), days, emptyList(), emptyList(), emptyList(), emptyList())
    }

    private fun loadGames(db: SQLiteDatabase, playedSince: String?): List<ReportGame> {
        val names = LinkedHashMap<Int, String>()
        val where = if (playedSince == null) "" else " WHERE id IN (SELECT game_id FROM play_days WHERE date >= ?)"
        db.rawQuery("SELECT id, name FROM games$where ORDER BY id", if (playedSince == null) null else arrayOf(playedSince)).use { c ->
            while (c.moveToNext()) names[c.getInt(0)] = c.getString(1)
        }
        if (playedSince != null) return names.map { ReportGame(it.key, it.value, emptyList()) }
        val keys = HashMap<Int, MutableList<ReportKey>>()
        db.rawQuery("SELECT game_id, source, source_game_id, how FROM game_aliases ORDER BY game_id, source, source_game_id", null).use { c ->
            while (c.moveToNext()) keys.getOrPut(c.getInt(0)) { ArrayList() }.add(ReportKey(c.getString(1), c.getString(2), c.getString(3)))
        }
        return names.map { ReportGame(it.key, it.value, keys[it.key] ?: emptyList()) }
    }

    private fun loadDays(db: SQLiteDatabase, since: String): List<ReportDay> =
        db.rawQuery("SELECT game_id, platform, date, minutes, minutes_known FROM play_days WHERE date >= ?", arrayOf(since)).use { c ->
            val out = ArrayList<ReportDay>(c.count)
            while (c.moveToNext()) out.add(ReportDay(c.getInt(0), c.getString(1), c.getString(2), c.getInt(3), c.getInt(4) == 1))
            out
        }

    private fun loadSessions(db: SQLiteDatabase, sinceDate: String): List<ReportSession> =
        db.rawQuery("SELECT game_id, platform, start, end, basis FROM sessions WHERE game_id IS NOT NULL AND start >= ?", arrayOf(sinceDate)).use { c ->
            val out = ArrayList<ReportSession>()
            while (c.moveToNext()) out.add(ReportSession(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4)))
            out
        }

    private fun loadTotals(db: SQLiteDatabase): List<ReportTotal> {
        class Acc(var life: Int? = null, var first: String? = null, var tracked: Int = 0, var since: String? = null, var last: String? = null)
        val m = LinkedHashMap<Pair<Int, String>, Acc>()
        db.rawQuery("SELECT game_id, platform, minutes, first_played FROM lifetime_totals", null).use { c ->
            while (c.moveToNext()) m.getOrPut(c.getInt(0) to c.getString(1)) { Acc() }.apply { life = if (c.isNull(2)) null else c.getInt(2); first = c.getString(3) }
        }
        db.rawQuery("SELECT game_id, platform, SUM(minutes), MIN(date), MAX(date) FROM play_days GROUP BY game_id, platform", null).use { c ->
            while (c.moveToNext()) m.getOrPut(c.getInt(0) to c.getString(1)) { Acc() }.apply { tracked = c.getInt(2); since = c.getString(3); last = c.getString(4) }
        }
        return m.map { (k, a) -> ReportTotal(k.first, k.second, a.life, a.tracked, a.first, a.last, a.since) }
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
                    "WHERE p.platform = ? AND p.date = ? GROUP BY g.id ORDER BY g.name",
                arrayOf(platform, start.take(10)),
            ).use { c -> buildList { while (c.moveToNext()) add(ReportCandidate(c.getString(0), KeyRef(c.getString(1), c.getString(2)))) } }
            ReportItem(platform, start, end, cands)
        }
    }

    fun isKnownKey(db: SQLiteDatabase, k: KeyRef): Boolean =
        db.rawQuery("SELECT 1 FROM game_aliases WHERE source = ? AND source_game_id = ?", arrayOf(k.source, k.sourceGameId)).use { it.moveToFirst() }

    /** The latest `observed_at` among stored decisions (alias and assign), or null. New decisions are stamped after it so they sort last. */
    fun lastDecisionAt(db: SQLiteDatabase): String? =
        db.rawQuery("SELECT MAX(observed_at) FROM observations WHERE kind IN ('alias', 'assign')", null).use { if (it.moveToFirst()) it.getString(0) else null }
}

/** The receiver's report hooks: render the page, and store a decision then rebuild before answering. */
object ReportWeb {
    private val resolveLock = Any()

    fun hooks(c: Context): WebHooks {
        val app = c.applicationContext
        return WebHooks(
            page = { csrf -> Html.render(ReportQueries.load(Db.get(app).readableDatabase, Instant.now(), Sources.enabled(app).map { it.name } + "derive"), csrf) },
            resolve = { actions -> resolve(app, actions) },
        )
    }

    /**
     * Stores the decisions and runs derive **synchronously** before returning, so the reload that follows the 200 shows the change
     * (the once-a-minute debounce is for the stream of Mac and TV posts, not for a person clicking). Requests are serialised.
     * Decisions are stamped one second apart starting after every stored decision, so their order is the order they were made in.
     */
    private fun resolve(c: Context, actions: List<io.github.robhannan.playtracker.core.report.ResolveAction>): Int = synchronized(resolveLock) {
        val db = Db.get(c)
        val rdb = db.readableDatabase
        val last = ReportQueries.lastDecisionAt(rdb)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val now = Instant.now()
        val start = if (last != null && !last.isBefore(now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))) last.plusSeconds(1) else now
        val obs = Resolve.toObservations(actions, start, { ReportQueries.isKnownKey(rdb, it) })
        val r = db.insertObservations(obs)
        Journal.log("resolve: stored ${r.stored} decision(s) (${actions.joinToString(",") { it.javaClass.simpleName }})")
        DeriveRunner.runNow(c)
        r.stored
    }
}
