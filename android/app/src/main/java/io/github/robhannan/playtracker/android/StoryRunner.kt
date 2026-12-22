package io.github.robhannan.playtracker.android

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import android.os.SystemClock
import io.github.robhannan.playtracker.core.ach.AchItem
import io.github.robhannan.playtracker.core.ach.IgdbMark
import io.github.robhannan.playtracker.core.ach.KeyStat
import io.github.robhannan.playtracker.core.ach.StoredStoryOverride
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryGameRef
import io.github.robhannan.playtracker.core.ach.Dlc
import io.github.robhannan.playtracker.core.ach.StoryOverrides
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryResults
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.ach.StoryStats
import io.github.robhannan.playtracker.core.ach.StoryStore
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.PlayedChoice
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant

/**
 * Keeps `story_result` (schema v14) in line with `ach_items`, IGDB details and the `story` observations ([StoryResults.recompute] does the work; this is the
 * SQLite side). Called after derive writes its tables or finds nothing to do ([DeriveRunner.runNow], which the hourly job runs right after the achievement
 * phase, so new items and new play are covered by the same call), and by `POST /v1/story` for the one game just decided. One writer at a time ([lock]).
 *
 * Cheap when nothing changed: one aggregate over `ach_items` (no row data crosses JNI), small reads of games, aliases, IGDB marks and the stored signatures, no
 * write. A game whose items, IGDB details, keys or decision changed is classified again; the job's time budget ([JOB_BUDGET_MS]) defers the rest to the next call.
 */
object StoryRunner {
    /** The most wall time one job-time call spends classifying; games left over wait for the next call (the first fill after the upgrade may take a few). */
    const val JOB_BUDGET_MS = 2_500L
    private val lock = Any()

    fun run(c: Context, budgetMs: Long? = JOB_BUDGET_MS, only: Int? = null): StoryStats? = synchronized(lock) {
        val db = Db.get(c).writableDatabase
        val cpu0 = Process.getElapsedCpuTime()
        try {
            val s = StoryResults.recompute(DbStoryStore(db), { SystemClock.elapsedRealtime() }, budgetMs, only)
            if (s.stale > 0 || s.removed > 0) {
                val cpu = Process.getElapsedCpuTime() - cpu0
                Journal.log("story: ${s.computed} of ${s.stale} stale game(s) classified (${s.games} games${if (s.deferred > 0) ", ${s.deferred} deferred to the next run" else ""}), ${s.ms} ms, cpu $cpu ms")
            }
            s
        } catch (e: Exception) {
            Journal.log("story failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** After a decision is stored: just that game, no time limit (it is one game). */
    fun forGame(c: Context, gameId: Int) { run(c, null, gameId) }
}

/** The SQLite side of [StoryStore]. */
class DbStoryStore(private val db: SQLiteDatabase) : StoryStore {
    override fun games(): List<StoryGameRef> {
        val names = LinkedHashMap<Int, String>()
        db.rawQuery("SELECT id, name FROM games ORDER BY id", null).use { c -> while (c.moveToNext()) names[c.getInt(0)] = c.getString(1) }
        val keys = HashMap<Int, MutableList<KeyRef>>()
        db.rawQuery("SELECT game_id, source, source_game_id FROM game_aliases ORDER BY game_id, source, source_game_id", null).use { c ->
            while (c.moveToNext()) keys.getOrPut(c.getInt(0)) { ArrayList() }.add(KeyRef(c.getString(1), c.getString(2)))
        }
        return names.map { StoryGameRef(it.key, it.value, keys[it.key].orEmpty()) }
    }

    override fun keyStats(): Map<Pair<String, String>, KeyStat> {
        val out = HashMap<Pair<String, String>, KeyStat>()
        db.rawQuery("SELECT source, source_game_id, COUNT(*), TOTAL(earned), COALESCE(MAX(fetched_at), '') FROM ach_items GROUP BY source, source_game_id", null).use { c ->
            while (c.moveToNext()) out[c.getString(0) to c.getString(1)] = KeyStat(c.getInt(2), c.getDouble(3).toInt(), c.getString(4))
        }
        return out
    }

    override fun igdbMarks(): Map<Int, IgdbMark> {
        val out = HashMap<Int, IgdbMark>()
        // the same pick as the game page (IgdbPick.select) and the Games list: a hand pin first, then Steam, PSN, Xbox, Nintendo, then the rest.
        // A merged game must classify its story and DLC from the IGDB record its page shows.
        db.rawQuery(
            "SELECT a.game_id, m.id, m.fetched_at FROM igdb_game g JOIN igdb_meta m ON m.id = g.igdb_id " +
                "JOIN game_aliases a ON a.source = g.source AND a.source_game_id = g.source_game_id WHERE g.status = 'ok' " +
                "ORDER BY a.game_id, CASE WHEN g.how = 'user' THEN 0 ELSE 1 END, ${Db.IGDB_SOURCE_RANK}, g.source, g.source_game_id",
            null,
        ).use { c -> while (c.moveToNext()) out.putIfAbsent(c.getInt(0), IgdbMark(c.getLong(1), c.getString(2))) }
        return out
    }

    override fun overrides(): List<StoredStoryOverride> {
        val rows = readDecisions("")
        val finishes = PlayedChoice.finishes(rows)
        if (finishes.isEmpty()) return rows
        val active = Db.playedGames(db).filterValues { it.pageKey in finishes }
        if (active.isEmpty()) return rows
        // Preserve the original timestamp so a newer decision on a platform key wins.
        val matched = mutableListOf<StoredStoryOverride>()
        db.rawQuery("SELECT source, source_game_id, igdb_id FROM igdb_game WHERE status='ok' AND igdb_id IN (${active.keys.joinToString(",")})", null).use { c ->
            while (c.moveToNext()) {
                val row = finishes.getValue(active.getValue(c.getLong(2)).pageKey)
                val key = KeyRef(c.getString(0), c.getString(1))
                matched.add(StoredStoryOverride(row.id, row.observedAt, row.override.copy(game = key)))
            }
        }
        return rows + matched
    }

    // An undated manual finish can trigger a prompt without inventing a date for the story.
    fun recentManualFinishes(since: Instant) =
        readDecisions(" AND observed_at >= ?", arrayOf(since.toString()))
            .filter { it.override.action == StoryAction.FINISHED && it.override.date == null }
            .associate { it.override.game to it.observedAt }

    fun playedCompletions() = PlayedChoice.completions(readDecisions(" AND payload LIKE '%played%'"))

    /** Avoid decoding the whole story history on each report request. The parser checks the actual action. */
    fun trophies(): List<StoredStoryOverride> = readDecisions(" AND payload LIKE '%perfect%'").filter { it.override.action.isTrophy }

    private fun readDecisions(filter: String, args: Array<String>? = null): List<StoredStoryOverride> {
        val out = ArrayList<StoredStoryOverride>()
        db.rawQuery("SELECT id, observed_at, payload FROM observations WHERE kind = 'story'$filter ORDER BY id", args).use { c ->
            while (c.moveToNext()) {
                val o = try { JSONObject(c.getString(2)) } catch (e: JSONException) { continue }
                StoryOverrides.parse(o)?.let { out.add(StoredStoryOverride(c.getLong(0), c.getString(1), it)) }
            }
        }
        return out
    }

    override fun storedSigs(): Map<Int, String> {
        val out = HashMap<Int, String>()
        db.rawQuery("SELECT game_id, sig FROM story_result", null).use { c -> while (c.moveToNext()) out[c.getInt(0)] = c.getString(1) }
        return out
    }

    override fun items(key: Pair<String, String>): List<AchItem> =
        db.rawQuery(
            "SELECT ach_id, name, description, earned, earned_at, rarity, hidden, grp, fetched_at FROM ach_items WHERE source = ? AND source_game_id = ?",
            arrayOf(key.first, key.second),
        ).use { c ->
            val out = ArrayList<AchItem>(c.count)
            while (c.moveToNext()) out.add(
                AchItem(
                    key.first, key.second, c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getString(2), c.getInt(3) == 1, if (c.isNull(4)) null else c.getString(4),
                    if (c.isNull(5)) null else c.getDouble(5), c.getInt(6) == 1, if (c.isNull(7)) null else c.getString(7), c.getString(8),
                ),
            )
            out
        }

    override fun igdbJson(id: Long): String? =
        db.rawQuery("SELECT json FROM igdb_meta WHERE id = ?", arrayOf(id.toString())).use { if (it.moveToFirst()) it.getString(0) else null }

    override fun write(rows: Map<Int, Pair<String, StoryResult>>, remove: Set<Int>) {
        db.beginTransaction()
        try {
            for (id in remove) db.execSQL("DELETE FROM story_result WHERE game_id = ?", arrayOf<Any>(id))
            if (rows.isNotEmpty()) db.compileStatement(
                "INSERT OR REPLACE INTO story_result(game_id, state, confidence, manual, ach_name, finished_at, members, why, sig) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { st ->
                for ((id, p) in rows) {
                    val r = p.second
                    st.clearBindings()
                    st.bindLong(1, id.toLong()); st.bindString(2, r.state.wire)
                    r.confidence?.let { st.bindString(3, it) }
                    st.bindLong(4, if (r.manual) 1 else 0)
                    r.achName?.let { st.bindString(5, it) }
                    r.finishedAt?.let { st.bindString(6, it) }
                    r.membersJson()?.let { st.bindString(7, it) }
                    st.bindString(8, r.why.take(400)); st.bindString(9, p.first)
                    st.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        /** One game's stored result, or null. */
        fun result(db: SQLiteDatabase, gameId: Int): StoryResult? =
            db.rawQuery("SELECT state, confidence, manual, ach_name, finished_at, members, why FROM story_result WHERE game_id = ?", arrayOf(gameId.toString())).use { c ->
                if (!c.moveToFirst()) return null
                val state = StoryState.parse(c.getString(0)) ?: return null
                val (all, members) = StoryResult.parseMembers(if (c.isNull(5)) null else c.getString(5))
                StoryResult(state, if (c.isNull(1)) null else c.getString(1), c.getInt(2) == 1, if (c.isNull(3)) null else c.getString(3), if (c.isNull(4)) null else c.getString(4), members, all, c.getString(6), Dlc.decode(c.getString(5)))
            }
    }
}
