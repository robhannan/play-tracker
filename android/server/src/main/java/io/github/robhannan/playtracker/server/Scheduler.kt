// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.server

import io.github.robhannan.playtracker.core.Refresh
import io.github.robhannan.playtracker.core.host.Journal
import org.json.JSONObject
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The home server's JobScheduler: when core's collect run happens. One thread runs every run, so runs never overlap (the SHIELD's RUNNING flag);
 * a run that comes due during another waits for it. The same bookings as on the SHIELD (android/CollectJob.kt), without the audio deferral (a
 * server plays no media):
 * - **Hourly**, [PERIOD] after the last run's start, kept across restarts in `collect.json` (the SHIELD's file); a server that was off longer
 *   runs [FIRST_DELAY] after it starts.
 * - **Catch-up**: one run [CATCHUP] on while the phases still have work, or after a sign-in or a saved key ([bookSoon]); at most one is booked.
 * - **Early run** for a console the TV saw stop ([bookRefresh]): [Refresh.runAt], replacing one already booked; a PS5 nudge, or one already booked
 *   with it, forces the PSN titles fetch.
 *
 * [run] is the collect run itself (core's Collect.run): it gets whether to force PSN and a callback that books a catch-up run.
 */
class Scheduler(
    private val stateFile: File,
    private val run: (refreshPsn: Boolean, catchUp: (waiting: Int, what: String?) -> Unit) -> Unit,
    private val now: () -> Instant = Instant::now,
) {
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "collect") }
    private var hourly: ScheduledFuture<*>? = null
    private var catchUp: ScheduledFuture<*>? = null
    private var early: ScheduledFuture<*>? = null
    // Internal for the WP16 R5a differential test's table of clocks; nothing else sets them.
    internal var earlyForcesPsn = false
    @Volatile internal var lastEarlyStart: Instant? = null

    /** Books the first hourly run. */
    @Synchronized
    fun start() {
        val delay = firstDelay(lastStart(), now())
        hourly = exec.schedule({ runHourly() }, delay.toMillis(), TimeUnit.MILLISECONDS)
        Journal.log("collect: first run in ${delay.toMinutes()} min, then hourly")
    }

    fun stop() {
        exec.shutdownNow()
    }

    private fun runHourly() {
        synchronized(this) { hourly = exec.schedule({ runHourly() }, PERIOD.toMillis(), TimeUnit.MILLISECONDS) }
        collect(false)
    }

    private fun collect(refreshPsn: Boolean) {
        saveLastStart(now())
        try {
            run(refreshPsn) { waiting, what -> bookCatchUp(waiting, what) }
        } catch (e: Throwable) {
            Journal.log("collect run failed: ${e.javaClass.simpleName}")
        }
    }

    /** One catch-up run [CATCHUP] from now, unless one is already waiting. */
    @Synchronized
    private fun bookCatchUp(waiting: Int, what: String?) {
        if (catchUp?.let { !it.isDone } == true) return
        catchUp = exec.schedule({
            synchronized(this) { catchUp = null }
            collect(false)
        }, CATCHUP.toMillis(), TimeUnit.MILLISECONDS)
        val why = what ?: "achievement items: $waiting game(s) still to fetch"
        Journal.log("$why, catch-up run in ${CATCHUP.toMinutes()} min")
    }

    fun bookSoon(why: String) = bookCatchUp(0, why)

    @Synchronized
    fun bookRefresh(console: Refresh.Console): Instant {
        val t = now()
        val at = Refresh.runAt(t, lastEarlyStart)
        val waiting = early?.let { !it.isDone } == true
        val force = console == Refresh.Console.PS5 || (waiting && earlyForcesPsn)
        if (waiting) early?.cancel(false)
        earlyForcesPsn = force
        early = exec.schedule({
            val psn = synchronized(this) { early = null; earlyForcesPsn.also { earlyForcesPsn = false } }
            lastEarlyStart = now()
            collect(psn)
        }, Duration.between(t, at).toMillis().coerceAtLeast(0), TimeUnit.MILLISECONDS)
        val local = at.atZone(ZoneId.systemDefault()).toLocalTime()
        Journal.log("refresh: ${console.wire} stopped, early run at %02d:%02d${if (force) " (PSN forced)" else ""}".format(local.hour, local.minute))
        return at
    }

    /** When the last run started (collect.json), for Settings. */
    fun lastRun(): Instant? = lastStart()

    /** The soonest booked run (hourly, catch-up or early), for Settings; null before [start] or after [stop]. */
    @Synchronized
    fun nextRun(): Instant? {
        val t = now()
        return listOfNotNull(hourly, catchUp, early).filter { !it.isDone }.minOfOrNull { it.getDelay(TimeUnit.MILLISECONDS) }
            ?.let { t.plusMillis(it.coerceAtLeast(0)) }
    }

    private fun lastStart(): Instant? =
        runCatching { JSONObject(stateFile.readText()).optLong("last_start", 0L) }.getOrNull()?.takeIf { it > 0 }?.let(Instant::ofEpochMilli)

    /** collect.json as on the SHIELD (`deferrals` stays 0 here: there is no audio deferral). */
    private fun saveLastStart(at: Instant) {
        val tmp = File(stateFile.path + ".tmp")
        tmp.writeText(JSONObject().put("deferrals", 0).put("last_start", at.toEpochMilli()).toString())
        tmp.renameTo(stateFile)
    }

    companion object {
        val PERIOD: Duration = Duration.ofMinutes(60)
        val CATCHUP: Duration = Duration.ofMinutes(10)
        /** After a start with no recent run: long enough for the start-up derive and for a restored backup to settle. */
        val FIRST_DELAY: Duration = Duration.ofMinutes(1)

        /** The wait before the first hourly run: an hour after the last run started, or [FIRST_DELAY] if that is past (or there was none). */
        fun firstDelay(lastStart: Instant?, now: Instant): Duration {
            val due = lastStart?.plus(PERIOD) ?: return FIRST_DELAY
            val wait = Duration.between(now, due)
            return if (wait < FIRST_DELAY) FIRST_DELAY else if (wait > PERIOD) FIRST_DELAY else wait
        }
    }
}
