// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

/**
 * The web app manifest and its icons, so a phone's browser can install the report as an app (Chrome-based browsers want a manifest with a name, a start URL,
 * `display: standalone` and 192 and 512 px PNG icons). Served by the receiver like the favicon: no login (the browser fetches the manifest without the page's
 * cookie), constants with no data in them. The pages link the manifest through [Favicon.LINK].
 *
 * The `any` icons are `brand/playd-icon.png` scaled down (`sips -z`), the `maskable` ones are described at [ICON_LIST]; all are class-path resources next to this class so core reads them without `android.*`.
 * Installing also needs a secure origin, which the plain-HTTP receiver is not: see the README ("Install the report as an app").
 */
object WebApp {
    const val PATH = "/manifest.webmanifest"
    const val LINK = "<link rel=\"manifest\" href=\"$PATH\">"
    const val CONTENT_TYPE = "application/manifest+json"

    /** A day, not the icons' week: a changed manifest (name, colours, icon list) should reach installed apps soon. */
    const val MANIFEST_CACHE_CONTROL = "public, max-age=86400"

    private class Icon(val name: String, val size: Int, val purpose: String)

    /**
     * `any`: the round brand mark with transparent corners. `maskable`: the same mark at 80 % on a full-bleed square of the disc's purple (#5135a4), so a
     * launcher that crops icons to its own shape fills it edge to edge instead of putting the disc on a white plate; the mark stays inside the
     * maskable safe zone (a circle of 40 % of the size). Made from `brand/playd-icon.png` with Java ImageIO (bicubic).
     */
    private val ICON_LIST = listOf(192, 512).flatMap { listOf(Icon("app-icon-$it.png", it, "any"), Icon("app-icon-maskable-$it.png", it, "maskable")) }

    /** Served path to class-path resource, one per icon the manifest lists. */
    val ICONS: Map<String, String> = ICON_LIST.associate { "/${it.name}" to it.name }

    /** Dark like the report's night colours (`report_bg` in values-night), for the splash screen and the status bar. */
    private const val BACKGROUND = "#151418"

    val JSON: String = buildString {
        append("{\"name\":\"Playd\",\"short_name\":\"Playd\",\"id\":\"/\",\"start_url\":\"/\",\"scope\":\"/\",\"display\":\"standalone\",")
        append("\"background_color\":\"$BACKGROUND\",\"theme_color\":\"$BACKGROUND\",\"icons\":[")
        append(ICON_LIST.joinToString(",") { i -> "{\"src\":\"/${i.name}\",\"sizes\":\"${i.size}x${i.size}\",\"type\":\"image/png\",\"purpose\":\"${i.purpose}\"}" })
        append("]}")
    }

    private val bytes = HashMap<String, ByteArray?>()

    /** The PNG for a served icon path, or null if [path] is not one (or the resource is missing from the build). */
    @Synchronized
    fun icon(path: String): ByteArray? {
        val name = ICONS[path] ?: return null
        return bytes.getOrPut(path) { WebApp::class.java.getResourceAsStream(name)?.use { it.readBytes() } }
    }
}
