package io.github.robhannan.playtracker.android

import io.github.robhannan.playtracker.core.db.ReportQueries
import io.github.robhannan.playtracker.core.db.Db
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.derive.Derive
import io.github.robhannan.playtracker.core.derive.Synthetic
import io.github.robhannan.playtracker.core.report.Html
import java.io.File
import io.github.robhannan.playtracker.core.host.Journal
import io.github.robhannan.playtracker.core.host.DeriveRunner

/**
 * Debug builds only (WP7 acceptance): `adb shell am broadcast -n io.github.robhannan.playtracker/.android.DeriveBenchReceiver -a io.github.robhannan.playtracker.DERIVE_BENCH`
 * generates a year of synthetic observations in memory and logs (Journal, read with run-as) how long derive takes: the pure
 * computation three times, then the whole rebuild (read, derive, write) against a scratch db file in the cache dir that is
 * deleted afterwards. The real play.db is never touched. DUMP-guarded in the manifest so only adb can send it.
 */
class DeriveBenchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val pending = goAsync()
        val app = context.applicationContext
        Thread({
            try {
                FileJournal.init(app)
                bench(app)
            } catch (e: Throwable) {
                Journal.log("derive bench failed: ${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }, "derive-bench").start()
    }

    private fun bench(c: Context) {
        benchOne(c, "heavy year (60 games on hourly totals, 40% of days each)", Synthetic.year())
        benchOne(c, "lighter year (12 games on hourly totals)", Synthetic.year(played = 12))
    }

    private fun benchOne(c: Context, label: String, obs: List<io.github.robhannan.playtracker.core.Observation>) {
        val times = (1..3).map {
            val cpu0 = Process.getElapsedCpuTime(); val w0 = SystemClock.elapsedRealtime()
            val r = Derive.run(obs)
            "${SystemClock.elapsedRealtime() - w0} ms (cpu ${Process.getElapsedCpuTime() - cpu0}, ${r.games.size} games, ${r.playDays.size} days)"
        }
        Journal.log("derive bench [$label]: ${obs.size} synthetic observations; derive only, 3 runs: ${times.joinToString("; ")}")

        val f = File(c.cacheDir, "derive-bench.db")
        f.delete()
        val raw = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null)
        val db = AndroidSqlDb(raw)
        try {
            Db.SCHEMA_V1.forEach(db::execSQL)
            Db.MIGRATION_V4_SQL.forEach(db::execSQL)  // lifetime_totals.at_least
            db.beginTransaction()
            try {
                for (o in obs) {
                    val cv = ContentValues().apply {
                        put("source", o.source); put("kind", o.kind.wire); put("observed_at", o.observedAt); put("source_game_id", o.sourceGameId)
                        put("title", o.title); put("platform", o.platform); put("payload", o.payload.toString()); put("dedupe_key", o.dedupeKey)
                    }
                    raw.insert("observations", null, cv)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val cpu0 = Process.getElapsedCpuTime(); val w0 = SystemClock.elapsedRealtime()
            val s = DeriveRunner.rebuild(db, force = true)!!
            val wall = SystemClock.elapsedRealtime() - w0
            Journal.log("derive bench [$label]: full rebuild on a scratch db: $wall ms wall, cpu ${Process.getElapsedCpuTime() - cpu0} ms (read ${s.readMs}, derive ${s.deriveMs}, write ${s.writeMs}); ${s.games} games, ${s.playDays} play days, ${s.lifetime} lifetime, ${s.sessions} sessions")
            // WP9: the report page over the rebuilt year (queries, then rendering), cold then warm; "now" is the middle of December.
            val now = java.time.Instant.parse("2026-12-15T12:00:00Z")
            val renders = (1..3).map {
                val c0 = Process.getElapsedCpuTime(); val q0 = SystemClock.elapsedRealtime()
                val data = ReportQueries.load(db, now, listOf("steam", "psn"))
                val q1 = SystemClock.elapsedRealtime()
                val html = Html.render(data, "bench")
                val q2 = SystemClock.elapsedRealtime()
                "${q2 - q0} ms (queries ${q1 - q0}, render ${q2 - q1}, cpu ${Process.getElapsedCpuTime() - c0}; ${data.games.size} games, ${data.days.size} recent days, ${html.length / 1024} KB)"
            }
            Journal.log("report bench [$label]: page for a year of data, 3 runs: ${renders.joinToString("; ")}")
            val again = DeriveRunner.rebuild(db)
            Journal.log("derive bench [$label]: second call with nothing changed: ${if (again == null) "skipped" else "RAN"}")
        } finally {
            raw.close()
            File(c.cacheDir, "derive-bench.db").delete(); File(c.cacheDir, "derive-bench.db-journal").delete(); File(c.cacheDir, "derive-bench.db-wal").delete(); File(c.cacheDir, "derive-bench.db-shm").delete()
        }
    }
}
