package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import org.json.JSONArray
import org.json.JSONObject

/** A campaign can be tracked from its ending(s), marked by hand, hidden, or returned to detection. */
enum class DlcMode(val wire: String) {
    TRACK("track"), FINISHED("finished"), OPEN("not_finished"), REMOVE("remove"), RESET("reset")
}

data class DlcChoice(val name: String, val mode: DlcMode)
data class DlcProgress(val name: String, val finished: Boolean, val date: String?, val evidence: String?, val manual: Boolean, val missing: Boolean = false)

object Dlc {
    // Only statements about completing a named campaign qualify. An add-on's presence in
    // IGDB, a trophy group, or earning a random achievement never establishes completion.
    private val campaign = Regex("""^(?:complete|completed|finish|finished) (?:the )?(.+?) campaign(?: \(.*\))?[.!]?$""", RegexOption.IGNORE_CASE)
    private val expansion = Regex("""^(?:complete|completed|finish|finished) (?:the )?["“]?(.+?)["”]? (?:expansion|dlc pack)[.!]?$""", RegexOption.IGNORE_CASE)
    private val last = Regex("""^beat the last mission of the (.+?) expansion and complete the story arc[.!]?$""", RegexOption.IGNORE_CASE)
    private val exact = Regex("""^(?:complete|completed|finish|finished|clear) ["“]?(.+?)["”]?[.!]?$""", RegexOption.IGNORE_CASE)
    private val other = Regex("""\b(new game|all|every|challenge|scenarios?|multiplayer|difficulty|co-op|tutorial|missions?|main|original|solo|bonus mode|event|goal)\b""", RegexOption.IGNORE_CASE)
    private fun key(name: String) = name.trim().lowercase().removePrefix("the ").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun detect(i: AchItem, titles: Map<String, String>): String? {
        val text = i.description?.trim() ?: return null
        if (text.length !in 8..200) return null
        val pack = last.matchEntire(text) ?: expansion.matchEntire(text)
        val named = pack ?: campaign.matchEntire(text)
        val title = (named ?: exact.matchEntire(text))?.groupValues?.get(1)?.trim() ?: return null
        if (title.length !in 3..120 || other.containsMatchIn(title)) return null
        val known = titles[key(title)]
        if (known != null) return known
        if (named == null || (pack == null && i.group == null)) return null
        return title
    }

    fun resolve(items: List<AchItem>, igdbJson: String?, decisions: List<StoredStoryOverride>): List<DlcProgress> {
        val titles = IgdbMeta.parse(igdbJson)?.addons.orEmpty().map { it.name.substringAfter(": ").trim() }
            .filter { it.length in 3..120 }.associateBy(::key)
        val result = linkedMapOf<String, DlcProgress>()
        // An unearned ending is not shown: trophy lists carry DLC groups whether or not the add-on was bought. Track one by hand to see it unfinished.
        val auto = items.mapNotNull { item -> detect(item, titles)?.let { it to item } }
            .groupBy { key(it.first) }.values.filter { g -> g.any { it.second.earned } }.flatten()
        for (group in auto.groupBy { key(it.first) }.values) {
            val (name, item) = group.minWith(compareBy({ !it.second.earned }, { it.second.earnedAt ?: "9999" }))
            result[key(name)] = DlcProgress(name, item.earned, item.earnedAt.takeIf { item.earned }, item.name, false)
        }
        val latest = decisions.sortedWith(compareBy({ it.observedAt }, { it.id })).associateBy { key(it.override.dlc!!.name) }
        for ((id, stored) in latest) {
            val o = stored.override
            val (name, mode) = o.dlc!!
            when (mode) {
                DlcMode.RESET -> continue
                DlcMode.REMOVE -> result.remove(id)
                DlcMode.FINISHED, DlcMode.OPEN -> result[id] = DlcProgress(name, mode == DlcMode.FINISHED, o.date, null, true)
                DlcMode.TRACK -> {
                    val refs = listOfNotNull(o.ach) + o.also
                    val matches = refs.mapNotNull { r -> items.find { it.source == r.source && it.sourceGameId == r.sourceGameId && it.achId == r.achId } }
                    val earned = matches.filter { it.earned }
                    val done = if (o.needAll) earned.size == refs.size else earned.isNotEmpty()
                    val date = when {
                        !done -> null
                        !o.needAll -> earned.mapNotNull { it.earnedAt }.minOrNull()
                        earned.any { it.earnedAt == null } -> null
                        else -> earned.mapNotNull { it.earnedAt }.maxOrNull()
                    }
                    val proof = if (o.needAll) "${earned.size}/${refs.size} endings" else (earned.firstOrNull() ?: matches.firstOrNull())?.name
                    result[id] = DlcProgress(name, done, date, proof, false, !done && matches.size < refs.size)
                }
            }
        }
        return result.values.sortedWith(compareBy({ !it.finished }, { it.date ?: "9999" }, { it.name }))
    }

    fun encode(rows: List<DlcProgress>) = JSONArray().also { a ->
        rows.forEach { r -> a.put(JSONObject().put("name", r.name).put("finished", r.finished).put("date", r.date)
            .put("evidence", r.evidence).put("manual", r.manual).put("missing", r.missing)) }
    }

    fun decode(json: String?): List<DlcProgress> {
        if (json == null || !json.contains("\"dlc\"")) return emptyList()
        val rows = runCatching { JSONObject(json).optJSONArray("dlc") }.getOrNull() ?: return emptyList()
        return (0 until rows.length()).mapNotNull { i ->
            val r = rows.optJSONObject(i) ?: return@mapNotNull null
            DlcProgress(r.optString("name"), r.optBoolean("finished"), r.optString("date", "").ifEmpty { null },
                r.optString("evidence", "").ifEmpty { null }, r.optBoolean("manual"), r.optBoolean("missing"))
        }
    }
}
