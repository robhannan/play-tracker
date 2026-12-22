// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.goals

/** Inline 24 × 24 goal markers, sized for the report's 26 px rows. */
object GoalIcons {
    private fun marker(vararg shapes: String) =
        """<g fill="#491f12" stroke="#491f12" stroke-width="1.4" stroke-linejoin="round">""" +
            shapes.joinToString("") + "</g>"

    private val completedEvent = marker(
        """<path d="M9 2H15L14 6 20 12 14 18 15 22H9L10 18 4 12 10 6Z"/>""",
        """<path stroke="#e7a471" stroke-width=".85" fill="none" d="M10 2 14 6 19 12 12 19 10 17V20L14 22M14 2 10 6 5 12 12 19 14 17V20L10 22"/>""",
        """<path fill="#f06e39" stroke="none" d="M12 7 17 12 12 17 7 12Z"/>""",
    )

    private val SHAPES = linkedMapOf(
        "story" to completedEvent,
        "heart" to marker(
            """<path fill="#c9e6c5" d="M12 21C10 19 2.6 15.8 2.6 9A5.7 5.7 0 0 1 12 4.7 5.7 5.7 0 0 1 21.4 9C21.4 15.8 14 19 12 21Z"/>""",
            """<path fill="#91bc9a" stroke="none" d="M4 12Q7 16 12 17.6Q17 16 20 12Q18 16 12 20Q6 16 4 12"/>""",
            """<path fill="#e75b52" stroke="none" d="M12 15.5Q7.7 13 8 10Q8.1 7 12 9Q15.9 7 16 10Q16.3 13 12 15.5"/>""",
        ),
        "skull" to marker(
            """<path fill="#ebc347" d="M5.5 16Q3.2 14.5 4 9C4.5 5 8 2.5 12 2.5S19.5 5 20 9Q20.8 14.5 18.5 16L16 17 17 19 14 20 12 21 10 20 7 19 8 17Z"/>""",
            """<path stroke="none" d="M10.4 13C10 9 7 10 6.6 13S10.8 16.6 10.4 13M13.6 13C14 9 17 10 17.4 13S13.2 16.6 13.6 13M10.7 17.4 12 15 13.3 17.4 12 17Z"/>""",
            """<path stroke-width=".8" d="M10 20.5V18.6M14 20.5V18.6"/>""",
        ),
        "bean" to marker(
            """<path fill="#e1b889" d="M1 14C5 12 6 5.5 12 5.5S19 12 23 14Q21 18.5 12 18.5T1 14Z"/>""",
            """<path fill="#b98253" stroke="none" d="M2.3 14Q6 16 9 15L10 16 14 15.4 16 16 21.7 14Q20 17.7 12 17.7T2.3 14"/>""",
            """<ellipse cx="12" cy="8.6" rx="2.6" ry=".85" stroke="none"/>""",
        ),
        "upgrade" to marker(
            """<path fill="#f4c365" d="M10.5 2Q14 5 19 5V12Q18 18 10.5 22Q3 18 2 12V5Q7 5 10.5 2Z"/>""",
            """<path fill="#267774" stroke="none" d="M10.5 4.6Q14 7 16.8 7V12Q16 16.3 10.5 19.5Q5 16.3 4.2 12V7Q7 7 10.5 4.6"/>""",
            """<path fill="#fff1a5" stroke="none" d="M6 10 10.5 6.5 15 10V12.8L10.5 9.5 6 12.8ZM7 14.1 10.5 11.5 14 14.1V16.7L10.5 14.3 7 16.7Z"/>""",
            """<path fill="#ffdc69" stroke-width="1" d="M19 1 20.3 4.2 23.5 5.5 20.3 6.8 19 10 17.7 6.8 14.5 5.5 17.7 4.2Z"/>""",
        ),
        "fairy" to marker(
            """<path fill="#ffe1a0" d="M5.5 14 1 11 1.5 9 3 8.5 2.5 7 5 5.5 6 6 6.5 4 9.5 4.5 11 2.5H13L14.5 4.5 17.5 4 18 6 19 5.5 21.5 7 21 8.5 22.5 9 23 11 18.5 14Z"/>""",
            """<path fill="none" stroke="#a65c27" stroke-width=".85" d="M3 8.5 7 12M6 6 9 11M9.5 4.5 11 11M14.5 4.5 13 11M18 6 15 11M21 8.5 17 12"/>""",
            """<path fill="#c99c60" d="M5 14H19L18.5 19Q12 21.5 5.5 19Z"/>""",
            """<ellipse cx="12" cy="14" rx="6.6" ry="3.4" fill="#487fca" stroke="#fbdfac" stroke-width="1.1"/>""",
            """<path fill="none" stroke="#8ad5ff" stroke-width=".8" d="M8 13Q6 15.5 12 15.5"/>""",
            """<path fill="#ffeb78" stroke="none" d="M15 11 15.6 13 17.5 13.6 15.6 14.2 15 16 14.4 14.2 12.5 13.6 14.4 13ZM12 13.4 12.4 14.6 13.5 15 12.4 15.4 12 16.6 11.6 15.4 10.5 15 11.6 14.6Z"/>""",
        ),
        "hole" to marker(
            """<ellipse cx="12" cy="12" rx="10.7" ry="7.4" fill="#9eb376"/>""",
            """<ellipse cx="12" cy="12" rx="8" ry="5.1" fill="#715846" stroke="#f4d99a" stroke-width="1.1"/>""",
            """<path fill="#241715" stroke="none" d="M5 13Q12 8.2 19 13C17.5 17.6 6.5 17.6 5 13"/>""",
        ),
        "scarecrow" to marker(
            """<path fill="#b36c39" d="M10 13H12L13 22H10Z"/>""",
            """<path fill="#e9c28d" d="M9 9 6 6 3.5 6 5.5 11 9 12 7 17 12 18 15 16 13 13 19 16 21 15 18 11 14 10Z"/>""",
            """<path fill="#ae3020" stroke="none" d="M9 9 15 10 10 15Z"/>""",
            """<circle cx="12.5" cy="7.6" r="3" fill="#f1d39c"/>""",
            """<path fill="#a34a26" d="M6 5 11 4 12 1.7 16 3 16 5 19 8Z"/>""",
        ),
        "scrub" to marker(
            """<circle cx="12" cy="14.6" r="7.1" fill="#a35024"/>""",
            """<path fill="#68a143" d="M12 8 6 10 2 7 4 5 9 6 8 3 12 2 15 3 14 6 20 4.5 22 7.5 19 9Z"/>""",
            """<path fill="#ffe36d" stroke="none" d="M8.5 12Q9 10 11.2 10Q11.2 12 8.5 12M15.5 12Q15 10 12.8 10Q12.8 12 15.5 12"/>""",
            """<circle cx="12" cy="17.5" r="3.4" fill="#35140e" stroke="#ffbd5a"/>""",
        ),
        "chest" to marker(
            """<path fill="#ed8b31" d="M4 12V9Q4 5.8 7 5.8H17Q20 5.8 20 9V12L18 18.5H6Z"/>""",
            """<path fill="#c76321" stroke="none" d="M5 12 7 16.4H17L19 12 17.5 17.8H6.5Z"/>""",
            """<path d="M4 12H20M10.6 12H13.4Q12 16 10.6 12Z"/>""",
        ),
        "poe" to marker(
            """<path fill="#c683da" d="M13.5 1.5 8 5 8.5 10.5 5.3 13 6 19.5 12 22.5 17.6 20 19 13.5 16 12 16 8 13.5 5Z"/>""",
            """<path fill="#e4ebff" stroke="none" d="M12 4.3 9.6 6 11.5 11.3 7 14.3 7.6 18.3 12 20.6 16.3 18.6 17.2 14.5 14.1 13 11 16 12.6 17.5 14.6 15.8 15.3 17.3 12.4 19.1 9.1 16 14.4 11.1 14.4 8.7 12 6Z"/>""",
        ),
        "fishing" to marker(
            """<path fill="#56a340" d="M4 6 5 3 8 1.5 12 3.5 15 5 18 3.6 20 10 19 14 16 18 14.5 22.5 10 21.8 6.5 18.7 12.5 17.5 10 15 5.5 14 4.5 12.5 5.5 10Z"/>""",
            """<path fill="#e5654c" stroke="none" d="M5.5 6 6.4 4.3 8 4 10.2 6 11.4 11.5 9 13.5 6 12.7 6.8 10Z"/>""",
            """<path fill="#fff0ba" stroke="none" d="M14.9 5.8 17.5 4.9 19.1 10.3 17.5 8ZM10.3 14 12.4 11.7 15.8 9.5 17.4 10.2 17.4 12.3 14 12.7 16.2 14.1 15.3 17.7 12.6 18.2 12.1 15.6Z"/>""",
            """<circle cx="12.2" cy="5.5" r=".85" stroke="none"/>""",
        ),
        "event" to completedEvent,
        "star" to """<path d="M12 2.8l2.8 5.8 6.3.9-4.6 4.4 1.1 6.3L12 17.2l-5.6 3 1.1-6.3-4.6-4.4 6.3-.9Z" fill="#f2c94c" stroke="#a87b12" stroke-width="1"/>""",
    )

    val NAMES: Set<String> get() = SHAPES.keys

    private val WORDS = listOf(
        "heart" to listOf("heart"),
        "skull" to listOf("skull", "skulltula"),
        "bean" to listOf("bean", "soil"),
        "fairy" to listOf("fairy", "fairies", "fountain"),
        "upgrade" to listOf("upgrade", "wallet", "quiver", "bomb bag"),
        "fishing" to listOf("loach", "fishing hole", "fishing pond"),
        "hole" to listOf("grotto", "hole", "cave"),
        "scarecrow" to listOf("scarecrow"),
        "scrub" to listOf("scrub"),
        "chest" to listOf("chest", "treasure"),
        "poe" to listOf("poe", "ghost shop"),
        "event" to listOf("event", "quest", "side "),
    )

    /** The icon the words of a goal suggest; story goals without a better match get the completed event diamond, everything else a star. */
    fun guess(name: String, group: GoalGroup): String {
        val n = " " + name.lowercase() + " "
        return WORDS.firstOrNull { (_, ws) -> ws.any { n.contains(it) } }?.first ?: if (group == GoalGroup.STORY) "story" else "star"
    }

    fun svg(name: String): String = "<svg class=\"gi\" viewBox=\"0 0 24 24\" aria-hidden=\"true\">" + (SHAPES[name] ?: SHAPES.getValue("star")) + "</svg>"
}
