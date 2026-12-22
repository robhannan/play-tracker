// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONArray
import org.json.JSONObject

/**
 * The measurement report of `tools/story-coverage` (no `android.*`): reads the JSON the tool builds from a pulled `play.db` and renders the counts and the
 * per-game lines as text. Personal output: the tool prints it to the terminal only.
 *
 * Input: `{"games":[{"id":1,"name":"…","keys":[["steam","620"],…],"igdb":"<igdb_meta json>"|null}], "items":[{"source","source_game_id","ach_id","name",
 * "description","earned","earned_at","rarity","hidden","grp"}], "overrides":[{"id":1,"observed_at":"…","payload":{…}}]}`.
 */
object StoryCoverage {
    private fun label(o: StoryOutcome, noData: Boolean): String = when (o) {
        is StoryOutcome.Story -> "story-" + o.confidence.wire
        is StoryOutcome.NoStory -> "no-story"
        is StoryOutcome.Unknown -> if (noData) "unknown (no data)" else "unknown"
    }

    private val ORDER = listOf("story-high", "story-medium", "story-low", "no-story", "unknown", "unknown (no data)")

    private fun items(a: JSONArray): List<AchItem> = List(a.length()) { a.getJSONObject(it) }.map { o ->
        AchItem(
            o.getString("source"), o.getString("source_game_id"), o.getString("ach_id"), o.optString("name"), o.optString("description", "").ifEmpty { null },
            o.optInt("earned", 0) == 1, o.optString("earned_at", "").ifEmpty { null }, if (o.isNull("rarity") || !o.has("rarity")) null else o.optDouble("rarity"),
            o.optInt("hidden", 0) == 1, o.optString("grp", "").ifEmpty { null },
        )
    }

    fun report(input: JSONObject): String {
        val all = items(input.optJSONArray("items") ?: JSONArray())
        val byKey = all.groupBy { it.source to it.sourceGameId }
        val stored = (input.optJSONArray("overrides") ?: JSONArray()).let { a ->
            List(a.length()) { a.getJSONObject(it) }.mapNotNull { o -> StoryOverrides.parse(o.getJSONObject("payload"))?.let { StoredStoryOverride(o.optLong("id"), o.optString("observed_at"), it) } }
        }
        val games = input.optJSONArray("games") ?: JSONArray()
        val sb = StringBuilder()
        val overall = HashMap<String, Int>()
        val perSource = HashMap<String, HashMap<String, Int>>()
        val lines = ArrayList<String>()
        var groupCount = 0
        val detail = ArrayList<String>()
        for (gi in 0 until games.length()) {
            val g = games.getJSONObject(gi)
            val keys = List(g.getJSONArray("keys").length()) { g.getJSONArray("keys").getJSONArray(it) }.map { it.getString(0) to it.getString(1) }
            val gi_ = keys.flatMap { byKey[it].orEmpty() }
            val igdb = StoryIgdb.from(g.optString("igdb", "").ifEmpty { null })
            val name = g.optString("name")
            val outcome = StoryResults.outcomeFor(name, keys.map { KeyRef(it.first, it.second) }, byKey, g.optString("igdb", "").ifEmpty { null }, stored)
            val lab = label(outcome, gi_.isEmpty())
            overall.merge(lab, 1, Int::plus)
            if (outcome is StoryOutcome.Story && outcome.members.size > 1) groupCount++
            for (src in gi_.map { it.source }.distinct()) {
                val o = Story.classifyAuto(StoryGame(name, gi_.filter { it.source == src }, igdb))
                perSource.getOrPut(src) { HashMap() }.merge(label(o, false), 1, Int::plus)
            }
            lines.add(when (outcome) {
                is StoryOutcome.Story -> "$name | $lab | ${if (outcome.members.size > 1) (if (outcome.why.contains("all of")) "all of: " else "any of: ") + outcome.members.joinToString(", ") { it.ref.name ?: it.ref.achId } else outcome.ref?.name ?: "(by hand)"} | ${if (outcome.earned) "earned" else "not earned"} | ${outcome.earnedAt ?: "-"}${if (outcome.manual) " | manual" else ""}"
                is StoryOutcome.NoStory -> "$name | $lab | ${outcome.why}"
                is StoryOutcome.Unknown -> "$name | $lab | ${outcome.why}"
            })
            val cands = when (outcome) { is StoryOutcome.Story -> if (outcome.confidence == Confidence.LOW) outcome.candidates else emptyList(); is StoryOutcome.Unknown -> outcome.candidates; else -> emptyList() }
            if (cands.isNotEmpty()) {
                detail.add("$name  [$lab]: ${(outcome as? StoryOutcome.Unknown)?.why ?: (outcome as StoryOutcome.Story).why}")
                cands.take(3).forEach { c -> detail.add("    - ${c.item.source}: \"${c.item.name}\" (tier ${c.tier}; ${c.reasons.joinToString(", ")}${c.item.rarity?.let { "; rarity $it%" } ?: ""})") }
            }
        }
        fun counts(m: Map<String, Int>) = ORDER.filter { m.containsKey(it) }.joinToString(", ") { "$it ${m[it]}" }.ifEmpty { "none" }
        sb.append("Games: ${games.length()}  (with achievement items: ${lines.size - (overall["unknown (no data)"] ?: 0)})\n")
        sb.append("Overall: ${counts(overall)}\n")
        if (groupCount > 0) sb.append("  of the story results, $groupCount are ending groups (any of several achievements)\n")
        for ((src, m) in perSource.toSortedMap()) sb.append("  $src: ${counts(m)}\n")
        sb.append("\nPer game (name | outcome | achievement | earned | date)\n")
        lines.sorted().forEach { sb.append(it).append('\n') }
        if (detail.isNotEmpty()) { sb.append("\nUnknown or low confidence: top candidates\n"); detail.forEach { sb.append(it).append('\n') } }
        return sb.toString()
    }
}
