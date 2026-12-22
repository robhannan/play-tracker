// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.goals

import io.github.robhannan.playtracker.core.InvalidObservation

/**
 * The goal list as a person types it on the game page, one goal per line:
 * ```
 * Story: Defeat Ganon and save Hyrule
 * Lift the Curse of the Gold Skulltula / 100
 * [chest] Open all treasure chests
 * ```
 * `Story:` puts a goal in the story group (finishing it finishes the story); `/ N` says how many there are; `[icon]` picks an icon ([GoalIcons.NAMES]),
 * otherwise one is guessed from the words. Blank lines and lines starting with `#` or `//` are skipped. Ids are slugs of the names, so progress follows a goal
 * when the list is edited, as long as its name stays.
 */
object GoalText {
    private val TOTAL = Regex("""\s*/\s*(\d{1,6})\s*$""")
    private val ICON = Regex("""^\[([a-z]{1,16})]\s*""")
    private val STORY = Regex("""^story\s*:\s*""", RegexOption.IGNORE_CASE)

    fun slug(name: String): String =
        java.text.Normalizer.normalize(name.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).trim('-').ifEmpty { "goal" }

    fun parse(text: String): List<GoalDef> {
        val out = ArrayList<GoalDef>()
        val ids = HashSet<String>()
        for ((n, raw) in text.lines().withIndex()) {
            var line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            if (out.size >= Goals.MAX_GOALS) throw InvalidObservation("at most ${Goals.MAX_GOALS} goals")
            var group = GoalGroup.FULL
            STORY.find(line)?.let { group = GoalGroup.STORY; line = line.substring(it.range.last + 1) }
            var icon: String? = null
            ICON.find(line)?.let { m ->
                icon = m.groupValues[1].takeIf { it in GoalIcons.NAMES } ?: throw InvalidObservation("line ${n + 1}: unknown icon")
                line = line.substring(m.range.last + 1)
            }
            var total: Int? = null
            TOTAL.find(line)?.let { m ->
                total = m.groupValues[1].toInt().takeIf { it in 1..Goals.MAX_COUNT } ?: throw InvalidObservation("line ${n + 1}: the total is out of range")
                line = line.substring(0, m.range.first)
            }
            val name = line.trim()
            if (name.isEmpty()) throw InvalidObservation("line ${n + 1} has no name")
            if (name.length > Goals.MAX_NAME) throw InvalidObservation("line ${n + 1} is longer than ${Goals.MAX_NAME} characters")
            val base = slug(name)
            var id = base
            var i = 2
            while (!ids.add(id)) id = "$base-${i++}"
            out.add(GoalDef(id, name, group, icon ?: GoalIcons.guess(name, group), total))
        }
        return out
    }

    /** The list back as text (what the editor shows): an icon is written only when it is not the one the words would give. */
    fun format(goals: List<GoalDef>): String = goals.joinToString("\n") { g ->
        (if (g.group == GoalGroup.STORY) "Story: " else "") + (if (g.icon != GoalIcons.guess(g.name, g.group)) "[${g.icon}] " else "") + g.name + (g.total?.let { " / $it" } ?: "")
    }
}

/** Ready-made lists, offered on the game page of a matching game (and in a picker on any game page). */
object GoalTemplates {
    class Template(val id: String, val title: String, val text: String, private val names: List<String>) {
        fun matches(gameName: String): Boolean { val n = norm(gameName); return names.any { n.contains(it) } }
    }

    private fun norm(s: String) = GoalText.slug(s).replace('-', ' ')

    val ALL = listOf(
        Template(
            "zelda-oot", "The Legend of Zelda: Ocarina of Time (100%)",
            """
            Story: Defeat Ganon and save Hyrule
            Find all Pieces of Heart
            Lift the Curse of the Gold Skulltula
            Plant every Magic Bean
            Find all item upgrades
            Find all Great Fairy boons
            Find all hidden grottos
            Find all scarecrow spots
            Find all business scrubs
            Open all treasure chests
            Sell every Big Poe soul
            Catch the Hylian Loach
            """.trimIndent(),
            listOf("ocarina of time"),
        ),
    )

    fun suggest(gameName: String): Template? = ALL.firstOrNull { it.matches(gameName) }
}
