// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.Refresh
import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.SourceContext
import io.github.robhannan.playtracker.core.SourceException
import io.github.robhannan.playtracker.core.byteDelta
import io.github.robhannan.playtracker.core.iso
import java.io.File
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One collect run (section 2, "The jobs"): each source in turn with a [SOURCE_TIMEOUT_MS] limit inside a [WALL_CAP_MS] wall cap, then the achievement
 * phase, derive (and story), SteamGridDB and IGDB, each only if enough of the cap is left. The platform decides when it runs: the SHIELD's JobScheduler
 * (android/CollectJob.kt, which also defers for audio first) or the home server's scheduler. One run at a time is the caller's job.
 *
 * [catchUp] books a catch-up run about ten minutes on, with the number of games still waiting and a reason (null: achievement items); the platform picks
 * the id. An early run from the TV may ask for the PSN titles ([refreshPsn]).
 */
object Collect {
    const val SOURCE_TIMEOUT_MS = 20_000L
    const val WALL_CAP_MS = 60_000L

    /** [http], [sources] and [now] are test seams (the WP16 R5a and R5b differential runs); production passes none. */
    fun run(
        c: Host,
        refreshPsn: Boolean,
        catchUp: (waiting: Int, what: String?) -> Unit,
        http: Http = UrlHttp(),
        sources: List<io.github.robhannan.playtracker.core.RemoteSource> = Sources.enabled(c),
        now: () -> Instant = Instant::now,
    ) {
        val db = c.db
        val secrets = c.secrets
        val sctx = SourceContext(http, secrets, { Journal.log(it) }, now)
        val wallStart = Platform.elapsedMs()
        val rxJob0 = Platform.rxBytes()
        for (source in sources) {
            val left = WALL_CAP_MS - (Platform.elapsedMs() - wallStart)
            if (left <= 0) { Journal.log("60 s cap reached; ${source.name} skipped"); continue }
            val started = now()
            val cpu0 = Platform.cpuMs()
            val rx0 = Platform.rxBytes()
            val tx0 = Platform.txBytes()
            var ok = false
            var error: String? = null
            var count: Int? = null
            val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "source-${source.name}").apply { isDaemon = true } }
            try {
                // Debug builds only: files/debug-force-psn (made with run-as) makes this run fetch the PSN titles now ("force_next"); one-shot.
                // An early run from the TV (or its deferral) asks for it too, unless the titles were fetched in the last few minutes (Refresh.PSN_MIN_GAP).
                val debugPsn = source.name == "psn" && c.debug &&
                    File(c.filesDir, "debug-force-psn").let { f -> f.exists().also { if (it) f.delete() } }
                val stored = db.getState(source.name)
                val forcePsn = debugPsn || (source.name == "psn" && refreshPsn && Refresh.forcePsn(stored, now()))
                val state = stored.let { if (forcePsn) io.github.robhannan.playtracker.core.sources.PsnSchedule.withForceNext(it) else it }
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
            val cpu = Platform.cpuMs() - cpu0
            val rx = byteDelta(rx0, Platform.rxBytes())
            val tx = byteDelta(tx0, Platform.txBytes())
            db.recordRun(source.name, started.iso(), now().iso(), ok, error, count, cpu, rx, tx)
            Journal.log("${source.name}: ${if (ok) "ok, $count new" else "failed ($error)"}, cpu ${cpu} ms")
            if (Thread.currentThread().isInterrupted) break
        }
        // Achievements and trophies next: their requests count in this run's network total, so they come before artwork, which only gets what is left.
        val psn = sctx.ach.psn
        sctx.ach.psn = null
        val xbox = sctx.ach.xbox
        sctx.ach.xbox = null
        if (!Thread.currentThread().isInterrupted) {
            val left = WALL_CAP_MS - (Platform.elapsedMs() - wallStart)
            if (left > 12_000) runCatching { AchPhase.run(c, sctx.http, secrets, psn, xbox, byteDelta(rxJob0, Platform.rxBytes()) ?: 0L, left) }
                .onFailure { Journal.log("achievements failed: ${it.javaClass.simpleName}") }
                .onSuccess { waiting -> if (waiting > 0) catchUp(waiting, null) }
        }
        // Debug builds only: files/debug-force-derive (made with run-as) makes this run rebuild the derived tables even if nothing changed.
        val force = c.debug && File(c.filesDir, "debug-force-derive").let { f -> f.exists().also { if (it) f.delete() } }
        if (!Thread.currentThread().isInterrupted) DeriveRunner.runNow(c, force)
        // Then SteamGridDB: artwork addresses for the games played most recently (at most 40 small requests and about 200 KB, never past 0.95 MB for the whole run).
        if (!Thread.currentThread().isInterrupted) {
            val left = WALL_CAP_MS - (Platform.elapsedMs() - wallStart)
            if (left > 8_000) runCatching { SgdbPhase.run(c, sctx.http, secrets, byteDelta(rxJob0, Platform.rxBytes()) ?: 0L, left) }
                .onFailure { Journal.log("steamgriddb failed: ${it.javaClass.simpleName}") }
        }
        // Then IGDB: game details (summary, genres, time to beat) for the library, at most 30 small requests and about 300 KB, never past 0.95 MB for the whole run.
        if (!Thread.currentThread().isInterrupted) {
            val left = WALL_CAP_MS - (Platform.elapsedMs() - wallStart)
            if (left > 8_000) runCatching { IgdbPhase.run(c, sctx.http, secrets, byteDelta(rxJob0, Platform.rxBytes()) ?: 0L, left) }
                .onFailure { Journal.log("igdb failed: ${it.javaClass.simpleName}") }
                // game details still to fetch (a new IgdbMeta.VERSION asks for every game again): every 10 minutes until they are in, not hourly
                .onSuccess { due -> if (due > 0) catchUp(due, "igdb details: $due game(s) still to fetch") }
        }
    }
}
