// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.goals

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryOverride
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** Which part of a game's goals a goal belongs to: finishing the story, or the rest of a 100% run. */
enum class GoalGroup(val wire: String) {
    STORY("story"), FULL("full");
    companion object { fun parse(s: String?): GoalGroup? = entries.firstOrNull { it.wire == s } }
}

/** One goal of a list: [id] is stable across edits of the list (a slug of the name), [total] is how many there are to find, when known. */
data class GoalDef(val id: String, val name: String, val group: GoalGroup, val icon: String, val total: Int? = null) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("group", group.wire).put("icon", icon).also { o -> total?.let { o.put("total", it) } }
}

/**
 * A person's decision about a game's goals (custom tracking for games without achievements, such as Nintendo's). Stored as an observation of kind `goal`
 * (source `manual`, dedupe key `goal:<uuid>`), so a backup holds it and a restore brings it back; derive never reads it. The game is named by any of its keys.
 */
sealed class GoalDecision {
    abstract val game: KeyRef
    abstract fun payload(): JSONObject

    /** The goal list (replaces any earlier list; progress is kept by goal id). */
    data class SetList(override val game: KeyRef, val goals: List<GoalDef>) : GoalDecision() {
        override fun payload(): JSONObject = JSONObject().put("game", game.json()).put("action", "list").put("goals", JSONArray().also { a -> goals.forEach { a.put(it.toJson()) } })
    }

    /** Removes the list and its progress. */
    data class Clear(override val game: KeyRef) : GoalDecision() {
        override fun payload(): JSONObject = JSONObject().put("game", game.json()).put("action", "clear")
    }

    /** Progress on one goal: [count] found so far, [total] (overrides the list's), [done], and when it was done ([at], ISO UTC; else the decision's time, unless [timeUnknown]: done, when not known). */
    data class Progress(override val game: KeyRef, val goal: String, val done: Boolean, val count: Int? = null, val total: Int? = null, val at: String? = null, val timeUnknown: Boolean = false) : GoalDecision() {
        override fun payload(): JSONObject = JSONObject().put("game", game.json()).put("action", "progress").put("goal", goal).put("done", done).also { o ->
            count?.let { o.put("count", it) }; total?.let { o.put("total", it) }; at?.let { o.put("at", it) }; if (timeUnknown) o.put("time_unknown", true)
        }
    }
}

private fun KeyRef.json(): JSONObject = JSONObject().put("source", source).put("source_game_id", sourceGameId)

/** A stored decision with its row id and time. */
class StoredGoal(val id: Long, val observedAt: String, val decision: GoalDecision)

/** One goal's current state. [at] is ISO UTC, or null when not done or done at an unknown time. */
data class GoalStatus(val def: GoalDef, val count: Int?, val total: Int?, val done: Boolean, val at: String?)

/** A game's goals with their progress, in list order. */
class GoalSheet(val goals: List<GoalStatus>) {
    val done: Int get() = goals.count { it.done }
    val complete: Boolean get() = goals.isNotEmpty() && goals.all { it.done }
    val story: List<GoalStatus> get() = goals.filter { it.def.group == GoalGroup.STORY }
    val full: List<GoalStatus> get() = goals.filter { it.def.group == GoalGroup.FULL }
    /** The latest completion time, or null. */
    val lastDone: String? get() = goals.mapNotNull { it.at }.maxOrNull()
}

object Goals {
    const val SOURCE = "goals"
    const val MAX_GOALS = 40
    const val MAX_NAME = 80
    const val MAX_COUNT = 100_000
    private const val MAX_PART = 256
    private val ID = Regex("[a-z0-9-]{1,48}")

    // ---- parsing (stored payloads and request bodies share the shape) ----

    private fun key(o: JSONObject): KeyRef? {
        val k = o.optJSONObject("game") ?: return null
        val s = k.optString("source").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        val g = k.optString("source_game_id").takeIf { it.isNotEmpty() && it.length <= MAX_PART } ?: return null
        return KeyRef(s, g)
    }

    private fun count(o: JSONObject, name: String, min: Int): Int? {
        if (!o.has(name) || o.isNull(name)) return null
        val v = o.opt(name)
        val n = (v as? Number)?.toLong() ?: throw InvalidObservation("$name must be a number")
        if (n < min || n > MAX_COUNT || v.toDouble() % 1.0 != 0.0) throw InvalidObservation("$name is out of range")
        return n.toInt()
    }

    /** A stored payload; null when it is not a valid goal decision. */
    fun parse(o: JSONObject): GoalDecision? = try { parseStrict(o) } catch (e: InvalidObservation) { null }

    private fun parseStrict(o: JSONObject): GoalDecision {
        val game = key(o) ?: throw InvalidObservation("game is missing")
        return when (o.optString("action")) {
            "clear" -> GoalDecision.Clear(game)
            "list" -> {
                val a = o.optJSONArray("goals")
                val goals = when {
                    a != null -> List(a.length()) { i -> def(a.optJSONObject(i) ?: throw InvalidObservation("goal $i is not an object")) }
                    o.has("text") -> GoalText.parse(o.optString("text"))
                    else -> throw InvalidObservation("goals are missing")
                }
                if (goals.isEmpty()) throw InvalidObservation("the list has no goals")
                if (goals.size > MAX_GOALS) throw InvalidObservation("at most $MAX_GOALS goals")
                if (goals.map { it.id }.toSet().size != goals.size) throw InvalidObservation("goal ids repeat")
                GoalDecision.SetList(game, goals)
            }
            "progress" -> {
                val id = o.optString("goal").takeIf { ID.matches(it) } ?: throw InvalidObservation("goal is missing")
                val at = o.optString("at", "").takeIf { it.isNotEmpty() }?.let {
                    val i = runCatching { Instant.parse(it) }.getOrNull() ?: throw InvalidObservation("at is not a time")
                    i.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).iso()
                }
                val done = o.optBoolean("done", false)
                val unknown = done && o.optBoolean("time_unknown", false)
                GoalDecision.Progress(game, id, done, count(o, "count", 0), count(o, "total", 1), if (done && !unknown) at else null, unknown)
            }
            else -> throw InvalidObservation("action must be list, clear or progress")
        }
    }

    private fun def(o: JSONObject): GoalDef {
        val name = o.optString("name").trim().takeIf { it.isNotEmpty() && it.length <= MAX_NAME } ?: throw InvalidObservation("a goal has no name")
        val id = o.optString("id").takeIf { ID.matches(it) } ?: throw InvalidObservation("a goal has no id")
        val group = GoalGroup.parse(o.optString("group")) ?: GoalGroup.FULL
        val icon = o.optString("icon").takeIf { it in GoalIcons.NAMES } ?: GoalIcons.guess(name, group)
        return GoalDef(id, name, group, icon, count(o, "total", 1))
    }

    /** The body of `POST /v1/goals`: a goal payload, where a list may be given as `text` (one goal per line, [GoalText]). Throws [InvalidObservation] (a 400). */
    fun parseBody(text: String): GoalDecision {
        val o = try { JSONObject(text.trim()) } catch (e: org.json.JSONException) { throw InvalidObservation("body is not JSON") }
        return parseStrict(o)
    }

    fun toObservation(d: GoalDecision, at: Instant, newId: () -> String = { UUID.randomUUID().toString() }): Observation =
        Observation("manual", Kind.GOAL, at.iso(), null, null, null, d.payload(), "goal:${newId()}")

    // ---- state ----

    /**
     * The current goals of one game from the decisions that name its keys (any order; replayed by time, then id): the latest list, with the latest progress per
     * goal id (progress made before a list edit is kept for goals that stay). Null when there is no list (never set, or cleared).
     */
    fun sheet(decisions: List<StoredGoal>): GoalSheet? {
        var list: List<GoalDef>? = null
        val progress = HashMap<String, Pair<GoalDecision.Progress, String>>()
        for (s in decisions.sortedWith(compareBy({ it.observedAt }, { it.id }))) {
            when (val d = s.decision) {
                is GoalDecision.SetList -> list = d.goals
                is GoalDecision.Clear -> { list = null; progress.clear() }
                is GoalDecision.Progress -> progress[d.goal] = d to s.observedAt
            }
        }
        val l = list ?: return null
        return GoalSheet(l.map { def ->
            val (p, when_) = progress[def.id] ?: return@map GoalStatus(def, null, def.total, false, null)
            val total = p.total ?: def.total
            val done = p.done || (total != null && p.count != null && p.count >= total)
            GoalStatus(def, p.count, total, done, if (done && !p.timeUnknown) (p.at ?: when_) else null)
        })
    }

    /**
     * The story decision a goal list implies, or null when it has no story goal: all story goals done is `finished` on the local day of the last of them,
     * anything less `not_finished`. Written next to the goal decision (only for a new list or progress on a story goal) when it differs from [current].
     */
    fun storyDecision(s: GoalSheet, game: KeyRef, zone: java.time.ZoneId = io.github.robhannan.playtracker.core.LocalZone.current): StoryOverride? {
        val st = s.story
        if (st.isEmpty()) return null
        if (!st.all { it.done }) return StoryOverride(game, StoryAction.NOT_FINISHED)
        // a story goal done at an unknown time leaves the finish date unknown too
        val day = if (st.any { it.at == null }) null else st.mapNotNull { it.at }.maxOrNull()?.let { runCatching { Instant.parse(it) }.getOrNull() }?.atZone(zone)?.toLocalDate()?.toString()
        return StoryOverride(game, StoryAction.FINISHED, date = day)
    }

    /** True when [want] says something other than the decision now in force ([current], null for none or a reset). */
    fun storyDiffers(want: StoryOverride, current: StoryOverride?): Boolean = current == null || current.action != want.action || current.date != want.date

    /** True when this decision should bring the story in line: a new list, or progress on one of the list's story goals. */
    fun touchesStory(d: GoalDecision, before: GoalSheet?): Boolean = when (d) {
        is GoalDecision.SetList -> true
        is GoalDecision.Progress -> before?.story?.any { it.def.id == d.goal } == true
        is GoalDecision.Clear -> false
    }

    /** The sheet as one achievement list (source [SOURCE]), so cards, filters and the 100% marks treat a finished goal list like a finished achievement list. */
    fun achRow(s: GoalSheet, key: KeyRef): AchRow =
        AchRow(SOURCE, key.source + "|" + key.sourceGameId, s.done, s.goals.size, lastUnlock = s.lastDone)   // complete when every goal is done (earned == total)
}
