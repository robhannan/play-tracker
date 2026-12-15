package io.github.robhannan.playtracker.android

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import io.github.robhannan.playtracker.BuildConfig
import io.github.robhannan.playtracker.core.Http
import io.github.robhannan.playtracker.core.Secrets
import io.github.robhannan.playtracker.core.ach.AchBudget
import io.github.robhannan.playtracker.core.ach.AchLimits
import io.github.robhannan.playtracker.core.ach.AchOutcome
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.PsnAch
import io.github.robhannan.playtracker.core.ach.PsnHandoff
import io.github.robhannan.playtracker.core.ach.SteamAch
import io.github.robhannan.playtracker.core.ach.XboxDates
import io.github.robhannan.playtracker.core.ach.XboxHandoff
import io.github.robhannan.playtracker.core.byteDelta
import io.github.robhannan.playtracker.core.iso
import org.json.JSONObject
import java.time.Instant

/**
 * The achievements phase of the hourly job: after the sources (their play data is committed) and before derive and artwork, so what it receives is
 * counted in the run's network total before artwork looks at what is left. Each provider is independent and its failure only ends its own part:
 *  - Steam: [SteamAch.plan] picks at most [AchBudget.steamRequests] games (seed, then only games whose play changed, plus one re-check).
 *  - PlayStation: only on a run that fetched the titles list (every 3 h or forced); it reuses that run's access token ([PsnHandoff]).
 * Xbox: its achievement counts come with the title history (stored by the job after the Xbox commit); this phase adds, for Xbox titles of unknown play
 * time with earned achievements, the first/last unlock and unlock days ([XboxDates], table `ach_dates`): at most [XboxDates.MAX_REQUESTS] requests, only
 * with 20 or more of the hourly 150 left.
 * Recorded as an `achievements` row in `runs` (count = rows written). Nothing here touches observations.
 */
object AchPhase {
    /** [rxSoFar]: bytes the job's sources already received; [wallLeftMs]: what is left of the job's 60 s. */
    fun run(c: Context, http: Http, secrets: Secrets, psn: PsnHandoff?, xbox: XboxHandoff?, rxSoFar: Long, wallLeftMs: Long, now: Instant = Instant.now()) {
        val db = Db.get(c)
        val budget = AchBudget()
        val clock = { SystemClock.elapsedRealtime() }
        val started = clock()
        val bytesLeft = budget.left(rxSoFar)
        val steamKey = secrets.get("steam.apikey")?.trim().orEmpty()
        val steamPlan = if (steamKey.isNotEmpty() && BuildConfig.STEAM_ID.isNotEmpty()) SteamAch.plan(db.getState("steam"), db.getState(SteamAch.STATE), budget.steamRequests) else emptyList()
        val xboxKey = if (xbox != null) secrets.get("xbox.openxbl")?.trim().orEmpty() else ""
        val xboxPicks = if (xbox != null && xboxKey.isNotEmpty()) XboxDates.plan(xbox.titles, db.getState("xbox"), db.achDatesStored(), xbox.remaining, now) else emptyList()
        if (steamPlan.isEmpty() && psn == null && xboxPicks.isEmpty()) return   // nothing to ask this run: no request, no run row

        val uid = Process.myUid()
        val startedAt = Instant.now()
        val cpu0 = Process.getElapsedCpuTime()
        val rx0 = TrafficStats.getUidRxBytes(uid)
        val tx0 = TrafficStats.getUidTxBytes(uid)
        val rows = ArrayList<AchRow>()
        val states = LinkedHashMap<String, JSONObject>()
        val errors = ArrayList<String>()
        var spent = 0L
        var dateRows = 0
        val deadline = started + minOf(30_000L, wallLeftMs - 8_000L)   // a request already started may still take its own timeout

        fun left() = deadline - clock() - 8_000L
        fun take(name: String, o: AchOutcome, state: String) {
            rows.addAll(o.rows)
            o.state?.let { states[state] = it }
            o.error?.let { errors.add(it) }
            spent += o.bytes
            Journal.log("$name: ${o.requests} request(s), ${o.rows.size} row(s), ${o.bytes} bytes${o.error?.let { ", stopped: $it" } ?: ""}${if (o.notes.isEmpty()) "" else " (" + o.notes.joinToString("; ") + ")"}")
        }

        if (steamPlan.isNotEmpty() && left() > 3_000L && bytesLeft > 0) {
            val limits = AchLimits(budget.steamRequests, minOf(budget.steamBytes, bytesLeft), minOf(budget.steamMs, left()), clock)
            runCatching { SteamAch.run(http, steamKey, BuildConfig.STEAM_ID, db.getState("steam"), db.getState(SteamAch.STATE), limits, now) }
                .onSuccess { take("steam achievements", it, SteamAch.STATE) }
                .onFailure { errors.add("steam achievements: ${it.javaClass.simpleName}") }
        }
        if (psn != null && left() > 3_000L && bytesLeft - spent > 0) {
            val limits = AchLimits(budget.psnRequests, minOf(budget.psnBytes, bytesLeft - spent), minOf(budget.psnMs, left()), clock)
            runCatching { PsnAch.run(PsnAch.HttpApi(http, psn.access), psn.titles, db.getState(PsnAch.STATE), now, limits) }
                .onSuccess { take("psn trophies", it, PsnAch.STATE) }
                .onFailure { errors.add("psn trophies: ${it.javaClass.simpleName}") }
        }
        if (xbox != null && xboxPicks.isNotEmpty() && left() > 8_000L && bytesLeft - spent > 0) {
            val limits = AchLimits(XboxDates.MAX_REQUESTS, minOf(100_000L, bytesLeft - spent), minOf(15_000L, left()), clock)
            runCatching { XboxDates.run(http, xboxKey, xbox.xuid, xboxPicks, limits, xbox.remaining, now) }
                .onSuccess { o ->
                    spent += o.bytes
                    o.error?.let { errors.add(it) }
                    runCatching { db.commitAchDates(o.rows) }.onFailure { errors.add("achievement dates not stored: ${it.javaClass.simpleName}") }
                    dateRows = o.rows.size
                    Journal.log("xbox achievement dates: ${o.requests} request(s), ${o.rows.size} title(s), ${o.bytes} bytes, ${o.remaining ?: "?"} requests left this hour${o.error?.let { ", stopped: $it" } ?: ""}${if (o.notes.isEmpty()) "" else " (" + o.notes.joinToString("; ") + ")"}")
                }
                .onFailure { errors.add("xbox achievement dates: ${it.javaClass.simpleName}") }
        }
        runCatching { db.commitAch(rows, states) }.onFailure { errors.add("achievements not stored: ${it.javaClass.simpleName}") }
        val cpu = Process.getElapsedCpuTime() - cpu0
        db.recordRun(
            "achievements", startedAt.iso(), Instant.now().iso(), errors.isEmpty(), errors.joinToString("; ").ifEmpty { null }, rows.size + dateRows, cpu,
            byteDelta(rx0, TrafficStats.getUidRxBytes(uid)), byteDelta(tx0, TrafficStats.getUidTxBytes(uid)),
        )
    }
}
