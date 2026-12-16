package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

enum class StoryAction(val wire: String) {
    /** "This achievement is the story one." Needs [StoryOverride.ach]. */
    STORY_ACH("story_ach"),
    /** "This game has no story." */
    NO_STORY("no_story"),
    /** "Finished by hand", on [StoryOverride.date] (`YYYY-MM-DD`, or null for "date unknown"). */
    FINISHED("finished"),
    /** "Not finished": the story exists but was not completed, whatever the achievements say. */
    NOT_FINISHED("not_finished"),
    /** Forget every earlier decision about this game: the rules apply again (the undo). */
    RESET("reset");
    companion object { fun parse(s: String?): StoryAction? = entries.firstOrNull { it.wire == s } }
}

data class AchRef(val source: String, val sourceGameId: String, val achId: String)

/**
 * A person's decision about one game's story completion (stage 1: data model only, no screen). Stored like the artwork choices: an observation of kind `story`
 * (source `manual`, no source_game_id, dedupe key `story:<uuid>`), so a backup holds it and a restore brings it back; derive never reads kind `story`. The
 * game is named by one of its keys (any key of the merged game); the latest decision (by `observed_at`, then id) among those that name a key of the game wins.
 *
 * Payload: `{"game": {"source","source_game_id"}, "action": "story_ach"|"no_story"|"finished"|"not_finished"|"reset", "ach"?: {"source","source_game_id","ach_id"}, "date"?: "YYYY-MM-DD"}`.
 */
data class StoryOverride(val game: KeyRef, val action: StoryAction, val ach: AchRef? = null, val date: String? = null) {
    fun payload(): JSONObject = JSONObject().put("game", game.toJson()).put("action", action.wire).also { o ->
        ach?.let { o.put("ach", JSONObject().put("source", it.source).put("source_game_id", it.sourceGameId).put("ach_id", it.achId)) }
        date?.let { o.put("date", it) }
    }
}

/** A stored decision with its row id and time (the same shape as the art pins). */
class StoredStoryOverride(val id: Long, val observedAt: String, val override: StoryOverride)

object StoryOverrides {
    private const val MAX_PART = 256
    private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")

    fun parse(payload: JSONObject): StoryOverride? {
        val action = StoryAction.parse(payload.optString("action", "")) ?: return null
        val k = payload.optJSONObject("game") ?: return null
        val s = k.optString("source").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        val g = k.optString("source_game_id").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        val ach = payload.optJSONObject("ach")?.let { a ->
            val as_ = a.optString("source"); val ag = a.optString("source_game_id"); val ai = a.optString("ach_id")
            if (as_.isEmpty() || ag.isEmpty() || ai.isEmpty() || ai.length > MAX_PART) null else AchRef(as_, ag, ai)
        }
        if (action == StoryAction.STORY_ACH && ach == null) return null
        val date = payload.optString("date", "").takeIf { it.isNotEmpty() }
        if (date != null && !DATE.matches(date)) return null
        return StoryOverride(KeyRef(s, g), action, if (action == StoryAction.STORY_ACH) ach else null, if (action == StoryAction.FINISHED) date else null)
    }

    /** One observation, stamped [at] (a time after every stored `story` row, so the latest in time is the latest decision). */
    fun toObservation(o: StoryOverride, at: Instant, newId: () -> String = { UUID.randomUUID().toString() }): Observation =
        Observation("manual", Kind.STORY, at.iso(), null, null, null, o.payload(), "story:${newId()}")

    /** The decision that applies to a game with these [keys]: the latest among the stored ones that name one of them. Null when none (or when it is a reset). */
    fun latestFor(all: List<StoredStoryOverride>, keys: Set<KeyRef>): StoryOverride? =
        all.filter { it.override.game in keys }.maxWithOrNull(compareBy<StoredStoryOverride>({ it.observedAt }, { it.id }))?.override
            ?.takeIf { it.action != StoryAction.RESET }
}
