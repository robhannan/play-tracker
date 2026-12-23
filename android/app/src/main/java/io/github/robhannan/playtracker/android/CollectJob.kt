package io.github.robhannan.playtracker.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.os.PersistableBundle
import io.github.robhannan.playtracker.BuildConfig

/**
 * The hourly job (periodic 60 min, flex 15 min, any network, persisted). The run itself is the Rust library's ([Native.collect]: each source with a
 * 20 s limit inside a 60 s wall cap, then the phases; `playd_host::collect`); this is the SHIELD's scheduling around it. No wake locks beyond what JobScheduler holds for a running job. If audio is
 * playing it defers 15 minutes with a one-off job, at most 8 times in a row (the counter is persisted).
 *
 * Catch-up: while games still wait for their first achievement-item fetch, or for IGDB details ([IgdbPhase.run]: a new IgdbMeta.VERSION asks for every
 * game again), a run books a one-off run [CATCHUP_MS] later (job [CATCHUP_ID]); it stops by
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
            // An early run (the TV's nudge) is retried after the backoff rather than lost: the run in progress may have read the PSN state before the nudge.
            if (params.jobId in REFRESH_IDS) {
                FileJournal.log("collect job ${params.jobId}: another run is in progress, retrying later")
                jobFinished(params, true)
                return true
            }
            FileJournal.log("collect job ${params.jobId}: another run is in progress, skipped")
            return false
        }
        if (params.jobId in REFRESH_IDS) REFRESH_RUNNING.set(params.jobId)
        val t = Thread {
            try {
                runOnce(ctx, params.jobId, params.extras)
            } catch (e: Throwable) {
                FileJournal.log("collect job failed: ${e.javaClass.simpleName}")
            } finally {
                // Stopped by the system (device idle, constraints): the run was cut short and may not have booked its next catch-up run, so book one.
                if (stopped) runCatching { catchUp(ctx, -1, params.jobId) }
                REFRESH_RUNNING.set(0)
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
        FileJournal.log("collect job ${params.jobId}: stopped by the system")
        runCatching { Native.stopCollect() }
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
        /** The JobScheduler extra of an early run that forces the PSN titles fetch (`EXTRA_FORCE_PSN`). */
        const val EXTRA_FORCE_PSN = "force_psn"
        /** The early run the TV watcher asks for when a console stops being used (`POST /v1/refresh`, [bookRefresh]); two ids that take turns, as [catchUp]'s. */
        const val REFRESH_ID = 5
        const val REFRESH_ID_2 = 6
        private val REFRESH_IDS = setOf(REFRESH_ID, REFRESH_ID_2)
        /** The early run's id while one is executing, else 0. */
        private val REFRESH_RUNNING = java.util.concurrent.atomic.AtomicInteger(0)
        const val CATCHUP_MS = 10 * 60_000L
        const val STALE_MS = 2 * 60 * 60_000L
        const val PERIOD_MS = 60 * 60_000L
        const val FLEX_MS = 15 * 60_000L
        const val DEFER_MS = 15 * 60_000L
        const val MAX_DEFERRALS = 8

        private fun component(c: Context) = ComponentName(c, CollectJob::class.java)

        /** Schedules the periodic job unless it is already pending with these parameters. Safe to call often. */
        fun ensureScheduled(c: Context) {
            val js = c.getSystemService(JobScheduler::class.java)
            val pending = js.getPendingJob(PERIODIC_ID)
            val lastStart = state(c).optLong("last_start", 0L)
            val stale = lastStart > 0 && System.currentTimeMillis() - lastStart > STALE_MS
            if (pending != null && pending.isPeriodic && pending.intervalMillis == PERIOD_MS && pending.isPersisted && !stale) return
            if (pending != null && stale) { js.cancel(PERIODIC_ID); FileJournal.log("collect job: no run for over ${STALE_MS / 3_600_000} h, scheduling it again") }
            val info = JobInfo.Builder(PERIODIC_ID, component(c))
                .setPeriodic(PERIOD_MS, FLEX_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build()
            val r = js.schedule(info)
            FileJournal.log("collect job scheduled: ${if (r == JobScheduler.RESULT_SUCCESS) "ok" else "FAILED"}")
        }

        /**
         * Books one catch-up run [CATCHUP_MS] from now unless one is already booked ([waiting] < 0: after a run the system stopped). The two ids take turns: a running job still counts as pending until it
         * finishes, and scheduling its own id again would stop it, so catch-up run 3 books 4 and 4 books 3.
         */
        fun catchUp(c: Context, waiting: Int, runningId: Int, what: String? = null) {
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
            val why = what ?: if (waiting < 0) "run cut short" else "achievement items: $waiting game(s) still to fetch"
            FileJournal.log("$why, catch-up run in ${CATCHUP_MS / 60_000} min${if (r == JobScheduler.RESULT_SUCCESS) "" else " (FAILED to book)"}")
        }

        /** Books one catch-up run [CATCHUP_MS] from now (unless one is booked already), e.g. after a new sign-in. */
        fun bookSoon(c: Context, why: String) = catchUp(c, 0, -1, why)

        /**
         * Books the early run for [console] (`POST /v1/refresh`; the library worked out when: `Refresh.runAt`, [delayMs] from now, starting at [atMs]),
         * replacing one already booked, so requests can move it but never add runs. A PS5 nudge ([ps5]), or one already booked with it, asks the run
         * to force the PSN titles fetch. The run is an ordinary collect run (audio deferral, caps); it leaves the hourly job's timing alone.
         * Scheduling the id of a run in progress would stop it, so while one runs the booking takes the other id (and the cooldown puts it 10 minutes on).
         * False when it could not be booked (the receiver answers 500 "not booked").
         */
        @Synchronized
        fun bookRefresh(c: Context, console: String, delayMs: Long, atMs: Long, ps5: Boolean): Boolean {
            val js = c.getSystemService(JobScheduler::class.java)
            val running = REFRESH_RUNNING.get()
            val id = if (running == REFRESH_ID) REFRESH_ID_2 else REFRESH_ID
            val other = if (id == REFRESH_ID) REFRESH_ID_2 else REFRESH_ID
            val waiting = listOf(id, other).filter { it != running }.mapNotNull { js.getPendingJob(it) }
            val force = ps5 || waiting.any { it.extras.getBoolean(EXTRA_FORCE_PSN, false) }
            if (other != running && js.getPendingJob(other) != null) js.cancel(other)
            val info = JobInfo.Builder(id, component(c))
                .setMinimumLatency(delayMs)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_LINEAR)
                .setPersisted(true)
                .setExtras(PersistableBundle().apply { putBoolean(EXTRA_FORCE_PSN, force) })
                .build()
            val r = js.schedule(info)
            val local = java.time.Instant.ofEpochMilli(atMs).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
            FileJournal.log("refresh: $console stopped, early run at %02d:%02d${if (force) " (PSN forced)" else ""}${if (r == JobScheduler.RESULT_SUCCESS) "" else " (FAILED to book)"}".format(local.hour, local.minute))
            return r == JobScheduler.RESULT_SUCCESS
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

        private fun runOnce(c: Context, jobId: Int, extras: PersistableBundle) {
            if (!Native.ensure(c)) { FileJournal.log("collect job $jobId: the library did not start"); return }
            val secrets = KeystoreSecrets.get(c)
            Native.ingestInbox()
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
            if (outputOpen && !playing) FileJournal.log("audio output open but no app playing (e.g. Kodi keeping its device alive): not deferring")
            val n = st.optInt("deferrals", 0)
            if (playing && n < MAX_DEFERRALS) {
                save(c, n + 1, st.optLong("last_start", 0))
                val js = c.getSystemService(JobScheduler::class.java)
                // An early run's PSN request goes with it into the deferred run (kept if a deferred run is already booked with it).
                val force = extras.getBoolean(EXTRA_FORCE_PSN, false) ||
                    js.getPendingJob(DEFER_ID)?.extras?.getBoolean(EXTRA_FORCE_PSN, false) == true
                val info = JobInfo.Builder(DEFER_ID, component(c))
                    .setMinimumLatency(DEFER_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setExtras(PersistableBundle().apply { putBoolean(EXTRA_FORCE_PSN, force) })
                    .build()
                js.schedule(info)
                FileJournal.log("audio playing: deferred 15 min (${n + 1}/$MAX_DEFERRALS)")
                return
            }
            save(c, 0, System.currentTimeMillis())
            val refreshPsn = extras.getBoolean(EXTRA_FORCE_PSN, false)
            if (playing) FileJournal.log("audio still playing after $MAX_DEFERRALS deferrals: running anyway")

            // The run's catch-up bookings come back through NativeShell.catchUp with this job's id; an early run (5 or 6) starts the cooldown.
            Native.collect(refreshPsn, jobId, jobId in REFRESH_IDS)
        }
    }
}
