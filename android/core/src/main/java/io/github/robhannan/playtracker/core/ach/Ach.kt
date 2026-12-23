// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.sources.XboxTitle
import org.json.JSONObject
import java.time.Instant

/**
 * Achievements and trophies (no `android.*`). Not play data: they live in the `achievements` table (4.2, schema v6), one row per source key, never in
 * observations, never exported, never turned into play days (unlock times could date play later; see "Achievements" in docs/PLAN.md section 8).
 */
object AchStatus {
    const val OK = "ok"
    /** The game has no achievements (Steam: "Requested app has no stats"; Xbox: no gamerscore). Not shown. */
    const val NONE = "none"
}

/**
 * One source key's achievements. [earned]/[total] count achievements (PSN: trophies, platinum included); [total] is null when the source does not
 * say (Xbox titles whose `totalAchievements` is 0 although some are unlocked). [pointsEarned]/[pointsTotal] are Xbox gamerscore (null elsewhere).
 * [lastUnlock] is an ISO time or null. [detail] is platform specific: PSN `{pct, np, plat, b,s,g,p (earned), db,ds,dg,dp (defined)}`, Xbox `{pct, base_done}`.
 */
data class AchRow(
    val source: String, val sourceGameId: String, val earned: Int, val total: Int?, val pointsEarned: Int? = null, val pointsTotal: Int? = null,
    val lastUnlock: String? = null, val detail: JSONObject? = null, val fetchedAt: String = "", val status: String = AchStatus.OK,
    /** Xbox titles of unknown play time only (`ach_dates`, see [XboxDates]): the first unlock (ISO UTC) and the number of distinct unlock days; [lastUnlock] is then filled too. Read-side only. */
    val firstUnlock: String? = null, val unlockDays: Int? = null,
) {
    /** Only a complete list earns gold. Xbox sometimes reports only Gamerscore. */
    val completed: Boolean get() = when {
        total != null && total > 0 -> earned == total
        else -> source == "xbox" && pointsTotal != null && pointsTotal > 0 && pointsEarned == pointsTotal
    }

    val baseOnly: Boolean get() = !completed && detail?.optInt("base_done") == 1

    val scorePercent: Int? get() = if (pointsTotal != null && pointsTotal > 0 && pointsEarned != null)
        (pointsEarned.toLong() * 100 / pointsTotal).toInt().coerceIn(0, 100) else null

    /** Count achievements equally across platforms, even when the provider weights them. */
    val percent: Int get() = when {
        completed -> 100
        total != null && total > 0 -> (earned.toLong() * 100 / total).toInt().coerceIn(0, 99)
        else -> (scorePercent ?: detail?.optInt("pct") ?: 0).coerceIn(0, 99)
    }
}

/** Equal content apart from the fetch time: what the db compares to skip a write. */
fun AchRow.sameAs(o: AchRow): Boolean =
    earned == o.earned && total == o.total && pointsEarned == o.pointsEarned && pointsTotal == o.pointsTotal && completed == o.completed &&
        lastUnlock == o.lastUnlock && status == o.status && (detail?.toString() ?: "") == (o.detail?.toString() ?: "")

/**
 * Collects what a source learned this run. The job stores [drainRows] only after the source's own commit worked (a failed run's rows are dropped,
 * as with artwork). Rows from a source that asked no extra request (Xbox: the title history it fetches anyway) come this way.
 */
class AchSink {
    private val rows = LinkedHashMap<Pair<String, String>, AchRow>()
    val size: Int get() = rows.size

    fun add(r: AchRow) { rows[r.source to r.sourceGameId] = r }
    fun drainRows(): List<AchRow> = rows.values.toList().also { rows.clear() }

    /**
     * The PlayStation hand-over: the access token and the titles list of a run that fetched from Sony (never stored, never logged), so the
     * trophy phase needs no second token request. Null on a run that skipped the Sony fetch.
     */
    @Volatile var psn: PsnHandoff? = null

    /** The Xbox hand-over (titles, xuid, requests left this hour) for the unlock-dates fetch; null when the Xbox run failed or had no xuid. */
    @Volatile var xbox: XboxHandoff? = null
}

class PsnHandoff(val access: String, val titles: List<io.github.robhannan.playtracker.core.sources.PsnTitle>, val now: Instant) {
    override fun toString() = "PsnHandoff(${titles.size} titles)"   // never the token
}

/**
 * Network budget of the achievements phase. It runs **before** artwork, and artwork then gets what is left under its own 0.9 MB run cap, so what
 * the phase takes is counted in the same job total (TrafficStats of the app's uid). [forRun] shrinks the byte limits by what the job already
 * received, so a PSN-titles run (about 0.5 to 0.75 MB for the sources) leaves the trophy phase little and a quiet run lets it use its full share.
 */
data class AchBudget(
    val runCapBytes: Long = 950_000,
    val steamRequests: Int = 10, val steamBytes: Long = 220_000, val steamMs: Long = 14_000,
    val psnRequests: Int = 12, val psnBytes: Long = 250_000, val psnMs: Long = 22_000,
    /** Stage 1 of story completion (per-achievement items, `ach_items`): its own caps on top of the above; the whole phase never passes [runCapBytes] together with the job. */
    val psnItemRequests: Int = 12, val psnItemBytes: Long = 250_000, val psnItemMs: Long = 18_000,
    val xboxItemRequests: Int = 8, val xboxItemBytes: Long = 300_000, val xboxItemMs: Long = 20_000,
) {
    /** Bytes the whole phase may still use after [rxSoFar] bytes received by the job. */
    fun left(rxSoFar: Long): Long = maxOf(0L, runCapBytes - maxOf(0L, rxSoFar))
}

/** One provider's limits for one run. [bytes] counts response bodies (decompressed, so an upper bound of what crossed the wire). */
class AchLimits(val maxRequests: Int, val maxBytes: Long, val maxMs: Long, private val clock: () -> Long) {
    private val started = clock()
    var requests = 0; private set
    var bytes = 0L; private set
    fun allows(): Boolean = requests < maxRequests && bytes < maxBytes && clock() - started < maxMs
    fun spent(responseBytes: Int) { requests++; bytes += responseBytes }
}

/** What an achievements run for one provider produced. [error] is a safe message (no keys, no URLs) or null; partial work is still returned. */
class AchOutcome(
    val rows: List<AchRow>, val state: JSONObject?, val requests: Int, val bytes: Long, val error: String? = null, val notes: List<String> = emptyList(),
    /** Steam only: the items of the games this run fetched (same answer as the summary, see [AchItem]). */
    val items: List<AchItem> = emptyList(),
)

object XboxAch {
    const val SOURCE = "xbox"

    /**
     * Rows from the title history the Xbox source fetches anyway (no extra request). Real fields, from 78 titles: `achievement` =
     * `{currentAchievements, totalAchievements, currentGamerscore, totalGamerscore, progressPercentage (= floor(gamerscore / total gamerscore)),
     * sourceVersion, baseGameCount, baseGameCompleted (0/1), isMythic}`. Quirk seen on 20 of 78 titles (the sourceVersion 2 ones): totalAchievements is 0 while
     * currentAchievements > 0, so the count total is unknown (null) and progress comes from gamerscore. Titles with neither achievements nor gamerscore
     * (12 of 78) give no row. baseGameCompleted is separate from full-list completion.
     */
    fun rows(titles: List<XboxTitle>, now: Instant): List<AchRow> = titles.mapNotNull { t -> t.ach?.let { row(t.id, it, now) } }

    fun row(titleId: String, a: XboxAchievement, now: Instant): AchRow? {
        if (a.current <= 0 && a.currentScore <= 0 && a.total <= 0 && a.totalScore <= 0) return null
        val total = a.total.takeIf { it > 0 && it >= a.current }
        val scoreTotal = a.totalScore.takeIf { it > 0 }
        val detail = JSONObject().put("pct", a.percent.coerceIn(0, 100)).put("base_done", if (a.baseCompleted) 1 else 0)
        return AchRow("xbox", titleId, a.current, total, a.currentScore.takeIf { scoreTotal != null || it > 0 }, scoreTotal, null, detail, now.iso())
    }
}

/** The `achievement` object of an OpenXBL title-history entry. */
data class XboxAchievement(val current: Int, val total: Int, val currentScore: Int, val totalScore: Int, val percent: Int, val baseCompleted: Boolean)
