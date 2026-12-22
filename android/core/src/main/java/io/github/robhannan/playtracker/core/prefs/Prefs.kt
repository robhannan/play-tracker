// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.prefs

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.KeyRef
import io.github.robhannan.playtracker.core.report.PlayedPlatforms
import io.github.robhannan.playtracker.core.report.PlatformIcons
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** A per-game choice of the person's own: a rating, favourite, bookmark or platform correction. */
enum class Pref(val wire: String, val max: Int? = null) {
    RATING("rating", 5), FAVOURITE("favourite", 1), BOOKMARK("bookmark", 1), PLATFORM("platform");
    companion object { fun parse(s: String?): Pref? = entries.firstOrNull { it.wire == s } }
}

/** One manual preference observation. A platform decision replaces the entire set for one tracked entry. */
data class PrefDecision(
    val game: KeyRef, val pref: Pref, val value: Int,
    val trackedPlatform: String? = null, val platforms: Set<Int> = emptySet(),
) {
    constructor(game: KeyRef, trackedPlatform: String, platforms: Set<Int>) :
        this(game, Pref.PLATFORM, 0, trackedPlatform, platforms)

    fun payload(): JSONObject = JSONObject()
        .put("game", JSONObject().put("source", game.source).put("source_game_id", game.sourceGameId))
        .put("pref", pref.wire).put("value", if (pref == Pref.PLATFORM) JSONArray(platforms) else value).put("trackedPlatform", trackedPlatform)
}

/** A stored decision with its row id and time. */
class StoredPref(val id: Long, val observedAt: String, val decision: PrefDecision)

/** [set] includes cleared scalar preferences. Platform overrides contain only active corrections. */
data class GamePrefs(
    val rating: Int = 0, val favourite: Boolean = false, val bookmark: Boolean = false,
    val set: Set<Pref> = emptySet(),
    val platformOverrides: Map<String, Set<Int>> = emptyMap(),
) {
    fun isSelected(p: Pref, value: Int): Boolean = when (p) {
        Pref.RATING -> rating >= value
        Pref.FAVOURITE -> favourite
        Pref.BOOKMARK -> bookmark
        Pref.PLATFORM -> platformOverrides.values.any { value in it }
    }
}

object Prefs {
    private const val MAX_PART = 256

    /** A stored payload; null when it is not a valid decision. */
    fun parse(o: JSONObject): PrefDecision? = try { parseStrict(o) } catch (e: InvalidObservation) { null }

    private fun parseStrict(o: JSONObject): PrefDecision {
        val k = o.optJSONObject("game") ?: throw InvalidObservation("game is missing")
        val s = k.optString("source").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: throw InvalidObservation("game is missing")
        val g = k.optString("source_game_id").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: throw InvalidObservation("game is missing")
        val pref = Pref.parse(o.optString("pref")) ?: throw InvalidObservation("unknown preference")
        fun integer(raw: Any?): Int {
            val number = raw as? Number ?: throw InvalidObservation("value must be a number")
            val value = number.toInt()
            if (number.toDouble() != value.toDouble()) throw InvalidObservation("value is out of range")
            return value
        }
        val raw = o.opt("value")
        if (pref == Pref.PLATFORM) {
            val platform = o.optString("trackedPlatform")
            if (platform !in PlatformIcons.IDS) throw InvalidObservation("unknown tracked platform")
            val ids = if (raw is JSONArray) {
                if (raw.length() > PlayedPlatforms.ids.size) throw InvalidObservation("too many platforms")
                (0 until raw.length()).mapTo(linkedSetOf()) { integer(raw.opt(it)) }
            } else {
                // Older clients and backups used one ID, with zero for Automatic.
                setOf(integer(raw)) - 0
            }
            if (!PlayedPlatforms.ids.containsAll(ids)) throw InvalidObservation("unknown platform choice")
            return PrefDecision(KeyRef(s, g), platform, ids)
        }
        val value = integer(raw)
        if (value !in 0..requireNotNull(pref.max)) throw InvalidObservation("value is out of range")
        return PrefDecision(KeyRef(s, g), pref, value)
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
        val platforms = mutableMapOf<String, Set<Int>>()
        for (s in decisions.sortedWith(compareBy({ it.observedAt }, { it.id }))) {
            val d = s.decision
            if (d.pref == Pref.PLATFORM) {
                val key = requireNotNull(d.trackedPlatform)
                if (d.platforms.isEmpty()) platforms.remove(key) else platforms[key] = d.platforms
            } else last[d.pref] = d.value
        }
        return GamePrefs(last[Pref.RATING] ?: 0, (last[Pref.FAVOURITE] ?: 0) > 0, (last[Pref.BOOKMARK] ?: 0) > 0, last.keys.toSet(), platforms)
    }
}
