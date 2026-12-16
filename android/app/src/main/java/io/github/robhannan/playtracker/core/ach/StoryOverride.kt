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
 * Payload: `{"game": {"source","source_game_id"}, "action": "story_ach"|"no_story"|"finished"|"not_finished"|"reset", "ach"?: {"source","source_game_id","ach_id"},
 * "also"?: [{"source","source_game_id","ach_id"}, …], "need"?: "all", "date"?: "YYYY-MM-DD"}` ("also": the other endings of an "any of" pick, story_ach only, at most
 * [StoryOverrides.MAX_ALSO]; with "need": "all" every one of them must be earned instead, as for a collection of several games).
 */
data class StoryOverride(val game: KeyRef, val action: StoryAction, val ach: AchRef? = null, val date: String? = null, val also: List<AchRef> = emptyList(), val needAll: Boolean = false) {
    fun payload(): JSONObject = JSONObject().put("game", game.toJson()).put("action", action.wire).also { o ->
        ach?.let { o.put("ach", it.toJson()) }
        if (also.isNotEmpty()) o.put("also", org.json.JSONArray().also { a -> also.forEach { a.put(it.toJson()) } })
        if (needAll && also.isNotEmpty()) o.put("need", "all")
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
        val pick = action == StoryAction.STORY_ACH
        val more = if (pick) also.filter { it != ach }.distinct() else emptyList()
        return StoryOverride(KeyRef(s, g), action, if (pick) ach else null, if (action == StoryAction.FINISHED) date else null, more, more.isNotEmpty() && payload.optString("need") == "all")
    }

    /** One observation, stamped [at] (a time after every stored `story` row, so the latest in time is the latest decision). */
    fun toObservation(o: StoryOverride, at: Instant, newId: () -> String = { UUID.randomUUID().toString() }): Observation =
        Observation("manual", Kind.STORY, at.iso(), null, null, null, o.payload(), "story:${newId()}")

    /** The stored decision (a reset included) that applies to a game with these [keys]: the latest among those that name one of them, or null. */
    fun latestStoredFor(all: List<StoredStoryOverride>, keys: Set<KeyRef>): StoredStoryOverride? =
        all.filter { it.override.game in keys }.maxWithOrNull(compareBy<StoredStoryOverride>({ it.observedAt }, { it.id }))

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
