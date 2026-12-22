// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

enum class StoryAction(val wire: String) {
    /** "This achievement is the story one." Needs [StoryOverride.ach]; [StoryOverride.also] adds other endings (earning any of them finishes the game). */
    STORY_ACH("story_ach"),
    /** "This game has no story." */
    NO_STORY("no_story"),
    /** "Finished by hand", on [StoryOverride.date] (`YYYY-MM-DD`, or null for "date unknown"). */
    FINISHED("finished"),
    /** "Not finished": the story exists but was not completed, whatever the achievements say. */
    NOT_FINISHED("not_finished"),
    /** A separate game-wide trophy. Neither action replaces the story decision. */
    DLC("dlc"),
    PERFECT("perfect"),
    RESET_PERFECT("reset_perfect"),
    /** Forget every earlier story decision about this game: the rules apply again (the undo). */
    RESET("reset");
    val isTrophy: Boolean get() = this == PERFECT || this == RESET_PERFECT
    companion object { fun parse(s: String?): StoryAction? = entries.firstOrNull { it.wire == s } }
}

data class AchRef(val source: String, val sourceGameId: String, val achId: String)

/** One entry per required ending, in the same order as ach + also. A platinum can prove
 * completion without establishing when the player finished the campaign. */
data class Campaign(val name: String, val proofOnly: Boolean = false, val alternate: AchRef? = null)

/**
 * A person's decision about one game's story completion (stage 1: data model only, no screen). Stored like the artwork choices: an observation of kind `story`
 * (source `manual`, no source_game_id, dedupe key `story:<uuid>`), so a backup holds it and a restore brings it back; derive never reads kind `story`. The
 * game is named by one of its keys (any key of the merged game); the latest decision (by `observed_at`, then id) among those that name a key of the game wins.
 *
 * Payload: `{"game": {"source","source_game_id"}, "action": "story_ach"|"no_story"|"finished"|"not_finished"|"reset"|"perfect"|"reset_perfect", "ach"?: {"source","source_game_id","ach_id"},
 * "also"?: [{"source","source_game_id","ach_id"}, …], "need"?: "all", "date"?: "YYYY-MM-DD"}` ("also": the other endings of an "any of" pick, story_ach only, at most
 * [StoryOverrides.MAX_ALSO]; with "need": "all" every one of them must be earned instead, as for a collection of several games).
 */
data class StoryOverride(val game: KeyRef, val action: StoryAction, val ach: AchRef? = null, val date: String? = null, val also: List<AchRef> = emptyList(), val needAll: Boolean = false,
    val campaigns: List<Campaign> = emptyList(),
    val dlc: DlcChoice? = null,
) {
    fun payload(): JSONObject = JSONObject().put("game", game.toJson()).put("action", action.wire).also { o ->
        dlc?.let { o.put("dlc", it.name).put("mode", it.mode.wire) }
        ach?.let { o.put("ach", it.toJson()) }
        if (also.isNotEmpty()) o.put("also", org.json.JSONArray().also { a -> also.forEach { a.put(it.toJson()) } })
        if (needAll && also.isNotEmpty()) o.put("need", "all")
        if (campaigns.isNotEmpty()) o.put("campaigns", org.json.JSONArray().also { a ->
            for (campaign in campaigns) {
                val entry = JSONObject().put("name", campaign.name)
                if (campaign.proofOnly) entry.put("proof_only", true)
                campaign.alternate?.let { entry.put("alternate", it.toJson()) }
                a.put(entry)
            }
        })
        date?.let { o.put("date", it) }
    }
}

private fun AchRef.toJson(): JSONObject = JSONObject().put("source", source).put("source_game_id", sourceGameId).put("ach_id", achId)

/** A stored decision with its row id and time (the same shape as the art pins). */
class StoredStoryOverride(val id: Long, val observedAt: String, val override: StoryOverride)

object StoryOverrides {
    private const val MAX_PART = 256
    const val MAX_ALSO = 8
    private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")

    fun parse(payload: JSONObject): StoryOverride? {
        val action = StoryAction.parse(payload.optString("action", "")) ?: return null
        val k = payload.optJSONObject("game") ?: return null
        val s = k.optString("source").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        val g = k.optString("source_game_id").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        fun ref(a: JSONObject): AchRef? {
            val as_ = a.optString("source"); val ag = a.optString("source_game_id"); val ai = a.optString("ach_id")
            return if (as_.isEmpty() || ag.isEmpty() || ai.isEmpty() || ai.length > MAX_PART) null else AchRef(as_, ag, ai)
        }
        val ach = payload.optJSONObject("ach")?.let(::ref)
        val also = payload.optJSONArray("also")?.let { a -> List(minOf(a.length(), MAX_ALSO)) { a.optJSONObject(it)?.let(::ref) }.filterNotNull() }.orEmpty()
        if (action == StoryAction.STORY_ACH && ach == null) return null
        val date = payload.optString("date", "").takeIf { it.isNotEmpty() }
        if (date != null && (!DATE.matches(date) || runCatching { java.time.LocalDate.parse(date) }.isFailure)) return null
        if (action == StoryAction.DLC) {
            val name = (payload.opt("dlc") as? String)?.trim() ?: return null
            val mode = DlcMode.entries.firstOrNull { it.wire == payload.optString("mode") } ?: return null
            if (name.length !in 1..120 || name.none { it.isLetterOrDigit() } || payload.has("campaigns")) return null
            if (mode != DlcMode.FINISHED && date != null) return null
            if (mode == DlcMode.TRACK) {
                if (ach == null || (payload.has("also") && payload.optJSONArray("also")?.length() != also.size)) return null
                if ((listOf(ach) + also).distinct().size != 1 + also.size) return null
                if (payload.has("need") && (payload.optString("need") != "all" || also.isEmpty())) return null
            } else if (payload.has("ach") || payload.has("also") || payload.has("need")) return null
            return StoryOverride(KeyRef(s, g), action, ach, date, also, payload.has("need"), dlc = DlcChoice(name, mode))
        }
        val pick = action == StoryAction.STORY_ACH
        val more = if (pick) also.filter { it != ach }.distinct() else emptyList()
        val needAll = more.isNotEmpty() && payload.optString("need") == "all"
        val campaigns = mutableListOf<Campaign>()
        if (payload.has("campaigns")) {
            val entries = payload.optJSONArray("campaigns") ?: return null
            if (!needAll || entries.length() != more.size + 1 || payload.optJSONArray("also")?.length() != more.size) return null
            val used = (listOfNotNull(ach) + more).toMutableSet()
            for (index in 0 until entries.length()) {
                val entry = entries.optJSONObject(index) ?: return null
                val name = (entry.opt("name") as? String)?.trim() ?: return null
                if (name.isBlank() || name.length > 120 || campaigns.any { it.name.equals(name, true) }) return null
                val alt = if (entry.has("alternate")) entry.optJSONObject("alternate")?.let(::ref) ?: return null else null
                if (alt != null && !used.add(alt)) return null
                campaigns.add(Campaign(name, entry.optBoolean("proof_only"), alt))
            }
        }
        return StoryOverride(KeyRef(s, g), action, if (pick) ach else null, if (action == StoryAction.FINISHED) date else null, more, needAll, campaigns)
    }

    /** One observation, stamped [at] (a time after every stored `story` row, so the latest in time is the latest decision). */
    fun toObservation(o: StoryOverride, at: Instant, newId: () -> String = { UUID.randomUUID().toString() }): Observation =
        Observation("manual", Kind.STORY, at.iso(), null, null, null, o.payload(), "story:${newId()}")

    private val order = compareBy<StoredStoryOverride>({ it.observedAt }, { it.id })

    /** Resolve the two independent decisions across all aliases, including after a merge or split. */
    fun manualPerfect(all: List<StoredStoryOverride>, keys: Set<KeyRef>): Boolean =
        all.asSequence().filter { it.override.action.isTrophy && it.override.game in keys }
            .maxWithOrNull(order)?.override?.action == StoryAction.PERFECT

    /** The stored story decision (a reset included) that applies to a game with these [keys]: the latest among those that name one of them, or null. */
    fun latestStoredFor(all: List<StoredStoryOverride>, keys: Set<KeyRef>): StoredStoryOverride? =
        all.filter { !it.override.action.isTrophy && it.override.dlc == null && it.override.game in keys }.maxWithOrNull(order)

    /**
     * The endings picked by hand on [keys] other than the one [latest] names: each key's own latest story decision, when that is a plain pick (not a
     * collection). Before a merge each edition had its own pick; after it only the latest applies, so these let the classifier keep an earlier pick of the
     * same ending on another edition ([StoryGame.otherPicks]).
     */
    fun otherKeyPicks(all: List<StoredStoryOverride>, keys: Set<KeyRef>, latest: StoryOverride?): List<AchRef> {
        if (latest?.action != StoryAction.STORY_ACH || latest.needAll || latest.campaigns.isNotEmpty()) return emptyList()
        return all.filter { !it.override.action.isTrophy && it.override.dlc == null && it.override.game in keys && it.override.game != latest.game }
            .groupBy { it.override.game }.values.mapNotNull { it.maxWithOrNull(order)?.override }
            .filter { it.action == StoryAction.STORY_ACH && !it.needAll && it.campaigns.isEmpty() }
            .flatMap { listOfNotNull(it.ach) + it.also }
    }

    /** The decision that applies to a game with these [keys]: the latest among the stored ones that name one of them. Null when none (or when it is a reset). */
    fun latestFor(all: List<StoredStoryOverride>, keys: Set<KeyRef>): StoryOverride? =
        latestStoredFor(all, keys)?.override?.takeIf { it.action != StoryAction.RESET }

    /**
     * The body of `POST /v1/story`: the same JSON as a stored `story` payload, validated by [parse]. Throws [InvalidObservation] (a 400 with the message) for
     * anything else. Whether the keys belong to a real game is checked by the caller, which has the database.
     */
    fun parseBody(text: String): StoryOverride {
        val o = try { JSONObject(text.trim()) } catch (e: org.json.JSONException) { throw InvalidObservation("body is not JSON") }
        return parse(o) ?: throw InvalidObservation("not a valid story decision")
    }
}
