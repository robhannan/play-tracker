package io.github.robhannan.playtracker.phone.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Events the phone no longer held when the job came to read them: play in [fromMs, toMs) is lost and is never made up. */
data class GapRecord(val fromMs: Long, val toMs: Long, val foundAtMs: Long)

/**
 * Everything the job keeps between runs, in one file written atomically (`files/phone-state.json`), so the cursor, the open session and the spool
 * always agree: a crash can never re-read events whose sessions are already spooled (which would send them twice under new ids).
 *
 * - [cursorMs]: events before it have been read (null before the first run).
 * - [machine]: the session machine, with the open session, which may span runs.
 * - [known]: package -> label of every game seen, so a game uninstalled before the job ran still resolves.
 * - [spool]: closed sessions not yet acknowledged by the receiver (removed only after a 200).
 * - [gaps]: the latest gaps, newest last; [gapNote] the gap text for the next send's log line.
 */
class PhoneState(
    var cursorMs: Long? = null,
    var machine: SessionMachine = SessionMachine(),
    val known: MutableMap<String, String> = LinkedHashMap(),
    val spool: MutableList<ClosedSession> = ArrayList(),
    val gaps: MutableList<GapRecord> = ArrayList(),
    var gapNote: String? = null,
) {
    fun addGap(g: GapRecord) {
        gaps.add(g)
        while (gaps.size > MAX_GAPS) gaps.removeAt(0)
        val text = "android gap ${Wire.iso(g.fromMs)}–${Wire.iso(g.toMs)}"
        gapNote = if (gapNote == null) text else "$gapNote; $text"
    }

    /** Removes the sessions the receiver acknowledged. */
    fun acknowledge(ids: Collection<String>) {
        val s = ids.toHashSet()
        spool.removeAll { it.id in s }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("v", 1)
        put("cursor", cursorMs ?: JSONObject.NULL)
        put("machine", machine.toJson())
        put("known", JSONObject().also { k -> known.forEach { (p, t) -> k.put(p, t) } })
        put("spool", JSONArray().also { a ->
            spool.forEach { s -> a.put(JSONObject().put("id", s.id).put("game_id", s.game.id).put("title", s.game.title).put("start", s.startMs).put("end", s.endMs)) }
        })
        put("gaps", JSONArray().also { a -> gaps.forEach { g -> a.put(JSONObject().put("from", g.fromMs).put("to", g.toMs).put("found", g.foundAtMs)) } })
        put("gap_note", gapNote ?: JSONObject.NULL)
    }

    companion object {
        const val MAX_GAPS = 20
        /** Sessions kept while the receiver can't be reached; the oldest go first past this (about 3 MB of state; years of normal play). */
        const val MAX_SPOOL = 10_000

        /** Parses a saved state; a missing or unreadable file gives a fresh state (the job then starts as on its first run). Bad spool entries are skipped. */
        fun fromJson(text: String?): PhoneState {
            if (text.isNullOrBlank()) return PhoneState()
            val o = try { JSONObject(text) } catch (e: JSONException) { return PhoneState() }
            val st = PhoneState(
                cursorMs = if (o.has("cursor") && !o.isNull("cursor")) o.optLong("cursor") else null,
                machine = SessionMachine.fromJson(o.optJSONObject("machine")),
                gapNote = o.optStr("gap_note"),
            )
            o.optJSONObject("known")?.let { k -> k.keys().forEach { p -> k.optStr(p)?.let { st.known[p] = it } } }
            o.optJSONArray("spool")?.let { a ->
                for (i in 0 until a.length()) {
                    val s = a.optJSONObject(i) ?: continue
                    val id = s.optStr("id") ?: continue
                    val gid = s.optStr("game_id") ?: continue
                    if (!s.has("start") || !s.has("end")) continue
                    st.spool.add(ClosedSession(id, GameInfo(gid, s.optStr("title") ?: gid), s.optLong("start"), s.optLong("end")))
                }
            }
            o.optJSONArray("gaps")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g -> st.gaps.add(GapRecord(g.optLong("from"), g.optLong("to"), g.optLong("found"))) }
            }
            return st
        }
    }
}

/** One job run's reading plan: read events in [fromMs, toMs), after recording [gap] if there is one. */
data class ReadPlan(val fromMs: Long, val toMs: Long, val gap: GapRecord?)

/**
 * The job's run, without Android: plan what to read, record a gap, feed the events, close what ran out, spool the closed sessions.
 * The glue reads the events ([read], called once per window of at most [WINDOW_MS]) and resolves games ([detect]).
 */
object PhoneRun {
    /** On the first run, events are read from as far back as the phone holds them, but at most this far. */
    const val FIRST_RUN_BACK_MS = 14L * 24 * 3600 * 1000
    /** The fallback for the first run when the phone can't say how far back it holds events. */
    const val FIRST_RUN_DEFAULT_MS = 24L * 3600 * 1000
    /** The oldest held event is only looked up (a heavier query) on the first run or when the cursor is older than this. */
    const val CHECK_OLDEST_AFTER_MS = 2L * 24 * 3600 * 1000
    /** Events are read a day at a time, so one query never holds a week of events. */
    const val WINDOW_MS = 24L * 3600 * 1000

    fun needsOldest(state: PhoneState, nowMs: Long): Boolean {
        val c = state.cursorMs ?: return true
        return nowMs - c > CHECK_OLDEST_AFTER_MS
    }

    /**
     * [oldestHeldMs] is the oldest event time the phone still holds (null when not looked up or not known). A cursor older than that is a gap:
     * the events in between are gone and play in them is lost.
     */
    fun plan(state: PhoneState, nowMs: Long, oldestHeldMs: Long?): ReadPlan {
        val c = state.cursorMs
        if (c == null) {
            val from = maxOf(oldestHeldMs ?: (nowMs - FIRST_RUN_DEFAULT_MS), nowMs - FIRST_RUN_BACK_MS)
            return ReadPlan(minOf(from, nowMs), nowMs, null)
        }
        if (oldestHeldMs != null && oldestHeldMs > c) return ReadPlan(minOf(oldestHeldMs, nowMs), nowMs, GapRecord(c, oldestHeldMs, nowMs))
        return ReadPlan(minOf(c, nowMs), nowMs, null)
    }

    class Result(val closed: List<ClosedSession>, val events: Int, val gap: GapRecord?)

    fun run(
        state: PhoneState, nowMs: Long, oldestHeldMs: Long?,
        read: (fromMs: Long, toMs: Long) -> List<UsageEvent>,
        detect: (String) -> GameInfo?,
        newId: () -> String,
    ): Result {
        val p = plan(state, nowMs, oldestHeldMs)
        val closed = ArrayList<ClosedSession>()
        if (p.gap != null) {
            closed += state.machine.closeAtLastKnown()
            state.addGap(p.gap)
        }
        val resolve: (String) -> GameInfo? = { pkg ->
            detect(pkg)?.also { state.known[pkg] = it.title }
        }
        var n = 0
        var from = p.fromMs
        while (from < p.toMs) {
            val to = minOf(from + WINDOW_MS, p.toMs)
            for (e in read(from, to).sortedBy { it.atMs }) {
                n++
                closed += state.machine.handle(e, resolve, newId)
            }
            from = to
        }
        closed += state.machine.tick(nowMs)
        state.cursorMs = maxOf(p.toMs, state.cursorMs ?: Long.MIN_VALUE)
        state.spool += closed
        while (state.spool.size > PhoneState.MAX_SPOOL) state.spool.removeAt(0)
        return Result(closed, n, p.gap)
    }
}
