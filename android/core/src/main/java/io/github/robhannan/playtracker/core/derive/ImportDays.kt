// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.derive

/** One game-day from a dated import (`import:psn-gdpr`), before it is reconciled with the game's own PlayStation lifetime. */
data class ImportDay(val date: String, val minutes: Int)

/**
 * A game's PlayStation lifetime on one platform: [minutes] null when PSN didn't say, [asOfDate] the local date of its first snapshot (null if
 * unparseable), [firstPlayed] the local date of PSN's `firstPlayedDateTime` for the title (earliest over the platform's titles; null if PSN gave none).
 */
data class PsnLifetime(val platform: String, val minutes: Int?, val asOfDate: String?, val firstPlayed: String? = null)

/** The days reconciled onto one [platform]; [lifetimeMinutes] non-null only when there was nothing to check against and the days' sum becomes the lifetime. */
class ImportReconciled(val platform: String, val days: List<ImportDay>, val lifetimeMinutes: Int?)

/**
 * Dated import days (Sony's GDPR "Gameplay Online" sheet: one game, one day, seconds played) are an *approximate, dated slice of the time
 * before tracking*, never extra time on top of it. The report therefore keeps them out of "tracked" (basis `import`) and this makes sure they
 * can't claim more than the game's own PlayStation lifetime:
 *  - a day counts at most [MAX_DAY_MINUTES] (24 h);
 *  - days on or after the date PSN's own first snapshot was taken are dropped (PSN's delta days cover that time);
 *  - platform: a game PSN lists on one platform keeps it; a game listed on both PS4 and PS5 splits by date: days on or after the PS5 title's
 *    first-played date are PS5, earlier ones PS4 (the PS5 launch, [PS5_LAUNCH], when PSN gave no PS5 first-played date); a game PSN doesn't list
 *    is PS4 when every day is before the PS5 launch, else PS5;
 *  - each platform's days are capped by that platform's own lifetime: when they sum to more, every day is scaled down by the same factor
 *    (floors, then the leftover minutes go one each to the days with the largest remainders, so the sum is exactly the lifetime; a day that
 *    scales to nothing goes);
 *  - a platform PSN gave no minutes for (the other one has them) is capped by the combined lifetime less what the other platform's days kept,
 *    so the two never claim more than PSN's total between them;
 *  - with no PlayStation lifetime minutes at all, the days are kept and their sum becomes the lifetime ([ImportReconciled.lifetimeMinutes] non-null).
 */
object ImportDays {
    const val MAX_DAY_MINUTES = 24 * 60
    const val PS5_LAUNCH = "2020-11-12"

    fun reconcile(days: List<ImportDay>, psn: List<PsnLifetime>, log: (String) -> Unit = {}): List<ImportReconciled> {
        if (days.isEmpty()) return emptyList()
        val cutoff = psn.mapNotNull { it.asOfDate }.minOrNull()
        var kept = days.filter { it.minutes > 0 }.map { ImportDay(it.date, minOf(it.minutes, MAX_DAY_MINUTES)) }
        if (cutoff != null) {
            val before = kept.size
            kept = kept.filter { it.date < cutoff }
            if (kept.size < before) log("import days on or after the PSN baseline ignored: ${before - kept.size}")
        }
        if (kept.isEmpty()) return emptyList()
        // minutes per listed platform: null = listed without minutes; a platform's several titles add up
        val listed = LinkedHashMap<String, Int?>()
        for (l in psn) listed[l.platform] = if (l.minutes == null) listed[l.platform] else (listed[l.platform] ?: 0) + l.minutes
        for (l in psn) listed.putIfAbsent(l.platform, null)
        val byPlatform = LinkedHashMap<String, List<ImportDay>>()
        if ("ps4" in listed && "ps5" in listed) {
            val switch = psn.filter { it.platform == "ps5" }.mapNotNull { it.firstPlayed }.minOrNull() ?: PS5_LAUNCH
            byPlatform["ps4"] = kept.filter { it.date < switch }
            byPlatform["ps5"] = kept.filter { it.date >= switch }
        } else {
            val only = listed.keys.firstOrNull() ?: if (kept.any { it.date >= PS5_LAUNCH }) "ps5" else "ps4"
            byPlatform[only] = kept
        }
        val known = listed.values.filterNotNull()
        val combined = known.sum().toLong()
        val out = ArrayList<ImportReconciled>()
        val used = HashMap<String, Long>()
        // platforms with their own lifetime first, so the ones without can be capped by what is left of the combined figure
        for (p in byPlatform.keys.sortedBy { listed[it] == null }) {
            val ds = byPlatform.getValue(p)
            if (ds.isEmpty()) continue
            val own = listed[p]
            val budget = when {
                own != null -> own.toLong()
                known.isEmpty() -> null
                else -> maxOf(0L, combined - used.values.sum())
            }
            if (budget == null) { out.add(ImportReconciled(p, ds, ds.sumOf { it.minutes })); continue }
            val scaled = scale(ds, budget, p, log)
            used[p] = scaled.sumOf { it.minutes.toLong() }
            if (scaled.isNotEmpty()) out.add(ImportReconciled(p, scaled, null))
        }
        return out.sortedBy { it.platform }
    }

    private fun scale(kept: List<ImportDay>, budget: Long, platform: String, log: (String) -> Unit): List<ImportDay> {
        val sum = kept.sumOf { it.minutes.toLong() }
        if (sum <= budget) return kept
        log("import days scaled down to the PSN $platform lifetime: $sum -> $budget min")
        val floors = kept.map { it.minutes * budget / sum }
        var left = (budget - floors.sum()).toInt()
        val order = kept.indices.sortedWith(compareByDescending<Int> { kept[it].minutes * budget % sum }.thenBy { kept[it].date })
        val extra = IntArray(kept.size).also { for (i in order) if (left > 0) { it[i] = 1; left-- } }
        return kept.indices.map { ImportDay(kept[it].date, (floors[it] + extra[it]).toInt()) }.filter { it.minutes > 0 }
    }
}
