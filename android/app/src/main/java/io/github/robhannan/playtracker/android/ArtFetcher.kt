package io.github.robhannan.playtracker.android

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import io.github.robhannan.playtracker.core.art.ArtBudget
import io.github.robhannan.playtracker.core.art.ArtCache
import io.github.robhannan.playtracker.core.art.ArtFileInfo
import io.github.robhannan.playtracker.core.art.ArtFiles
import io.github.robhannan.playtracker.core.art.ArtJobRow
import io.github.robhannan.playtracker.core.art.ArtPlanner
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.art.ArtUrls
import io.github.robhannan.playtracker.core.byteDelta
import io.github.robhannan.playtracker.core.iso
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

/**
 * Downloads a few missing images per run (after the sources and derive), keeps `files/art/` under its cap, and records the work as an `art` run.
 * All decisions are core/art/Art.kt (plan, budget, backoff, eviction); this is the socket and the files. No timer of its own: it runs inside the
 * hourly job, inside its 60 s cap.
 */
object ArtFetcher {
    private const val GAP_MS = 1100L
    private const val CONNECT_MS = 6_000
    private const val READ_MS = 8_000
    private const val MAX_BYTES = 1_500_000
    private const val PHASE_MS = 25_000L

    private class Result(val bytes: ByteArray?, val permanent: Boolean, val hostDown: Boolean)

    /** [rxSoFar]: what this run's sources already received; [wallLeftMs]: what is left of the job's 60 s. */
    fun run(c: Context, rxSoFar: Long, wallLeftMs: Long) {
        val db = Db.get(c)
        val now = Instant.now()
        val dir = ArtStore.dir(c)
        dir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
        val files = db.artFiles()
        val total = files.sumOf { it.second }
        val budget = ArtBudget().forRun(rxSoFar)
        val plan = ArtPlanner.plan(db.artToDo(), now, budget.maxImages, ArtCache.isFull(total))
        if (plan.isNotEmpty() && budget.maxBytes > 0) download(c, db, plan, budget, minOf(PHASE_MS, wallLeftMs - 2_000))
        evict(c, db, now)
    }

    private fun download(c: Context, db: Db, plan: List<ArtJobRow>, budget: ArtBudget, phaseMs: Long) {
        val uid = Process.myUid()
        val started = Instant.now()
        val cpu0 = Process.getElapsedCpuTime()
        val rx0 = TrafficStats.getUidRxBytes(uid)
        val tx0 = TrafficStats.getUidTxBytes(uid)
        val t0 = SystemClock.elapsedRealtime()
        val lastByHost = HashMap<String, Long>()
        val down = HashSet<String>()
        var stored = 0
        var tried = 0
        var bytes = 0L
        var error: String? = null
        try {
            for (r in plan) {
                if (!budget.allows(tried, bytes)) break
                if (SystemClock.elapsedRealtime() - t0 > phaseMs || Thread.currentThread().isInterrupted) break
                val url = ArtUrls.downloadUrl(r.url, r.role)
                val host = runCatching { URL(url).host }.getOrNull() ?: continue
                if (host in down) continue
                tried++
                val wait = (lastByHost[host] ?: 0L) + GAP_MS - SystemClock.elapsedRealtime()
                if (wait > 0) Thread.sleep(wait)
                val res = fetch(url)
                lastByHost[host] = SystemClock.elapsedRealtime()
                bytes += res.bytes?.size ?: 0
                if (res.hostDown) down.add(host)
                val out = res.bytes?.let { ArtImage.process(it, r.role) }
                if (out == null) {
                    val (st, tries, next) = ArtPlanner.afterFailure(r, res.permanent, Instant.now())
                    db.artFailed(r, st, tries, next)
                    continue
                }
                val name = ArtFiles.fileName(r.source, r.sourceGameId, r.role)
                val dir = ArtStore.dir(c)
                val part = File(dir, "$name.part")
                part.writeBytes(out.bytes)
                if (!part.renameTo(File(dir, name))) { part.delete(); continue }
                db.artStored(r, name, out.bytes.size, out.width, out.height, ArtShape.of(out.width, out.height), Instant.now().iso())
                stored++
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            error = "interrupted"
        } catch (e: Exception) {
            error = e.javaClass.simpleName
        }
        val rx = byteDelta(rx0, TrafficStats.getUidRxBytes(uid))
        val tx = byteDelta(tx0, TrafficStats.getUidTxBytes(uid))
        val cpu = Process.getElapsedCpuTime() - cpu0
        db.recordRun("art", started.iso(), Instant.now().iso(), error == null, error, stored, cpu, rx, tx)
        Journal.log("art: ${if (error == null) "ok" else "failed ($error)"}, $stored stored of $tried tried, $bytes bytes, cpu $cpu ms")
    }

    private fun evict(c: Context, db: Db, now: Instant) {
        val info = db.artFiles().map { (file, bytes, last) -> ArtFileInfo(file, bytes, File(ArtStore.dir(c), file).lastModified(), ArtPlanner.isRecent(last, now)) }
        val drop = ArtCache.evict(info)
        if (drop.isEmpty()) return
        for (f in drop) File(ArtStore.dir(c), f.name).delete()
        db.artEvicted(drop.map { it.name }, now.plus(ArtPlanner.EVICTED_RETRY).toString())
        Journal.log("art: evicted ${drop.size} file(s), ${drop.sumOf { it.bytes }} bytes")
    }

    /** One GET of an image, following up to 3 redirects that stay on allowed image hosts. */
    private fun fetch(first: String): Result {
        var url = first
        for (hop in 0..3) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_MS; readTimeout = READ_MS; instanceFollowRedirects = false
                    setRequestProperty("Accept", "image/*"); setRequestProperty("User-Agent", "play-tracker")
                }
                val status = conn.responseCode
                when {
                    status in 300..399 -> { url = ArtUrls.redirectTarget(url, conn.getHeaderField("Location")) ?: return Result(null, false, false); continue }
                    status == 404 || status == 410 -> return Result(null, true, false)
                    status !in 200..299 -> return Result(null, false, status == 429 || status >= 500)
                }
                if (conn.contentLengthLong > MAX_BYTES) return Result(null, false, false)
                val out = ByteArrayOutputStream(maxOf(conn.contentLength, 16 * 1024))
                conn.inputStream.use { s ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_BYTES) return Result(null, false, false)
                    }
                }
                return Result(out.toByteArray(), false, false)
            } catch (e: IOException) {
                return Result(null, false, true)
            } finally {
                conn?.disconnect()
            }
        }
        return Result(null, false, false)
    }
}
