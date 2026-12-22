// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.derive

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import java.time.ZoneId

data class PlayDayRow(val gameId: Int, val platform: String, val date: String, val minutes: Int, val minutesKnown: Boolean, val basis: String)
/** [atLeast]: the minutes are a lower bound (an import such as the Switch's Play Activity); with null minutes it means "played, how long unknown". */
data class LifetimeRow(val gameId: Int, val platform: String, val minutes: Int?, val firstPlayed: String?, val asOf: String, val atLeast: Boolean = false)

/** A `sessions` row of basis `exact`: a closed session from a `session` observation (Mac agent, phone app), times as whole-second UTC ISO. */
data class SessionRow(val gameId: Int, val platform: String, val start: String, val end: String, val basis: String = EXACT) {
    companion object { const val EXACT = "exact" }
}

/**
 * Everything derive writes: the whole of the `games`, `game_aliases`, `play_days` and `lifetime_totals` tables, and the `exact` rows of
 * `sessions` (rows of other bases, WP8's `inferred` and `unknown_game`, are not derive's), in a fixed order.
 */
data class DeriveResult(
    val games: List<GameRow>,
    val aliases: List<AliasRow>,
    val playDays: List<PlayDayRow>,
    val lifetime: List<LifetimeRow>,
    val sessions: List<SessionRow> = emptyList(),
)

/** Observations in, derived rows out. Pure and deterministic: the same observations (in any order) give the same rows. */
object Derive {
    val KINDS = listOf(Kind.TOTAL, Kind.DAILY, Kind.SESSION, Kind.ALIAS, Kind.VISIBILITY)

    /** Keep the winning decision so the report can offer one restore button per hidden game. */
    fun hiddenGames(observations: List<Observation>): Map<GameKey, Observation> {
        val hidden = mutableMapOf<GameKey, Observation>()
        val decisions = observations.filter { it.kind == Kind.VISIBILITY && it.source == "manual" }
        for (o in decisions.sortedWith(compareBy({ it.observedAt }, { it.payload.toString() }))) {
            val hide = o.payload.opt("hidden") as? Boolean ?: continue
            val keys = o.payload.optJSONArray("keys") ?: continue
            for (i in 0 until keys.length()) {
                val k = keys.optJSONObject(i) ?: continue
                val key = GameKey(k.opt("source") as? String ?: continue, k.opt("source_game_id") as? String ?: continue)
                if (hide) hidden[key] = o else hidden.remove(key)
            }
        }
        return hidden
    }

    fun run(observations: List<Observation>, log: (String) -> Unit = {}, zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): DeriveResult {
        val hidden = hiddenGames(observations)
        val played = observations.filter {
            it.sourceGameId != null && (it.kind == Kind.TOTAL || it.kind == Kind.DAILY || it.kind == Kind.SESSION) &&
                (hidden.isEmpty() || GameKey(it.source, it.sourceGameId) !in hidden)
        }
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
        val importDays = HashMap<Int, MutableList<ImportDay>>()
        val rows = ArrayList<PlayDayRow>()
        for ((k, a) in acc) {
            if (a.basis == Basis.IMPORT) { if (a.known) importDays.getOrPut(k.first) { ArrayList() }.add(ImportDay(k.third, a.minutes)) }
            else rows.add(PlayDayRow(k.first, k.second, k.third, a.minutes, a.known, a.basis.wire))
        }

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
        val lifetime = ArrayList(life.map { (k, x) -> LifetimeRow(k.first, k.second, x.minutes, x.firstPlayed, x.asOf, x.atLeast) })

        // Dated imports: approximate days inside the game's time before tracking, never above its PlayStation lifetime (see ImportDays).
        if (importDays.isNotEmpty()) {
            val clock = Clock(zone)
            val psn = HashMap<Int, MutableList<PsnLifetime>>()
            for (l in totals.lifetime) if (l.key.source == "psn") {
                val at = Clock.parse(l.asOf)
                psn.getOrPut(gameId(l.key)) { ArrayList() }.add(PsnLifetime(l.key.platform, l.minutes, if (at == Long.MIN_VALUE) null else clock.date(at), Clock.parse(l.firstPlayed).takeIf { it != Long.MIN_VALUE }?.let { clock.date(it) }))
            }
            for ((game, list) in importDays) {
                for (r in ImportDays.reconcile(list, psn[game].orEmpty(), log)) {
                    for (d in r.days) rows.add(PlayDayRow(game, r.platform, d.date, d.minutes, true, Basis.IMPORT.wire))
                    val sum = r.lifetimeMinutes ?: continue
                    val i = lifetime.indexOfFirst { it.gameId == game && it.platform == r.platform }
                    val first = r.days.minOf { it.date } + "T00:00:00Z"
                    if (i < 0) lifetime.add(LifetimeRow(game, r.platform, sum, first, r.days.maxOf { it.date } + "T12:00:00Z", false))
                    else if (lifetime[i].minutes == null) lifetime[i] = lifetime[i].copy(minutes = sum, firstPlayed = lifetime[i].firstPlayed ?: first, atLeast = false)
                }
            }
        }
        lifetime.sortWith(compareBy({ it.gameId }, { it.platform }))
        val playDays = rows.sortedWith(compareBy({ it.gameId }, { it.platform }, { it.date }))
        // Exact sessions, one row each: the open-then-closed pairs are already one (Totals), open and backwards ones are already gone.
        // Two keys of one game reporting the very same session would list it twice, so identical rows are kept once.
        val sessions = totals.sessions.mapTo(HashSet()) { SessionRow(gameId(it.key), it.key.platform, it.start, it.end) }
            .sortedWith(compareBy({ it.gameId }, { it.platform }, { it.start }, { it.end }))
        return DeriveResult(res.games, res.aliases, playDays, lifetime, sessions)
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
