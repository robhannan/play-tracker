package io.github.robhannan.playtracker.core.derive

/** One game-day from a dated import (`import:psn-gdpr`), before it is reconciled with the game's own PlayStation lifetime. */
data class ImportDay(val date: String, val minutes: Int)

/** A game's PlayStation lifetime on one platform: [minutes] null when PSN didn't say, [asOfDate] the local date of its first snapshot (null if unparseable). */
data class PsnLifetime(val platform: String, val minutes: Int?, val asOfDate: String?)

class ImportReconciled(val platform: String, val days: List<ImportDay>, val lifetimeMinutes: Int?)

/**
 * Dated import days (Sony's GDPR "Gameplay Online" sheet: one game, one day, seconds played) are an *approximate, dated slice of the time
 * before tracking*, never extra time on top of it. The report therefore keeps them out of "tracked" (basis `import`) and this makes sure they
 * can't claim more than the game's own PlayStation lifetime:
 *  - a day counts at most [MAX_DAY_MINUTES] (24 h);
 *  - days on or after the date PSN's own first snapshot was taken are dropped (PSN's delta days cover that time);
 *  - when what is left sums to more than the PlayStation lifetime (summed over the game's PS4 and PS5 ids), every day is scaled down by the
 *    same factor (floors, then the leftover minutes go one each to the days with the largest remainders, so the sum is exactly the lifetime;
 *    a day that scales to nothing goes);
 *  - with no PlayStation lifetime minutes to check against, the days are kept and their sum becomes the lifetime ([lifetimeMinutes] non-null).
 * The platform is the game's PlayStation platform with the most lifetime (PS5 on a tie), else PS4 when every day is before the PS5's launch, else PS5.
 */
object ImportDays {
    const val MAX_DAY_MINUTES = 24 * 60
    const val PS5_LAUNCH = "2020-11-12"

    fun reconcile(days: List<ImportDay>, psn: List<PsnLifetime>, log: (String) -> Unit = {}): ImportReconciled? {
        if (days.isEmpty()) return null
        val platform = psn.sortedWith(compareByDescending<PsnLifetime> { it.minutes ?: 0 }.thenByDescending { it.platform }).firstOrNull()?.platform
            ?: if (days.any { it.date >= PS5_LAUNCH }) "ps5" else "ps4"
        val cutoff = psn.mapNotNull { it.asOfDate }.minOrNull()
        var kept = days.filter { it.minutes > 0 }.map { ImportDay(it.date, minOf(it.minutes, MAX_DAY_MINUTES)) }
        if (cutoff != null) {
            val before = kept.size
            kept = kept.filter { it.date < cutoff }
            if (kept.size < before) log("import days on or after the PSN baseline ignored: ${before - kept.size}")
        }
        val budgets = psn.mapNotNull { it.minutes }
        if (budgets.isEmpty()) {
            val sum = kept.sumOf { it.minutes }
            return ImportReconciled(platform, kept, if (kept.isEmpty()) null else sum)
        }
        val budget = budgets.sum().toLong()
        val sum = kept.sumOf { it.minutes.toLong() }
        if (sum > budget) {
            log("import days scaled down to the PSN lifetime: $sum -> $budget min")
            val floors = kept.map { it.minutes * budget / sum }
            var left = (budget - floors.sum()).toInt()
            val order = kept.indices.sortedWith(compareByDescending<Int> { kept[it].minutes * budget % sum }.thenBy { kept[it].date })
            val extra = IntArray(kept.size).also { for (i in order) if (left > 0) { it[i] = 1; left-- } }
            kept = kept.indices.map { ImportDay(kept[it].date, (floors[it] + extra[it]).toInt()) }.filter { it.minutes > 0 }
        }
        return ImportReconciled(platform, kept, null)
    }
}
