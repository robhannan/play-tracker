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

/**
 * The SteamGridDB phase of the hourly job: after sources, achievements and derive (it needs the merged games), it asks SteamGridDB which game each one is
 * and for the address of its poster, logo and backdrop (core/art/Sgdb.kt decides what and how much). Nothing is downloaded, only small JSON answers.
 * Without the key `steamgriddb.apikey` it does nothing at all (no request, no run row, no journal line) and the pages use the platforms' images.
 * A rejected key or a rate limit makes it stay away for a while (`source_state` row `sgdb`, key `block_until`). Recorded as a `sgdb` row in `runs`
 * (count = images and matches stored).
 */
object SgdbPhase {
    const val STATE = "sgdb"

    /** [rxSoFar]: bytes the job already received; [wallLeftMs]: what is left of the job's 60 s. */
    fun run(c: Context, http: Http, secrets: Secrets, rxSoFar: Long, wallLeftMs: Long, now: Instant = Instant.now()) {
        val key = secrets.get("steamgriddb.apikey")?.trim().orEmpty()
        if (key.isEmpty()) return
        val db = Db.get(c)
        runCatching { db.replayArt() }  // art choices restored from a backup, if any, before the plan reads sgdb_game
        val blocked = db.getState(STATE)?.optString("block_until")?.takeIf { it.isNotEmpty() }?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (blocked != null && blocked.isAfter(now)) return
        val bytes = SgdbLimits.bytesFor(rxSoFar)
        if (bytes < 20_000L) return
        val plan = SgdbPlanner.plan(db.sgdbGames(), now)
        if (plan.isEmpty()) return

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
        } catch (e: Exception) {
            val what = "steamgriddb: ${e.javaClass.simpleName}"
            db.recordRun(STATE, startedAt.iso(), Instant.now().iso(), false, what, 0, Process.getElapsedCpuTime() - cpu0, byteDelta(rx0, TrafficStats.getUidRxBytes(uid)), byteDelta(tx0, TrafficStats.getUidTxBytes(uid)))
            Journal.log(what)
        }
    }
}
