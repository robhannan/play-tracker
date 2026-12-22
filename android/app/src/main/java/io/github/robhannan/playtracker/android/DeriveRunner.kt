package io.github.robhannan.playtracker.android

import io.github.robhannan.playtracker.core.db.SqlDb
import io.github.robhannan.playtracker.core.db.Db
import android.content.Context
import android.os.Process
import android.os.SystemClock
import io.github.robhannan.playtracker.core.derive.Debounce
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.iso
import java.time.Instant

/**
 * Runs core/derive over the observations and rebuilds the derived tables in one transaction (WP7). Only the main process
 * calls it (it is the only writer), and runs are serialised on [runLock].
 *
 * Two entry points, no timers and nothing running when idle:
 *  - [runNow] (the collect job, after the sources): synchronous; skips itself when the observations derive reads haven't changed.
 *  - [request] (the receiver, after a write that stored something): at most one run a minute. If the last run began over a
 *    minute ago it starts at once on a short-lived thread; otherwise one thread sleeps out the rest of the minute, runs, and
 *    ends. Requests that arrive while one is waiting join it (it reads the db when it wakes, so it sees them all).
 */
object DeriveRunner {
    const val MIN_GAP_MS = 60_000L

    private val runLock = Any()
    private val debounce = Debounce(MIN_GAP_MS)

    class Stats(val games: Int, val playDays: Int, val lifetime: Int, val sessions: Int, val readMs: Long, val deriveMs: Long, val writeMs: Long)

    /**
     * Derive when the observations it reads changed, then the story results ([StoryRunner]) whether or not derive had anything to do: new achievement items, IGDB
     * details and story decisions do not touch derive's signature, so this is the one place after the achievement phase and after the receiver's writes that
     * keeps them current. Cheap when nothing changed.
     */
    fun runNow(c: Context, force: Boolean = false): Stats? = synchronized(runLock) {
        val s = deriveNow(c, force)
        runCatching { StoryRunner.run(c) }
        s
    }

    private fun deriveNow(c: Context, force: Boolean): Stats? {
        debounce.started(SystemClock.elapsedRealtime())
        val db = Db.get(c)
        val started = Instant.now()
        val cpu0 = Process.getElapsedCpuTime()
        return try {
            val s = rebuild(db.writableDatabase, force) ?: return null
            val cpu = Process.getElapsedCpuTime() - cpu0
            db.recordRun("derive", started.iso(), Instant.now().iso(), true, null, s.playDays, cpu)
            Journal.log("derive: ${s.games} games, ${s.playDays} play days, ${s.lifetime} lifetime, ${s.sessions} sessions (read ${s.readMs}, derive ${s.deriveMs}, write ${s.writeMs} ms), cpu $cpu ms")
            s
        } catch (e: Exception) {
            val cpu = Process.getElapsedCpuTime() - cpu0
            db.recordRun("derive", started.iso(), Instant.now().iso(), false, e.javaClass.simpleName, null, cpu)
            Journal.log("derive failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** The whole rebuild against any db with the schema (the real one, or a scratch file in the debug benchmark). Null = nothing changed. */
    fun rebuild(db: SqlDb, force: Boolean = false): Stats? {
        val sig = Db.signature(db)
        if (!force && Db.derivedSignature(db) == sig) return null
        val t0 = SystemClock.elapsedRealtime()
        val obs = Db.readDeriveInput(db)
        val t1 = SystemClock.elapsedRealtime()
        val r = Derive.run(obs, { Journal.log("derive: $it") })
        val t2 = SystemClock.elapsedRealtime()
        Db.replaceDerived(db, r, sig)
        val t3 = SystemClock.elapsedRealtime()
        return Stats(r.games.size, r.playDays.size, r.lifetime.size, r.sessions.size, t1 - t0, t2 - t1, t3 - t2)
    }

    fun request(c: Context) {
        val delay = debounce.request(SystemClock.elapsedRealtime()) ?: return
        val app = c.applicationContext
        Thread({
            try {
                if (delay > 0) Thread.sleep(delay)
            } catch (e: InterruptedException) {
                // the process is going away
            }
            debounce.woke()
            runNow(app)
        }, "derive").apply { isDaemon = true }.start()
    }
}
