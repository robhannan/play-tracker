package io.github.robhannan.playtracker.core.goals

/**
 * Small coloured icons for goals, drawn here (24 x 24, inline SVG, no external images). They are simple shapes in the spirit of a field guide's map
 * legend (a heart piece, a gold skull, a mound of soil, a fairy fountain's shell...), not copies of any game's artwork.
 */
object GoalIcons {
    private val SHAPES = linkedMapOf(
        "story" to """<path d="M18.5 2.5 21.5 5.5 10 17 7 14Z" fill="#d7dde6" stroke="#6b7280" stroke-width=".8"/><path d="M5 12.5 11.5 19 10 20.5 3.5 14Z" fill="#d9a520"/><path d="M6.2 17.8 3 21" stroke="#7a4b21" stroke-width="2.6" stroke-linecap="round"/>""",
        "heart" to """<path d="M12 20.5S3 15 3 9.2C3 5.6 5.5 4 7.8 4c1.9 0 3.3 1.1 4.2 2.6C12.9 5.1 14.3 4 16.2 4 18.5 4 21 5.6 21 9.2 21 15 12 20.5 12 20.5Z" fill="#e5484d" stroke="#8fd6c6" stroke-width="2"/><path d="M12 6.6V20" stroke="#8fd6c6" stroke-width="1.2"/>""",
        "skull" to """<path d="M12 3c-4.6 0-7.5 3.1-7.5 7.1 0 2.4 1.1 4.1 2.7 5.1V19c0 .9.7 1.6 1.6 1.6h6.4c.9 0 1.6-.7 1.6-1.6v-3.8c1.6-1 2.7-2.7 2.7-5.1C19.5 6.1 16.6 3 12 3Z" fill="#e8b923" stroke="#8a5a12" stroke-width="1"/><circle cx="9.1" cy="11" r="2" fill="#3a2410"/><circle cx="14.9" cy="11" r="2" fill="#3a2410"/><path d="M10.3 17.5v2M12 17.5v2M13.7 17.5v2" stroke="#8a5a12" stroke-width="1"/>""",
        "bean" to """<path d="M2.5 19.5C4 14 8 12 12 12s8 2 9.5 7.5Z" fill="#d6b08a" stroke="#8b6243" stroke-width="1"/><path d="M12 12V7" stroke="#4f9a3a" stroke-width="1.6"/><path d="M12 8.5C10 6 7.5 6.5 7 7.5c1.5 1.5 3.5 1.5 5 1ZM12 8C13.5 5.5 16.5 5.5 17 6.5 15.5 8.5 13.5 8.5 12 8Z" fill="#6cc04a"/>""",
        "upgrade" to """<path d="M7 8h10l2 11.5c.1.8-.5 1.5-1.3 1.5H6.3c-.8 0-1.4-.7-1.3-1.5Z" fill="#b8793a" stroke="#6e4317" stroke-width="1"/><path d="M8.5 8c0-2.5 1.6-4 3.5-4s3.5 1.5 3.5 4" fill="none" stroke="#6e4317" stroke-width="1.4"/><path d="M12 18.5v-6M9.3 15l2.7-2.8 2.7 2.8" fill="none" stroke="#fff3c4" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/>""",
        "fairy" to """<path d="M3.5 14C3.5 8 7.3 4 12 4s8.5 4 8.5 10Z" fill="#f2b75b" stroke="#a5622a" stroke-width="1"/><path d="M12 14V4.5M12 14 7.2 5.6M12 14 16.8 5.6M12 14 4.4 9.2M12 14 19.6 9.2" stroke="#a5622a" stroke-width=".9"/><ellipse cx="12" cy="16.2" rx="8.7" ry="4" fill="#c97b4a"/><ellipse cx="12" cy="15.8" rx="6.8" ry="2.6" fill="#5bc0eb"/><path d="M9 15.5h3" stroke="#e6f7ff" stroke-width="1" stroke-linecap="round"/>""",
        "hole" to """<ellipse cx="12" cy="13" rx="9.5" ry="6.5" fill="#9cc17a" stroke="#5d7d3f" stroke-width="1"/><ellipse cx="12" cy="13.4" rx="6.3" ry="3.9" fill="#2b211a"/><ellipse cx="12" cy="12.2" rx="4.5" ry="1.6" fill="#4a3a2c"/>""",
        "scarecrow" to """<path d="M12 9v12" stroke="#7a4b21" stroke-width="2"/><path d="M4 12.5 20 10.5" stroke="#c0392b" stroke-width="3" stroke-linecap="round"/><circle cx="12" cy="7" r="3" fill="#f0d9b5" stroke="#7a4b21" stroke-width=".8"/><path d="M7.5 5.2 12 1.8l4.5 3.4Z" fill="#9b5e2b"/><path d="M8.5 17l3.5-3 3.5 3" fill="none" stroke="#e1b453" stroke-width="1.6" stroke-linecap="round"/>""",
        "scrub" to """<path d="M12 7.5C9.6 4 7 4.5 6.4 5.8c1.8.4 3.6 1 5.6 2.7ZM12 7.5c2.4-3.5 5-3 5.6-1.7-1.8.4-3.6 1-5.6 2.7ZM12 7.5V3.5" fill="#5fae45" stroke="#3d7d2c" stroke-width=".8"/><circle cx="12" cy="14" r="6.7" fill="#a8693a" stroke="#5e3416" stroke-width="1"/><circle cx="9.5" cy="12.5" r="1.4" fill="#f5c542"/><circle cx="14.5" cy="12.5" r="1.4" fill="#f5c542"/><ellipse cx="12" cy="16.6" rx="2" ry="2.2" fill="#2d1608" stroke="#e0a66b" stroke-width="1"/>""",
        "chest" to """<path d="M3.5 10c0-3 2-4.5 4-4.5h9c2 0 4 1.5 4 4.5v1.5h-17Z" fill="#f08a3c" stroke="#8a3d12" stroke-width="1"/><rect x="3.5" y="11.5" width="17" height="8" rx="1.2" fill="#e0712a" stroke="#8a3d12" stroke-width="1"/><rect x="10.3" y="10" width="3.4" height="4.3" rx=".6" fill="#f6d36b" stroke="#8a3d12" stroke-width=".8"/>""",
        "poe" to """<path d="M12 3C8 3 5.5 6 5.5 10v8.5l2-1.6 1.8 1.6 1.8-1.6 1.8 1.6 1.8-1.6 1.8 1.6 2-1.6V10C18.5 6 16 3 12 3Z" fill="#b9a7e8" stroke="#5b4a99" stroke-width="1"/><circle cx="9.6" cy="10" r="1.5" fill="#f5c542"/><circle cx="14.4" cy="10" r="1.5" fill="#f5c542"/><path d="M19.5 12.5v2.2" stroke="#5b4a99" stroke-width=".9"/><rect x="18.2" y="14.6" width="2.6" height="3.4" rx=".8" fill="#f5a524" stroke="#8a4b12" stroke-width=".7"/>""",
        "event" to """<path d="M12 2.5 20 12l-8 9.5L4 12Z" fill="#e0553b" stroke="#7b1e12" stroke-width="1"/><path d="M12 7l4 5-4 5-4-5Z" fill="#f7a35c"/>""",
        "star" to """<path d="M12 2.8l2.8 5.8 6.3.9-4.6 4.4 1.1 6.3L12 17.2l-5.6 3 1.1-6.3-4.6-4.4 6.3-.9Z" fill="#f2c94c" stroke="#a87b12" stroke-width="1"/>""",
    )

    val NAMES: Set<String> get() = SHAPES.keys

    private val WORDS = listOf(
        "heart" to listOf("heart"),
        "skull" to listOf("skull", "skulltula"),
        "bean" to listOf("bean", "soil"),
        "fairy" to listOf("fairy", "fairies", "fountain"),
        "upgrade" to listOf("upgrade", "wallet", "quiver", "bomb bag"),
        "hole" to listOf("grotto", "hole", "cave"),
        "scarecrow" to listOf("scarecrow"),
        "scrub" to listOf("scrub"),
        "chest" to listOf("chest", "treasure"),
        "poe" to listOf("poe"),
        "event" to listOf("event", "quest", "side "),
    )

    /** The icon the words of a goal suggest; story goals without a better match get the sword, everything else a star. */
    fun guess(name: String, group: GoalGroup): String {
        val n = " " + name.lowercase() + " "
        return WORDS.firstOrNull { (_, ws) -> ws.any { n.contains(it) } }?.first ?: if (group == GoalGroup.STORY) "story" else "star"
    }

    fun svg(name: String): String = "<svg class=\"gi\" viewBox=\"0 0 24 24\" aria-hidden=\"true\">" + (SHAPES[name] ?: SHAPES.getValue("star")) + "</svg>"
}
