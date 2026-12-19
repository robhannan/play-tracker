package io.github.robhannan.playtracker.phone.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.ComponentName
import android.content.Context
import io.github.robhannan.playtracker.phone.core.HttpResult
import io.github.robhannan.playtracker.phone.core.PhoneRun
import io.github.robhannan.playtracker.phone.core.Send
import io.github.robhannan.playtracker.phone.core.Wire
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * The phone app's only background work (WP14 A2): a persisted periodic job, about hourly, that reads the usage events since its cursor, turns
 * them into sessions (core/PhoneRun) and sends the closed ones (core/Send). No service, no wake lock, no alarms; JobScheduler holds the wake lock
 * while the job runs. Job ids: 1 the periodic job, 2 a one-off run asked for on the screen.
 */
class PhoneJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread({
            try { Runner.run(applicationContext) } catch (e: Exception) { Log.add(applicationContext, "run failed: ${e.javaClass.simpleName}") }
            jobFinished(params, false)
        }, "playd-phone-job").start()
        return true
    }

    // The run is short; if the system stops it the state file still holds the last complete run, so the next run simply repeats the work.
    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        const val PERIODIC = 1
        const val NOW = 2
        private const val PERIOD_MS = 60 * 60_000L
        private const val FLEX_MS = 15 * 60_000L

        /** Schedules the periodic job unless it already is (called whenever the screen opens; the job itself survives reboots and updates). */
        fun ensureScheduled(c: Context, replace: Boolean = false) {
            val js = c.getSystemService(JobScheduler::class.java)
            if (!replace && js.getPendingJob(PERIODIC) != null) return
            val r = js.schedule(
                JobInfo.Builder(PERIODIC, ComponentName(c, PhoneJob::class.java))
                    .setPeriodic(PERIOD_MS, FLEX_MS)
                    .setPersisted(true)
                    .build(),
            )
            Log.add(c, if (r == JobScheduler.RESULT_SUCCESS) "hourly job scheduled" else "hourly job could not be scheduled")
        }

        /** A one-off run soon (the screen's "Read and send now"). */
        fun runSoon(c: Context) {
            c.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(NOW, ComponentName(c, PhoneJob::class.java)).setMinimumLatency(0).setOverrideDeadline(5_000).build(),
            )
        }

        fun pending(c: Context): JobInfo? = c.getSystemService(JobScheduler::class.java).getPendingJob(PERIODIC)
    }
}

/** Refresh existing installations on upgrade so a quiet phone can backfill icons without opening Playd. */
class PhoneUpdate : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED || PhoneJob.pending(context) == null) return
        PhoneJob.ensureScheduled(context, replace = true)
        PhoneJob.runSoon(context)
    }
}

/** One run: read, spool, send. Everything that decides anything is in core/; this only does the reading, the files and the HTTP. */
object Runner {
    fun run(c: Context) = synchronized(Store.lock) {
        val now = System.currentTimeMillis()
        val status = Store.status(c)
        status.put("run_at", now)
        if (!Usage.hasAccess(c)) {
            status.put("run_note", "Usage access is off: nothing read")
            Store.saveStatus(c, status)
            Log.add(c, "run: no usage access")
            return@synchronized
        }
        val state = Store.loadState(c)
        val rules = Store.rules(c, Usage.launchers(c))
        val meta = HashMap<String, io.github.robhannan.playtracker.phone.core.AppMeta?>()
        val oldest = if (PhoneRun.needsOldest(state, now)) Usage.oldestHeld(c, now) else null
        val r = PhoneRun.run(
            state, now, oldest,
            read = { from, to -> Usage.read(c, from, to) },
            detect = { pkg -> rules.detect(pkg, meta.getOrPut(pkg) { Usage.meta(c, pkg) }, state.known) },
            newId = { UUID.randomUUID().toString() },
        )
        // Saved before sending: the spool now holds the closed sessions together with the cursor that produced them.
        Store.saveState(c, state)
        r.gap?.let { Log.add(c, "events lost: ${Wire.iso(it.fromMs)} to ${Wire.iso(it.toMs)} (the job did not run while the phone still held them)") }
        val note = "read ${r.events} event(s), ${r.closed.size} new session(s), ${state.spool.size} waiting" + (state.machine.open?.let { ", playing ${it.game.title}" } ?: "")
        status.put("run_note", note)
        Log.add(c, "run: $note")

        val pairing = SecretStore.pairing(c)
        if (pairing == null) {
            if (state.spool.isNotEmpty()) status.put("send_note", "not paired: sessions wait")
            Store.saveStatus(c, status)
            return@synchronized
        }
        if (state.spool.isNotEmpty()) {
            val out = Send.run(state, pairing) { url, body -> Http.post(url, body, pairing.token) }
            val line = out.line(state.gapNote)
            if (out.ok) state.gapNote = null   // a gap is named in the line of the first send that gets through after it
            Store.saveState(c, state)
            Log.add(c, line)
            status.put("send_at", now).put("send_ok", out.ok).put("send_note", line)
            Store.saveStatus(c, status)
            if (!out.ok) return@synchronized
        } else Store.saveStatus(c, status)
        AppIcons.sync(c, pairing, state.known.keys, rules)
    }
}

/** Plain HTTP to the receiver on the home network or Tailscale. The token goes only in the Authorization header and is never logged. */
object Http {
    private const val CONNECT_MS = 5_000
    private const val READ_MS = 15_000

    fun post(url: String, body: String, token: String): HttpResult? = request(url, "POST", body.toByteArray(Charsets.UTF_8), token)

    fun icon(url: String, png: ByteArray, token: String): HttpResult? = request(url, "POST", png, token, "image/png")

    /** The report screen's sign-in (`ReportSession`): an empty POST. A short connect timeout, so the LAN address fails fast away from home. */
    fun reportSession(url: String, token: String): HttpResult? = request(url, "POST", ByteArray(0), token, connectMs = 2_500)

    /** `GET /v1/health` (no auth, no data): whether the receiver answers. */
    fun healthy(base: String): Boolean = request("$base/v1/health", "GET", null, null)?.status == 200

    /** At most [max] bytes as UTF-8 (InputStream.readNBytes needs API 33). */
    private fun readUpTo(s: java.io.InputStream, max: Int): String {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (buf.size() < max) {
            val n = s.read(chunk, 0, minOf(chunk.size, max - buf.size()))
            if (n < 0) break
            buf.write(chunk, 0, n)
        }
        return buf.toString("UTF-8")
    }

    private fun request(url: String, method: String, bytes: ByteArray?, token: String?, type: String = "application/json", connectMs: Int = CONNECT_MS): HttpResult? {
        val conn = try { URL(url).openConnection() as HttpURLConnection } catch (e: IOException) { return null }
        return try {
            conn.connectTimeout = connectMs
            conn.readTimeout = READ_MS
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.requestMethod = method
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            if (bytes != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", type)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { s -> readUpTo(s, 64 * 1024) } ?: ""
            HttpResult(status, text)
        } catch (e: IOException) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
