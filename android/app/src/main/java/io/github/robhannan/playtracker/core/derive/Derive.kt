package io.github.robhannan.playtracker.core.derive

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import java.time.ZoneId

data class PlayDayRow(val gameId: Int, val platform: String, val date: String, val minutes: Int, val minutesKnown: Boolean, val basis: String)
/** [atLeast]: the minutes are a lower bound (an import such as the Switch's Play Activity); with null minutes it means "played, how long unknown". */
data class LifetimeRow(val gameId: Int, val platform: String, val minutes: Int?, val firstPlayed: String?, val asOf: String, val atLeast: Boolean = false)

/** Everything derive writes: the whole of the `games`, `game_aliases`, `play_days` and `lifetime_totals` tables, in a fixed order. */
data class DeriveResult(
    val games: List<GameRow>,
    val aliases: List<AliasRow>,
    val playDays: List<PlayDayRow>,
    val lifetime: List<LifetimeRow>,
)

/** Observations in, derived rows out. Pure and deterministic: the same observations (in any order) give the same rows. */
object Derive {
    val KINDS = listOf(Kind.TOTAL, Kind.DAILY, Kind.SESSION, Kind.ALIAS)

    fun run(observations: List<Observation>, log: (String) -> Unit = {}, zone: ZoneId = Totals.LONDON): DeriveResult {
        val played = observations.filter { it.sourceGameId != null && (it.kind == Kind.TOTAL || it.kind == Kind.DAILY || it.kind == Kind.SESSION) }
        val res = Games.resolve(gameInfos(played), observations.filter { it.kind == Kind.ALIAS }, log)
        val totals = Totals.compute(played, log, zone)
        fun gameId(k: SeriesKey) = res.gameOf[GameKey(k.source, k.sourceGameId)]!!

        // One row per (game, platform, date): the highest basis present wins, and its entries add up (two PSN titleIds of one game, two sessions).
        class Acc(var basis: Basis, var minutes: Int, var known: Boolean)
        val acc = HashMap<Triple<Int, String, String>, Acc>()
        for (d in totals.days) {
            val k = Triple(gameId(d.key), d.key.platform, d.date)
            val a = acc[k]
            if (a == null) acc[k] = Acc(d.basis, d.minutes, d.known)
            else if (d.basis > a.basis) { a.basis = d.basis; a.minutes = d.minutes; a.known = d.known }
            else if (d.basis == a.basis) { a.minutes += d.minutes; a.known = a.known || d.known }
        }
        val playDays = acc.map { (k, a) -> PlayDayRow(k.first, k.second, k.third, a.minutes, a.known, a.basis.wire) }
            .sortedWith(compareBy({ it.gameId }, { it.platform }, { it.date }))

        // A game's lifetime on a platform: the first totals of every series of it, added (None if no series said).
        class Life(var minutes: Int?, var firstPlayed: String?, var asOf: String, var atLeast: Boolean)
        val life = HashMap<Pair<Int, String>, Life>()
        for (l in totals.lifetime) {
            val k = gameId(l.key) to l.key.platform
            val x = life[k]
            if (x == null) life[k] = Life(l.minutes, l.firstPlayed, l.asOf, l.atLeast)
            else {
                if (l.minutes != null) x.minutes = (x.minutes ?: 0) + l.minutes
                if (l.firstPlayed != null && (x.firstPlayed == null || l.firstPlayed < x.firstPlayed!!)) x.firstPlayed = l.firstPlayed
                if (l.asOf < x.asOf) x.asOf = l.asOf
                if (l.atLeast) x.atLeast = true
            }
        }
        val lifetime = life.map { (k, x) -> LifetimeRow(k.first, k.second, x.minutes, x.firstPlayed, x.asOf, x.atLeast) }
            .sortedWith(compareBy({ it.gameId }, { it.platform }))
        return DeriveResult(res.games, res.aliases, playDays, lifetime)
    }

    /** One [GameInfo] per (source, source_game_id): the latest non-blank title, the earliest observation, the latest `concept_id`. */
    private fun gameInfos(played: List<Observation>): List<GameInfo> {
        class B(var name: String?, var nameAt: String, var firstSeen: String, var group: String?, var groupAt: String)
        val m = HashMap<GameKey, B>()
        for (o in played) {
            val k = GameKey(o.source, o.sourceGameId!!)
            val b = m.getOrPut(k) { B(null, "", o.observedAt, null, "") }
            if (o.observedAt < b.firstSeen) b.firstSeen = o.observedAt
            val t = o.title?.trim()
            if (!t.isNullOrEmpty() && o.observedAt >= b.nameAt) { b.name = t; b.nameAt = o.observedAt }
            val c = o.payload.opt("concept_id")
            if (o.kind == Kind.TOTAL && c is Number && o.observedAt >= b.groupAt) { b.group = "${o.source}:concept:${c.toLong()}"; b.groupAt = o.observedAt }
        }
        return m.map { (k, b) -> GameInfo(k, b.name, b.firstSeen, b.group) }
    }
}
