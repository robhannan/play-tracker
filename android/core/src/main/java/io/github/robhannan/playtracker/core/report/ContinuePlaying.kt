// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.ach.StoryState
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** A list preference for the linked platform keys. Never affects play history or completion. */
data class ContinueChoice(val game: KeyRef, val drop: Boolean) {
    fun observation(at: Instant, id: String = UUID.randomUUID().toString()) =
        Observation("manual", Kind.DROP, at.iso(), null, null, null,
            JSONObject().put("game", GameKey.href(game)).put("drop", drop), "drop:$id")

    companion object {
        fun parseBody(body: String): ContinueChoice {
            val json = try { JSONObject(body) } catch (_: JSONException) { throw InvalidObservation("expected a JSON object") }
            return parse(json) ?: throw InvalidObservation("expected a game link and a drop flag")
        }

        private fun parse(json: JSONObject): ContinueChoice? {
            val game = GameKey.parsePath(json.opt("game") as? String ?: return null) ?: return null
            return ContinueChoice(game, json.opt("drop") as? Boolean ?: return null)
        }

        fun dropped(rows: List<Observation>): Set<KeyRef> {
            val result = mutableSetOf<KeyRef>()
            for (row in rows.sortedBy { it.observedAt }) {
                if (row.source != "manual" || row.kind != Kind.DROP) continue
                val choice = parse(row.payload) ?: continue
                if (choice.drop) result.add(choice.game) else result.remove(choice.game)
            }
            return result
        }
    }
}

object ContinuePlaying {
    data class Entry(val game: ReportGame, val last: LocalDate?, val moment: Instant?)

    /** Known play dates first. Only use collection times to break ties when no exact session is available. */
    fun ranked(data: ReportData, zone: ZoneId): List<Entry> = active(data, recent(data, zone))

    internal fun active(data: ReportData, recent: List<Entry>) = recent.filter { (game) ->
        game.keys.none { it.ref in data.droppedKeys } && !game.manualPerfect &&
            data.story[game.id]?.state != StoryState.FINISHED && !AchView.perfect(data.ach[game.id])
    }

    internal fun recent(data: ReportData, zone: ZoneId): List<Entry> {
        val dates = data.reportedLast.toMutableMap()
        val played = mutableSetOf<Int>()
        val sessions = mutableMapOf<Int, Instant>()
        val seen = mutableMapOf<Int, Instant>()
        fun record(id: Int, date: LocalDate) { dates.merge(id, date) { a, b -> maxOf(a, b) } }
        for (day in data.days) Fmt.parseDate(day.date)?.let { record(day.gameId, it) }
        for (total in data.totals) {
            if ((total.lifetimeMinutes ?: 0) > 0 || total.trackedMinutes > 0 || total.lifetimeAtLeast ||
                total.firstPlayed != null || total.unknown) played.add(total.gameId)
            total.lastPlayed?.let(Fmt::parseDate)?.let { record(total.gameId, it) }
        }
        for (session in data.sessions) {
            val id = session.gameId ?: continue
            val at = session.end?.let(Html::parseInstant) ?: Html.parseInstant(session.start) ?: continue
            sessions.merge(id, at) { a, b -> maxOf(a, b) }
            record(id, at.atZone(zone).toLocalDate())
        }
        for ((key, at) in data.seenAt) seen.merge(key.first, at) { a, b -> maxOf(a, b) }
        return data.games.mapNotNull { game ->
            val id = game.id
            val achievements = data.ach[id]
            val last = dates[id]
            if (last == null && id !in played && achievements.orEmpty().none { it.earned > 0 }) return@mapNotNull null
            val moment = sessions[id]?.takeIf { it.atZone(zone).toLocalDate() == last }
                ?: seen[id]?.takeIf { it.atZone(zone).toLocalDate() == last }
            Entry(game, last, moment)
        }.sortedWith(compareByDescending<Entry> { it.last }.thenByDescending { it.moment }.thenBy { it.game.name.lowercase() })
    }
}
