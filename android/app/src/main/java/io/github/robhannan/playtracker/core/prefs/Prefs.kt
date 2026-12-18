package io.github.robhannan.playtracker.core.prefs

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** A per-game choice of the person's own: a rating out of 5, a favourite, a bookmark. */
enum class Pref(val wire: String, val max: Int) {
    RATING("rating", 5), FAVOURITE("favourite", 1), BOOKMARK("bookmark", 1);
    companion object { fun parse(s: String?): Pref? = entries.firstOrNull { it.wire == s } }
}

/**
 * The person sets [pref] of the game named by [game] (any of its keys) to [value]: 0 clears it, else 1 to [Pref.max]. Stored as an observation of kind
 * `pref` (source `manual`, dedupe key `pref:<uuid>`), so a backup holds it and a restore brings it back; derive never reads it.
 */
data class PrefDecision(val game: KeyRef, val pref: Pref, val value: Int) {
    fun payload(): JSONObject = JSONObject()
        .put("game", JSONObject().put("source", game.source).put("source_game_id", game.sourceGameId))
        .put("pref", pref.wire).put("value", value)
}

/** A stored decision with its row id and time. */
class StoredPref(val id: Long, val observedAt: String, val decision: PrefDecision)

/** A game's current choices; 0 is unset. [set] holds the prefs that have ever been decided (cleared ones included), so the page can tell "never set" from "cleared". */
data class GamePrefs(val rating: Int = 0, val favourite: Boolean = false, val bookmark: Boolean = false, val set: Set<Pref> = emptySet()) {
    fun value(p: Pref): Int = when (p) { Pref.RATING -> rating; Pref.FAVOURITE -> if (favourite) 1 else 0; Pref.BOOKMARK -> if (bookmark) 1 else 0 }
}

object Prefs {
    private const val MAX_PART = 256

    /** A stored payload; null when it is not a valid decision. */
    fun parse(o: JSONObject): PrefDecision? = try { parseStrict(o) } catch (e: InvalidObservation) { null }

    private fun parseStrict(o: JSONObject): PrefDecision {
        val k = o.optJSONObject("game") ?: throw InvalidObservation("game is missing")
        val s = k.optString("source").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: throw InvalidObservation("game is missing")
        val g = k.optString("source_game_id").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: throw InvalidObservation("game is missing")
        val pref = Pref.parse(o.optString("pref")) ?: throw InvalidObservation("pref must be rating, favourite or bookmark")
        val v = o.opt("value") as? Number ?: throw InvalidObservation("value must be a number")
        if (v.toDouble() % 1.0 != 0.0 || v.toLong() < 0 || v.toLong() > pref.max) throw InvalidObservation("value is out of range")
        return PrefDecision(KeyRef(s, g), pref, v.toInt())
    }

    /** The body of `POST /v1/prefs`: one decision. Throws [InvalidObservation] (a 400). */
    fun parseBody(text: String): PrefDecision {
        val o = try { JSONObject(text.trim()) } catch (e: org.json.JSONException) { throw InvalidObservation("body is not JSON") }
        return parseStrict(o)
    }

    fun toObservation(d: PrefDecision, at: Instant, newId: () -> String = { UUID.randomUUID().toString() }): Observation =
        Observation("manual", Kind.PREF, at.iso(), null, null, null, d.payload(), "pref:${newId()}")

    /**
     * One game's choices from the decisions that name its keys (any order; replayed by time, then id): the latest value of each pref wins, so after a merge
     * the most recent choice on either game stands, and after a split each part keeps the decisions made on its own keys.
     */
    fun current(decisions: List<StoredPref>): GamePrefs {
        val last = HashMap<Pref, Int>()
        for (s in decisions.sortedWith(compareBy({ it.observedAt }, { it.id }))) last[s.decision.pref] = s.decision.value
        return GamePrefs(last[Pref.RATING] ?: 0, (last[Pref.FAVOURITE] ?: 0) > 0, (last[Pref.BOOKMARK] ?: 0) > 0, last.keys.toSet())
    }
}
