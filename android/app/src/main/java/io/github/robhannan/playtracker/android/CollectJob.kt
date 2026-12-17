package io.github.robhannan.playtracker.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.SourceException
import io.github.robhannan.playtracker.core.byteDelta
import io.github.robhannan.playtracker.core.iso
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The hourly job (periodic 60 min, flex 15 min, any network, persisted). Runs each source in turn with a 20 s limit
 * inside a 60 s wall cap, then stops. No wake locks beyond what JobScheduler holds for a running job. If audio is
 * playing it defers 15 minutes with a one-off job, at most 8 times in a row (the counter is persisted).
 *
 * Catch-up: while games still wait for their first achievement-item fetch, a run books a one-off run [CATCHUP_MS] later (job [CATCHUP_ID]); it stops by
 * itself once the fill is done (ids 3 and 4 take turns, see [catchUp]). One-off jobs leave the periodic job's timing alone. A forced periodic run (`cmd jobscheduler run -f … 1`) does not: Android
 * moves the next window a whole period on for every run inside the current one, so a dozen forced runs put the next hourly run 38 h out (16 Dec 2026).
 * [ensureScheduled] repairs that: a periodic job with no start for [STALE_MS] is cancelled and scheduled again.
 */
class CollectJob : JobService() {
    @Volatile private var worker: Thread? = null
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        val ctx = applicationContext
        // One run at a time: the hourly job and a catch-up or deferred run can come due together, and two runs would ask every source twice.
        if (!RUNNING.compareAndSet(false, true)) {
            Journal.log("collect job ${params.jobId}: another run is in progress, skipped")
            return false
        }
        val t = Thread {
            try {
                runOnce(ctx, params.jobId)
            } catch (e: Throwable) {
                Journal.log("collect job failed: ${e.javaClass.simpleName}")
            } finally {
                // Stopped by the system (device idle, constraints): the run was cut short and may not have booked its next catch-up run, so book one.
                if (stopped) runCatching { catchUp(ctx, -1, params.jobId) }
                RUNNING.set(false)
                jobFinished(params, false)
            }
        }
        worker = t
        t.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        Journal.log("collect job ${params.jobId}: stopped by the system")
        worker?.interrupt()
        return false
    }

    companion object {
        /** True while a run is executing in this process (see [onStartJob]). */
        private val RUNNING = java.util.concurrent.atomic.AtomicBoolean(false)
        const val PERIODIC_ID = 1
        const val DEFER_ID = 2
        const val CATCHUP_ID = 3
        const val CATCHUP_ID_2 = 4
        const val CATCHUP_MS = 10 * 60_000L
        const val STALE_MS = 2 * 60 * 60_000L
        const val PERIOD_MS = 60 * 60_000L
        const val FLEX_MS = 15 * 60_000L
        const val DEFER_MS = 15 * 60_000L
        const val MAX_DEFERRALS = 8
        const val SOURCE_TIMEOUT_MS = 20_000L
        const val WALL_CAP_MS = 60_000L

        private fun component(c: Context) = ComponentName(c, CollectJob::class.java)

        /** Schedules the periodic job unless it is already pending with these parameters. Safe to call often. */
        fun ensureScheduled(c: Context) {
            val js = c.getSystemService(JobScheduler::class.java)
            val pending = js.getPendingJob(PERIODIC_ID)
            val lastStart = state(c).optLong("last_start", 0L)
            val stale = lastStart > 0 && System.currentTimeMillis() - lastStart > STALE_MS
            if (pending != null && pending.isPeriodic && pending.intervalMillis == PERIOD_MS && pending.isPersisted && !stale) return
            if (pending != null && stale) { js.cancel(PERIODIC_ID); Journal.log("collect job: no run for over ${STALE_MS / 3_600_000} h, scheduling it again") }
            val info = JobInfo.Builder(PERIODIC_ID, component(c))
                .setPeriodic(PERIOD_MS, FLEX_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build()
            val r = js.schedule(info)
            Journal.log("collect job scheduled: ${if (r == JobScheduler.RESULT_SUCCESS) "ok" else "FAILED"}")
        }

        /**
         * Books one catch-up run [CATCHUP_MS] from now unless one is already booked ([waiting] < 0: after a run the system stopped). The two ids take turns: a running job still counts as pending until it
         * finishes, and scheduling its own id again would stop it, so catch-up run 3 books 4 and 4 books 3.
         */
        private fun catchUp(c: Context, waiting: Int, runningId: Int) {
            val js = c.getSystemService(JobScheduler::class.java)
            val ids = listOf(CATCHUP_ID, CATCHUP_ID_2)
            if (ids.any { it != runningId && js.getPendingJob(it) != null }) return
            val id = if (runningId == CATCHUP_ID) CATCHUP_ID_2 else CATCHUP_ID
            val info = JobInfo.Builder(id, component(c))
                .setMinimumLatency(CATCHUP_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build()
            val r = js.schedule(info)
            val why = if (waiting < 0) "run cut short" else "achievement items: $waiting game(s) still to fetch"
            Journal.log("$why, catch-up run in ${CATCHUP_MS / 60_000} min${if (r == JobScheduler.RESULT_SUCCESS) "" else " (FAILED to book)"}")
        }

        fun pending(c: Context): JobInfo? = c.getSystemService(JobScheduler::class.java).getPendingJob(PERIODIC_ID)

        /** Job bookkeeping (deferrals in a row, last start) in files/collect.json: a file, not SharedPreferences, so the UI process never reads a stale cache. */
        fun state(c: Context): org.json.JSONObject =
            runCatching { org.json.JSONObject(java.io.File(c.filesDir, "collect.json").readText()) }.getOrDefault(org.json.JSONObject())

        private fun save(c: Context, deferrals: Int, lastStart: Long) {
            val f = java.io.File(c.filesDir, "collect.json")
            val tmp = java.io.File(c.filesDir, "collect.json.tmp")
            tmp.writeText(org.json.JSONObject().put("deferrals", deferrals).put("last_start", lastStart).toString())
            tmp.renameTo(f)
        }

        private fun runOnce(c: Context, jobId: Int) {
            Journal.init(c)
            val secrets = KeystoreSecrets.get(c)
            secrets.ingestInbox()
            secrets.ensureReceiverToken()
            secrets.purgeStaleOutbox()

            val st = state(c)
            // Debug builds only: the file files/debug-ignore-audio (made with run-as) lets a forced run go ahead during playback.
            val ignoreAudio = BuildConfig.DEBUG && java.io.File(c.filesDir, "debug-ignore-audio").exists()
            // isMusicActive alone is true while an app merely holds its output open: Kodi keeps a silent track running after playback stops ("keep audio
            // device alive"), which deferred runs for hours with nothing playing. So it also needs a started player: for an ordinary app the public list of
            // playback configurations holds only active (started) players, and Kodi's real playback shows there as a media AudioTrack.
            val am = c.getSystemService(AudioManager::class.java)
            val outputOpen = !ignoreAudio && am.isMusicActive
            val playing = outputOpen && runCatching { am.activePlaybackConfigurations.isNotEmpty() }.getOrDefault(true)
            if (outputOpen && !playing) Journal.log("audio output open but no app playing (e.g. Kodi keeping its device alive): not deferring")
            val n = st.optInt("deferrals", 0)
            if (playing && n < MAX_DEFERRALS) {
                save(c, n + 1, st.optLong("last_start", 0))
                val info = JobInfo.Builder(DEFER_ID, component(c))
                    .setMinimumLatency(DEFER_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build()
                c.getSystemService(JobScheduler::class.java).schedule(info)
                Journal.log("audio playing: deferred 15 min (${n + 1}/$MAX_DEFERRALS)")
                return
            }
            save(c, 0, System.currentTimeMillis())
            if (playing) Journal.log("audio still playing after $MAX_DEFERRALS deferrals: running anyway")

            val db = Db.get(c)
            val sctx = SourceContext(UrlHttp(), secrets, { Journal.log(it) }, { Instant.now() })
            val uid = Process.myUid()
            val wallStart = SystemClock.elapsedRealtime()
            val rxJob0 = TrafficStats.getUidRxBytes(uid)
            for (source in Sources.enabled(c)) {
                val left = WALL_CAP_MS - (SystemClock.elapsedRealtime() - wallStart)
                if (left <= 0) { Journal.log("60 s cap reached; ${source.name} skipped"); continue }
                val started = Instant.now()
                val cpu0 = Process.getElapsedCpuTime()
                val rx0 = TrafficStats.getUidRxBytes(uid)
                val tx0 = TrafficStats.getUidTxBytes(uid)
                var ok = false
                var error: String? = null
                var count: Int? = null
                val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "source-${source.name}").apply { isDaemon = true } }
                try {
                    // Debug builds only: files/debug-force-psn (made with run-as) makes this run fetch the PSN titles now ("force_next"); one-shot.
                    val forcePsn = source.name == "psn" && BuildConfig.DEBUG &&
                        java.io.File(c.filesDir, "debug-force-psn").let { f -> f.exists().also { if (it) f.delete() } }
                    val state = db.getState(source.name).let { if (forcePsn) io.github.robhannan.playtracker.core.sources.PsnSchedule.withForceNext(it) else it }
                    val future = pool.submit(Callable { source.collect(sctx, state) })
                    val (obs, newState) = try {
                        future.get(minOf(SOURCE_TIMEOUT_MS, left), TimeUnit.MILLISECONDS)
                    } catch (e: TimeoutException) {
                        future.cancel(true)
                        throw SourceException("timed out")
                    } catch (e: ExecutionException) {
                        throw e.cause ?: e
                    }
                    val r = db.commitSource(source.name, obs, newState)
                    ok = true
                    count = r.stored
                } catch (e: InterruptedException) {
                    error = "interrupted"
                    Thread.currentThread().interrupt()
                } catch (e: SourceException) {
                    error = e.message
                } catch (e: Exception) {
                    error = e.javaClass.simpleName
                } finally {
                    pool.shutdownNow()
                }
                // Artwork URLs the source saw: kept only when the source's own commit worked (a failed run's hints are dropped).
                // The same for achievement rows that came with the source's own request (Xbox), and the PSN hand-over (token and titles) for the trophy phase.
                val achRows = sctx.ach.drainRows()
                if (ok && achRows.isNotEmpty()) runCatching { db.commitAch(achRows) }.onFailure { Journal.log("achievements not stored: ${it.javaClass.simpleName}") }
                if (!ok && source.name == "psn") sctx.ach.psn = null
                if (!ok && source.name == "xbox") sctx.ach.xbox = null
                val hints = sctx.art.drain()
                if (ok && hints.isNotEmpty()) runCatching { db.upsertArtHints(hints) }.onFailure { Journal.log("art hints not stored: ${it.javaClass.simpleName}") }
                val cpu = Process.getElapsedCpuTime() - cpu0
                val rx = byteDelta(rx0, TrafficStats.getUidRxBytes(uid))
                val tx = byteDelta(tx0, TrafficStats.getUidTxBytes(uid))
                db.recordRun(source.name, started.iso(), Instant.now().iso(), ok, error, count, cpu, rx, tx)
                Journal.log("${source.name}: ${if (ok) "ok, $count new" else "failed ($error)"}, cpu ${cpu} ms")
                if (Thread.currentThread().isInterrupted) break
            }
            // Achievements and trophies next: their requests count in this run's network total, so they come before artwork, which only gets what is left.
            val psn = sctx.ach.psn
            sctx.ach.psn = null
            val xbox = sctx.ach.xbox
            sctx.ach.xbox = null
            if (!Thread.currentThread().isInterrupted) {
                val left = WALL_CAP_MS - (SystemClock.elapsedRealtime() - wallStart)
                if (left > 12_000) runCatching { AchPhase.run(c, sctx.http, secrets, psn, xbox, byteDelta(rxJob0, TrafficStats.getUidRxBytes(uid)) ?: 0L, left) }
                    .onFailure { Journal.log("achievements failed: ${it.javaClass.simpleName}") }
                    .onSuccess { waiting -> if (waiting > 0) catchUp(c, waiting, jobId) }
            }
            // Debug builds only: files/debug-force-derive (made with run-as) makes this run rebuild the derived tables even if nothing changed.
            val force = BuildConfig.DEBUG && java.io.File(c.filesDir, "debug-force-derive").let { f -> f.exists().also { if (it) f.delete() } }
            if (!Thread.currentThread().isInterrupted) DeriveRunner.runNow(c, force)
            // Then SteamGridDB: artwork addresses for the games played most recently (at most 40 small requests and about 200 KB, never past 0.95 MB for the whole run).
            if (!Thread.currentThread().isInterrupted) {
                val left = WALL_CAP_MS - (SystemClock.elapsedRealtime() - wallStart)
                if (left > 8_000) runCatching { SgdbPhase.run(c, sctx.http, secrets, byteDelta(rxJob0, TrafficStats.getUidRxBytes(uid)) ?: 0L, left) }
                    .onFailure { Journal.log("steamgriddb failed: ${it.javaClass.simpleName}") }
            }
            // Then IGDB: game details (summary, genres, time to beat) for the library, at most 30 small requests and about 300 KB, never past 0.95 MB for the whole run.
            if (!Thread.currentThread().isInterrupted) {
                val left = WALL_CAP_MS - (SystemClock.elapsedRealtime() - wallStart)
                if (left > 8_000) runCatching { IgdbPhase.run(c, sctx.http, secrets, byteDelta(rxJob0, TrafficStats.getUidRxBytes(uid)) ?: 0L, left) }
                    .onFailure { Journal.log("igdb failed: ${it.javaClass.simpleName}") }
            }
        }
    }
}
