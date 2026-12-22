// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest

/** What the report stores and shows about a game's story (table `story_result`, schema v14). */
enum class StoryState(val wire: String) {
    FINISHED("finished"), NOT_FINISHED("not_finished"), NO_STORY("no_story"), UNKNOWN("unknown");
    companion object { fun parse(s: String?): StoryState? = entries.firstOrNull { it.wire == s } }
}

/** One achievement of an ending group (or the single pick shown as a suggestion): its name, source and earned state. [at] is ISO UTC or null (not earned / time unknown). */
data class StoryMemberRow(val name: String, val source: String, val earned: Boolean, val at: String?, val campaign: String? = null, val missing: Boolean = false)

/**
 * The precomputed answer for one game. Only HIGH and MEDIUM automatic results (and every manual one) are `finished` / `not_finished`; a LOW automatic pick is
 * stored as `unknown` with [confidence] `low`, its achievement in [achName] and [members], so the game page can offer it as a suggestion. [finishedAt] is ISO UTC,
 * a manual `YYYY-MM-DD`, or null (not finished, or finished at an unknown time). [members] has more than one entry for an ending group; [allOf] says whether all of
 * them are needed (a manual collection) instead of any.
 */
data class StoryResult(
    val state: StoryState, val confidence: String?, val manual: Boolean, val achName: String?, val finishedAt: String?,
    val members: List<StoryMemberRow>, val allOf: Boolean, val why: String, val dlc: List<DlcProgress> = emptyList(),
) {
    /** True for a low-confidence automatic pick kept as a suggestion. */
    val suggestion: Boolean get() = state == StoryState.UNKNOWN && confidence == "low" && members.isNotEmpty()

    /** The `members` column: `{"all":bool,"m":[{"n","s","e","d"?}]}`, or null when there are none. */
    fun membersJson(): String? = if (members.isEmpty() && dlc.isEmpty()) null else JSONObject().put("all", allOf)
        .also { if (dlc.isNotEmpty()) it.put("dlc", Dlc.encode(dlc)) }.put("m", JSONArray().also { a ->
        for (m in members) {
            val o = JSONObject().put("n", m.name).put("s", m.source).put("e", if (m.earned) 1 else 0)
            m.at?.let { o.put("d", it) }
            m.campaign?.let { o.put("campaign", it) }
            if (m.missing) o.put("missing", true)
            a.put(o)
        }
    }).toString()

    companion object {
        /** Reads the `members` column back: (allOf, members). Anything unreadable is "no members". */
        fun parseMembers(json: String?): Pair<Boolean, List<StoryMemberRow>> {
            if (json.isNullOrEmpty()) return false to emptyList()
            return try {
                val o = JSONObject(json)
                val a = o.optJSONArray("m") ?: return false to emptyList()
                o.optBoolean("all", false) to List(a.length()) { a.getJSONObject(it) }.map { m ->
                    StoryMemberRow(m.optString("n"), m.optString("s"), m.optInt("e", 0) == 1, m.optString("d", "").ifEmpty { null },
                        m.optString("campaign", "").ifEmpty { null }, m.optBoolean("missing"))
                }
            } catch (e: JSONException) { false to emptyList() }
        }
    }
}

/** A game as the recompute sees it: its derived id, name and source keys. */
class StoryGameRef(val id: Int, val name: String, val keys: List<KeyRef>)

/** What `ach_items` holds for one source key, cheaply: the signature input (rows, earned rows, latest fetch). */
data class KeyStat(val count: Int, val earned: Int, val fetchedAt: String)

/** The IGDB details in use for a game (`igdb_meta` id and fetch time). */
data class IgdbMark(val id: Long, val fetchedAt: String)

/** Where the recompute reads and writes (the database on the SHIELD, memory in tests). */
interface StoryStore {
    fun games(): List<StoryGameRef>
    fun keyStats(): Map<Pair<String, String>, KeyStat>
    fun igdbMarks(): Map<Int, IgdbMark>
    fun overrides(): List<StoredStoryOverride>
    /** game id -> signature of the inputs its stored result was computed from. */
    fun storedSigs(): Map<Int, String>
    fun items(key: Pair<String, String>): List<AchItem>
    fun igdbJson(id: Long): String?
    /** Stores [rows] (game id -> signature and result) and deletes the rows of [remove], atomically. */
    fun write(rows: Map<Int, Pair<String, StoryResult>>, remove: Set<Int>)
}

/** What one recompute did. [deferred]: stale games left for the next call because the time budget ran out. */
class StoryStats(val games: Int, val stale: Int, val computed: Int, val deferred: Int, val removed: Int, val ms: Long)

object StoryResults {
    /** Bump when the classifier or this mapping changes meaning: every stored result is then recomputed once. */
    const val VERSION = 8

    /**
     * The outcome for one merged game, assembled the way `tools/story-coverage` does: the items of all its keys, IGDB's modes and time to beat, and the latest
     * decision naming any of its keys.
     */
    fun outcomeFor(name: String, keys: List<KeyRef>, byKey: Map<Pair<String, String>, List<AchItem>>, igdbJson: String?, overrides: List<StoredStoryOverride>): StoryOutcome {
        val items = keys.flatMap { byKey[it.source to it.sourceGameId].orEmpty() }
        val ks = keys.toSet()
        val latest = StoryOverrides.latestFor(overrides, ks)
        return Story.classify(StoryGame(name, items, StoryIgdb.from(igdbJson), latest, StoryOverrides.otherKeyPicks(overrides, ks, latest)))
    }

    private fun rows(o: StoryOutcome.Story): List<StoryMemberRow> =
        if (o.members.isNotEmpty()) o.members.map { StoryMemberRow(it.ref.name ?: it.ref.achId, it.ref.source, it.earned, it.earnedAt, it.campaign, it.missing) }
        else o.ref?.let { listOf(StoryMemberRow(it.name ?: it.achId, it.source, o.earned, o.earnedAt)) }.orEmpty()

    fun fromOutcome(o: StoryOutcome): StoryResult = when (o) {
        is StoryOutcome.Story -> {
            val counts = o.manual || o.confidence != Confidence.LOW
            if (counts) StoryResult(
                if (o.earned) StoryState.FINISHED else StoryState.NOT_FINISHED, o.confidence.wire, o.manual, o.ref?.name,
                if (o.earned) o.earnedAt else null, if (o.members.size > 1) rows(o) else emptyList(), o.allOf, o.why,
            ) else StoryResult(StoryState.UNKNOWN, "low", false, o.ref?.name, null, rows(o), false, "low-confidence guess: " + o.why)
        }
        is StoryOutcome.NoStory -> StoryResult(StoryState.NO_STORY, null, o.manual, null, null, emptyList(), false, o.why)
        is StoryOutcome.Unknown -> StoryResult(StoryState.UNKNOWN, null, false, null, null, emptyList(), false, o.why)
    }

    private fun hash(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).take(10).joinToString("") { "%02x".format(it) }

    /** The signature of everything one game's result depends on; equal signatures mean the stored result is current. */
    fun signature(g: StoryGameRef, stats: Map<Pair<String, String>, KeyStat>, igdb: IgdbMark?, stored: StoredStoryOverride?, dlc: List<StoredStoryOverride> = emptyList()): String = hash(buildString {
        append('v').append(VERSION).append('|').append(g.name)
        for (k in g.keys.sortedWith(compareBy({ it.source }, { it.sourceGameId }))) {
            append('|').append(k.source).append(':').append(k.sourceGameId)
            stats[k.source to k.sourceGameId]?.let { append(':').append(it.count).append(':').append(it.earned).append(':').append(it.fetchedAt) }
        }
        append("|ig").append(igdb?.id ?: 0).append(':').append(igdb?.fetchedAt.orEmpty())
        for (choice in dlc) append("|dlc").append(choice.id).append(':').append(choice.observedAt)
        append("|ov").append(stored?.id ?: 0).append(':').append(stored?.observedAt.orEmpty())
    })

    /**
     * Brings the stored results in line with the inputs, only for games whose [signature] changed (or have no result yet). [budgetMs] (with [clock], milliseconds)
     * stops classifying once the time is spent, leaving the rest stale for the next call; null is no limit. [only] limits the work to one game (a story decision
     * was just stored) and deletes nothing. A call with nothing stale reads three cheap aggregates and writes nothing.
     */
    fun recompute(store: StoryStore, clock: () -> Long = { System.nanoTime() / 1_000_000 }, budgetMs: Long? = null, only: Int? = null): StoryStats {
        val t0 = clock()
        val games = store.games()
        val stats = store.keyStats()
        val marks = store.igdbMarks()
        val overrides = store.overrides()
        val sigs = store.storedSigs()
        val dlcByKey = overrides.filter { it.override.dlc != null }.groupBy { it.override.game }
        fun choices(g: StoryGameRef) = g.keys.flatMap { dlcByKey[it].orEmpty() }
        val current = games.associate { g ->
            g.id to signature(g, stats, marks[g.id], StoryOverrides.latestStoredFor(overrides, g.keys.toSet()), choices(g))
        }
        val stale = games.filter { (only == null || it.id == only) && sigs[it.id] != current[it.id] }
        val gone = if (only != null) emptySet() else sigs.keys - games.map { it.id }.toSet()
        if (stale.isEmpty() && gone.isEmpty()) return StoryStats(games.size, 0, 0, 0, 0, clock() - t0)
        val out = LinkedHashMap<Int, Pair<String, StoryResult>>()
        val byKey = HashMap<Pair<String, String>, List<AchItem>>()
        for (g in stale) {
            if (budgetMs != null && clock() - t0 > budgetMs) break
            for (k in g.keys) { val key = k.source to k.sourceGameId; if (stats.containsKey(key) && key !in byKey) byKey[key] = store.items(key) }
            val ig = marks[g.id]?.let { store.igdbJson(it.id) }
            val story = fromOutcome(outcomeFor(g.name, g.keys, byKey, ig, overrides))
            val dlc = Dlc.resolve(byKey.values.flatten(), ig, choices(g), listAll = story.state == StoryState.FINISHED || story.state == StoryState.NOT_FINISHED)
            out[g.id] = current.getValue(g.id) to story.copy(dlc = dlc)
            for (k in g.keys) byKey.remove(k.source to k.sourceGameId)   // a key belongs to one game; keep memory to one game's items
        }
        if (out.isNotEmpty() || gone.isNotEmpty()) store.write(out, gone)
        return StoryStats(games.size, stale.size, out.size, stale.size - out.size, gone.size, clock() - t0)
    }
}
