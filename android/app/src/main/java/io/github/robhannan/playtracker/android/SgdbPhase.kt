package io.github.robhannan.playtracker.android

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.Secrets
import io.github.robhannan.playtracker.core.art.SgdbLimits
import io.github.robhannan.playtracker.core.art.SgdbPlanner
import io.github.robhannan.playtracker.core.art.SgdbRun
import io.github.robhannan.playtracker.core.byteDelta
import io.github.robhannan.playtracker.core.iso
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.WantToPlay

/**
 * The SteamGridDB phase of the hourly job: after sources, achievements and derive (it needs the merged games), it asks SteamGridDB which game each one is
 * and for the address of its poster, logo and backdrop (core/art/Sgdb.kt decides what and how much). Nothing is downloaded, only small JSON answers.
 * Without the key `steamgriddb.apikey` it does nothing at all (no request, no run row, no journal line) and the pages use the platforms' images.
 * A rejected key or a rate limit makes it stay away for a while (`source_state` row `sgdb`, key `block_until`). Recorded as a `sgdb` row in `runs`
 * (count = images and matches stored).
 */
object SgdbPhase {
    const val STATE = "sgdb"

    private val lock = ReentrantLock()
    private val reportHttp = UrlHttp()

    private fun blockedUntil(db: Db) = db.getState(STATE)?.optString("block_until")?.takeIf { it.isNotEmpty() }
        ?.let { runCatching { Instant.parse(it) }.getOrNull() }

    fun savedArt(c: Context, entry: WantToPlay, steamUrl: String?): GameArt {
        val db = Db.get(c)
        fun cached() = db.savedArt(entry, steamUrl)
        if (!lock.tryLock()) return cached().second
        try {
            val (input, art) = cached()
            val now = Instant.now()
            val plan = SgdbPlanner.plan(listOf(input), now)
            if (plan.isEmpty() || blockedUntil(db)?.isAfter(now) == true) return art
            val key = KeystoreSecrets.get(c).get("steamgriddb.apikey")?.trim().orEmpty()
            if (key.isEmpty()) return art
            val out = SgdbRun.run(reportHttp, key, plan, now, SgdbLimits(maxRequests = 5, maxMs = 8_000))
            out.blockUntil?.let { db.putState(STATE, JSONObject().put("block_until", it)) }
            db.commitSgdb(out.writes)
            return cached().second
        } catch (e: Exception) {
            Journal.log("SteamGridDB saved game lookup failed: ${e.javaClass.simpleName}")
            return GameArt()
        } finally {
            lock.unlock()
        }
    }

    /**
     * [rxSoFar]: bytes the job already received; [wallLeftMs]: what is left of the job's 60 s. Returns how many posters still wait for their full-size
     * address ([SgdbPlanner.backfillsLeft]) after a run that made progress without an error, else 0, so the job books a catch-up run only while the backfill moves.
     */
    fun run(c: Context, http: Http, secrets: Secrets, rxSoFar: Long, wallLeftMs: Long, now: Instant = Instant.now()): Int {
        if (!lock.tryLock()) return 0
        return try {
            collect(c, http, secrets, rxSoFar, wallLeftMs, now)
        } finally {
            lock.unlock()
        }
    }

    private fun collect(c: Context, http: Http, secrets: Secrets, rxSoFar: Long, wallLeftMs: Long, now: Instant): Int {
        val key = secrets.get("steamgriddb.apikey")?.trim().orEmpty()
        if (key.isEmpty()) return 0
        val db = Db.get(c)
        runCatching { db.replayArt() }  // art choices restored from a backup, if any, before the plan reads sgdb_game
        val blocked = blockedUntil(db)
        if (blocked != null && blocked.isAfter(now)) return 0
        val bytes = SgdbLimits.bytesFor(rxSoFar)
        if (bytes < 20_000L) return 0
        val plan = SgdbPlanner.plan(db.sgdbGames(), now)
        if (plan.isEmpty()) return 0

        val uid = Process.myUid()
        val startedAt = Instant.now()
        val cpu0 = Process.getElapsedCpuTime()
        val rx0 = TrafficStats.getUidRxBytes(uid)
        val tx0 = TrafficStats.getUidTxBytes(uid)
        val limits = SgdbLimits(maxBytes = bytes, maxMs = minOf(20_000L, wallLeftMs - 6_000L), clock = { SystemClock.elapsedRealtime() })
        var error: String? = null
        try {
            val out = SgdbRun.run(http, key, plan, now, limits)
            db.commitSgdb(out.writes)
            if (out.blockUntil != null) db.putState(STATE, JSONObject().put("block_until", out.blockUntil))
            else if (blocked != null) db.putState(STATE, JSONObject())
            error = out.error
            Journal.log(
                "steamgriddb: ${out.requests} request(s), ${out.matched} matched, ${out.images} image(s), ${out.bytes} bytes" +
                    (out.error?.let { ", stopped: $it" } ?: "") + (if (out.notes.isEmpty()) "" else " (" + out.notes.joinToString("; ") + ")"),
            )
            val stored = out.matched + out.images
            db.recordRun(
                STATE, startedAt.iso(), Instant.now().iso(), error == null, error, stored, Process.getElapsedCpuTime() - cpu0,
                byteDelta(rx0, TrafficStats.getUidRxBytes(uid)), byteDelta(tx0, TrafficStats.getUidTxBytes(uid)),
            )
            return if (error == null && out.writes.isNotEmpty()) SgdbPlanner.backfillsLeft(db.sgdbGames()) else 0
        } catch (e: Exception) {
            val what = "steamgriddb: ${e.javaClass.simpleName}"
            db.recordRun(STATE, startedAt.iso(), Instant.now().iso(), false, what, 0, Process.getElapsedCpuTime() - cpu0, byteDelta(rx0, TrafficStats.getUidRxBytes(uid)), byteDelta(tx0, TrafficStats.getUidTxBytes(uid)))
            Journal.log(what)
            return 0
        }
    }
}
