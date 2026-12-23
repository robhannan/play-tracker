package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryResults
import io.github.robhannan.playtracker.core.ach.StoryStats
import io.github.robhannan.playtracker.core.ach.StoryStore
import io.github.robhannan.playtracker.core.db.Db
import io.github.robhannan.playtracker.core.db.DbStoryStore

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

    fun run(c: Host, budgetMs: Long? = JOB_BUDGET_MS, only: Int? = null): StoryStats? = run(c.db, budgetMs, only)

    /** [run] on the database alone (the API suite's test host has no [Host]). */
    fun run(database: Db, budgetMs: Long? = JOB_BUDGET_MS, only: Int? = null): StoryStats? = synchronized(lock) {
        val db = database.writableDatabase
        val cpu0 = Platform.cpuMs()
        try {
            val s = StoryResults.recompute(DbStoryStore(db), { Platform.elapsedMs() }, budgetMs, only)
            if (s.stale > 0 || s.removed > 0) {
                val cpu = Platform.cpuMs() - cpu0
                Journal.log("story: ${s.computed} of ${s.stale} stale game(s) classified (${s.games} games${if (s.deferred > 0) ", ${s.deferred} deferred to the next run" else ""}), ${s.ms} ms, cpu $cpu ms")
            }
            s
        } catch (e: Exception) {
            Journal.log("story failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** After a decision is stored: just that game, no time limit (it is one game). */
    fun forGame(c: Host, gameId: Int) { forGame(c.db, gameId) }

    fun forGame(db: Db, gameId: Int) { run(db, null, gameId) }
}
