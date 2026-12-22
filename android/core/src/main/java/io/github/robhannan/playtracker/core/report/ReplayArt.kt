// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report


/** Decorative artwork. The slide text supplies the actual numbers and accessible labels. */
internal object ReplayArt {
    private fun icon(paths: String) = """<svg viewBox="0 0 100 100" fill="none" stroke="currentColor" stroke-width="6" stroke-linecap="round" stroke-linejoin="round">$paths</svg>"""

    val crown = icon("""<path d="M19 69 9 28 32 45 50 15 68 45 91 28 81 69Z M24 82H76"/><path d="M50 45V56M45 50H55"/>""")
    val sun = icon("""<circle cx="50" cy="50" r="24"/><path d="M50 5V14M50 86V95M5 50H14M86 50H95M18 18L25 25M75 75L82 82M18 82L25 75M75 25L82 18"/>""")
    val moon = icon("""<path d="M79 69A38 38 0 0 1 37 10 41 41 0 1 0 79 69Z"/><path fill="currentColor" stroke="none" d="M68 8Q68 30 48 30Q68 30 68 52Q68 30 88 30Q68 30 68 8"/>""")

    fun dial(days: Int, total: Int): String {
        val percent = days * 100.0 / total.coerceAtLeast(1)
        return icon("""<circle cx="50" cy="50" r="43" opacity=".24"/>
            <circle class="sweep" cx="50" cy="50" r="43" pathLength="100" stroke-dasharray="$percent 100" transform="rotate(-90 50 50)"/>
            <circle cx="50" cy="50" r="33" stroke-dasharray="1 7.64" stroke-width="3"/>
            <path d="M50 29V50L65 59"/>""")
    }

    fun calendar(day: Int) = icon("""<rect x="10" y="18" width="80" height="72" rx="12"/>
        <path d="M10 38H90M30 9V26M70 9V26"/>
        <text x="50" y="78" fill="currentColor" stroke="none" text-anchor="middle" font-size="42" font-weight="900">$day</text>""")

    fun persona(key: String, platform: String?) = when (key) {
        "owl" -> icon("""<path d="M14 13 32 24Q50 17 68 24L86 13V53Q86 81 50 92 14 81 14 53Z"/>
            <circle cx="35" cy="46" r="12"/><circle cx="65" cy="46" r="12"/>
            <path d="M35 46H35.2M65 46H65.2M44 63L50 70L56 63"/>""")
        "lark" -> sun
        "devotee" -> icon("""<path d="M50 87 15 52C-6 24 29 1 50 28 71 1 106 24 85 52Z"/><path d="M34 38V52M27 45H41M62 49H62.1M72 40H72.1"/>""")
        "finisher" -> Brand.PLAYD_COMPLETED
        "explorer" -> icon("""<circle cx="50" cy="50" r="42"/><path d="M71 29 57 57 29 71 43 43Z"/><path fill="currentColor" d="M71 29 57 57 43 43Z"/>""")
        "weekender" -> icon("""<path d="M8 61H92M21 74H79M37 87H63M24 61A26 26 0 0 1 76 61M50 10V20M15 25L22 32M85 25L78 32"/>""")
        "streaker" -> icon("""<path d="M56 6 16 58H45L39 94 84 40H54Z"/>""")
        "sampler" -> Brand.PLAYD_COLLECTION
        "loyal" -> PlatformIcons.use(platform.orEmpty()).ifEmpty { Brand.PLAYD_REPLAY }
        else -> Brand.PLAYD_REPLAY
    }
}
