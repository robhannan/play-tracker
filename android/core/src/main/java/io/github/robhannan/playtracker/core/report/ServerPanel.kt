// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import java.time.Instant
import java.time.ZoneId

/** What Settings shows about the home server (WP15 step 6): the SHIELD's status screen, as part of the report. Null on the SHIELD, which has its screen. */
class ServerStatus(
    /** `PLAYD_URL`'s addresses ([ServerPanel.baseUrls]); empty when it is not set. */
    val urls: List<String>,
    val lastRun: Instant?,
    val nextRun: Instant?,
    val observations: Long,
    val dbBytes: Long,
    /** The recent log, oldest first. It never holds a secret (Journal's rule). */
    val log: List<String>,
    /** The local zone in use ([io.github.robhannan.playtracker.core.LocalZone.current]), whether Settings chose it, and the `TZ` one used without. */
    val zone: ZoneId = io.github.robhannan.playtracker.core.LocalZone.LONDON,
    val zoneFromSettings: Boolean = false,
    val defaultZone: ZoneId = zone,
)

/**
 * The home server's part of Settings and the addresses it puts in QR codes. Inside a container the app sees the container's own address, not the host's,
 * so it never guesses one: the address is `PLAYD_URL` when set, else the one the browser used to open Settings (sent by `settings.ts`).
 */
object ServerPanel {
    const val PATH = "/v1/server"
    private val URL = Regex("""(https?)://([a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?)(?::([0-9]{1,5}))?/?""")

    /**
     * One address as `scheme://host[:port]` (lower case, no trailing slash), or null when [value] is not exactly an http or https address of a host name
     * or IPv4 address with an optional port: no user, path, query or fragment, so nothing free-form ends up in a link.
     */
    fun baseUrl(value: String?): String? {
        val m = URL.matchEntire(value?.trim()?.lowercase() ?: return null) ?: return null
        val (scheme, host, port) = m.destructured
        if (host.contains("..")) return null
        if (port.isNotEmpty() && (port.startsWith("0") || port.toInt() !in 1..65535)) return null
        return "$scheme://$host" + (if (port.isEmpty()) "" else ":$port")
    }

    /** `PLAYD_URL`: one or more addresses, separated by spaces or commas. Throws [IllegalArgumentException] naming a bad one (it is not a secret). */
    fun baseUrls(value: String?): List<String> =
        value.orEmpty().split(',', ' ', '\t').filter { it.isNotBlank() }.map {
            baseUrl(it) ?: throw IllegalArgumentException("PLAYD_URL: \"$it\" is not an address like http://192.168.1.20:8473")
        }.distinct()

    /** The phone app's pairing code for [base], or null when the phone cannot use it: the app only talks plain HTTP to a private IPv4 address. */
    fun pairQr(base: String, phoneToken: String, tailscale: String?): Qr.Code? {
        val m = URL.matchEntire(base) ?: return null
        val (scheme, host, port) = m.destructured
        if (scheme != "http" || PhonePair.lanHost(host) == null) return null
        return PhonePair.qr(host, if (port.isEmpty()) 80 else port.toInt(), phoneToken, tailscale)
    }

    /** The address a phone pairs with, as the panel shows it (host and port, never the token). */
    fun hostPort(base: String): String = base.substringAfter("://")

    /** The sign-in page with [code] filled in (`sign-in.ts` reads it, then removes it from the address). */
    fun signInLink(base: String, code: String): String = "$base/?code=" + io.github.robhannan.playtracker.core.setup.SignInCode.normalise(code)

    /** [code] as an SVG, black on white with the quiet zone, whatever the page's colours (a camera needs the contrast). */
    fun svg(code: Qr.Code): String {
        val n = code.size + 8
        val path = StringBuilder()
        for (y in 0 until code.size) {
            var x = 0
            while (x < code.size) {
                if (!code.dark(x, y)) { x++; continue }
                val start = x
                while (x < code.size && code.dark(x, y)) x++
                path.append('M').append(start + 4).append(' ').append(y + 4).append('h').append(x - start).append("v1h-").append(x - start).append('z')
            }
        }
        return """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 $n $n" shape-rendering="crispEdges" role="img" aria-label="QR code">""" +
            """<rect width="$n" height="$n" fill="#fff"/><path d="$path" fill="#000"/></svg>"""
    }

    internal const val CSS = ".qr{display:inline-block;width:240px;max-width:100%;margin:8px 0;border-radius:8px;overflow:hidden}.qr svg{display:block;width:100%;height:auto}" +
        ".server-log{max-height:24em;overflow:auto;white-space:pre-wrap;font-size:.8rem;margin:8px 0 0}"

    fun render(sb: StringBuilder, s: ServerStatus, now: Instant, zone: ZoneId) {
        val esc = Html::esc
        sb.append("<style>").append(CSS).append("</style><h3 id=\"server\">This server</h3><div class=\"cards\">")

        sb.append("<div class=\"card\"><h3>Address</h3>")
        if (s.urls.isEmpty()) {
            sb.append("<p class=\"muted\">Not set. Pairing and sign-in links use the address this browser opened.</p>")
                .append("<p class=\"muted small\">Set <code>PLAYD_URL</code> in the compose file (for example <code>http://192.168.1.20:8473</code>) so they always use the right one.</p>")
        } else {
            for (u in s.urls) sb.append("<p><a href=\"").append(esc(u)).append("/\">").append(esc(u)).append("</a></p>")
            sb.append("<p class=\"muted small\">From <code>PLAYD_URL</code>. Pairing and sign-in links use it.</p>")
        }
        sb.append("</div>")

        sb.append("<div class=\"card\"><h3>Collect runs</h3><p>Last started: ")
        if (s.lastRun == null) sb.append("<span class=\"muted\">not yet</span>")
        else sb.append(esc(Fmt.dateTime(s.lastRun, zone))).append(" <span class=\"muted\">(").append(esc(Fmt.ago(s.lastRun, now))).append(")</span>")
        sb.append("</p><p>Next: ").append(if (s.nextRun == null) "<span class=\"muted\">not booked</span>" else "about " + esc(Fmt.clock(s.nextRun, zone)))
        sb.append("</p><p class=\"muted small\">Every hour, plus a catch-up run after a sign-in or a saved key.</p></div>")

        sb.append("<div class=\"card\"><h3>Storage</h3><p>Observations stored: ").append(String.format(java.util.Locale.UK, "%,d", s.observations))
            .append("</p><p>Database: ").append(esc(megabytes(s.dbBytes))).append("</p><p class=\"muted small\">Back up the data volume, or let the Mac agent keep a copy.</p></div>")

        sb.append("<div class=\"card\" id=\"server-zone\"><h3>Time zone</h3><p>Days and weeks are counted in <strong>").append(esc(s.zone.id)).append("</strong>")
            .append(if (s.zoneFromSettings) " (chosen here)." else " (the machine's <code>TZ</code>).").append("</p>")
            .append("<form class=\"setup\" data-server-zone><label class=\"setup-field\"><span>Time zone</span><input name=\"zone\" list=\"zone-ids\" autocomplete=\"off\" ")
            .append("autocapitalize=\"off\" spellcheck=\"false\" placeholder=\"").append(esc(s.defaultZone.id)).append("\" value=\"").append(if (s.zoneFromSettings) esc(s.zone.id) else "").append("\"></label>")
            .append("<datalist id=\"zone-ids\">")
        for (id in zoneIds) sb.append("<option value=\"").append(id).append("\">")
        sb.append("</datalist><p class=\"muted small\">A name like Europe/Paris or America/New_York. Leave it empty to use the machine's (")
            .append(esc(s.defaultZone.id)).append("). Saving rebuilds every play day from the stored observations; Nintendo's days stay as Nintendo dated them.</p>")
            .append("<p><button type=\"submit\" class=\"signin-btn\">Save</button> <span class=\"setup-msg\" role=\"status\"></span></p></form></div>")

        sb.append("<div class=\"card\" id=\"server-devices\"><h3>Devices</h3><p>Sign another browser in, or pair the Playd phone app.</p>")
            .append("<p><button type=\"button\" class=\"signin-btn\" data-server-action=\"sign-in\">Sign in another device</button> ")
            .append("<button type=\"button\" class=\"signin-btn\" data-server-action=\"pair\">Pair a phone</button></p>")
            .append("<div data-server-qr hidden><div class=\"qr\" data-qr></div><p data-server-note></p></div>")
            .append("<p class=\"setup-msg\" data-server-msg role=\"status\"></p></div>")
        sb.append("</div>")

        sb.append("<details class=\"diagnostic\"><summary>Log</summary><pre class=\"server-log\">")
        sb.append(if (s.log.isEmpty()) "Nothing logged yet" else esc(s.log.asReversed().joinToString("\n")))
        sb.append("</pre><p class=\"muted small\">Newest first. <code>docker logs playd</code> has all of it.</p></details>")
    }

    /** The region ids offered in Settings (the tz database's areas and UTC), sorted. */
    private val zoneIds: List<String> by lazy {
        val areas = setOf("Africa", "America", "Antarctica", "Asia", "Atlantic", "Australia", "Europe", "Indian", "Pacific")
        (ZoneId.getAvailableZoneIds().filter { it.substringBefore('/') in areas && it.contains('/') } + "UTC").sorted()
    }

    internal fun megabytes(bytes: Long): String = String.format(java.util.Locale.UK, "%.1f MB", bytes / 1_000_000.0)
}
