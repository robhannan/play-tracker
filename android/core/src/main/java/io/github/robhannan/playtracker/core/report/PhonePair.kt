// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

/**
 * The pairing link for the Android phone app (WP14 part A), shown on the TV as a QR code and opened on the phone with its camera:
 * `playd-pair://pair?h=<LAN IPv4>&p=<port>[&ts=<MagicDNS name>]&t=<phone token>`.
 *
 * The token is the phone-only `phone.token` (4.5), never the receiver token. Hosts are a private IPv4 address and, optionally, the SHIELD's full
 * `.ts.net` name ([ReportLink.tailscaleHost]); both are checked here, so nothing free-form is put into the link and nothing needs percent-encoding.
 * The phone app parses the same shape (`phone/core/PairLink.kt`) and checks the same rules again.
 */
object PhonePair {
    const val SCHEME = "playd-pair"
    private val TOKEN = Regex("[0-9a-f]{64}")
    private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

    /** [ip] when it is a private (RFC 1918) or Tailscale (100.64.0.0/10) IPv4 address, else null. */
    fun lanHost(ip: String?): String? {
        val m = IPV4.matchEntire(ip?.trim() ?: return null) ?: return null
        val o = m.groupValues.drop(1).map { if (it.length > 1 && it.startsWith("0")) return null else it.toInt() }
        if (o.any { it > 255 }) return null
        val private = o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168) || (o[0] == 100 && o[1] in 64..127)
        return if (private) o.joinToString(".") else null
    }

    /** The link, or null when the LAN address, port or token is not valid. An invalid [tailscale] name is left out, not an error. */
    fun link(lan: String, port: Int, token: String, tailscale: String? = null): String? {
        val host = lanHost(lan) ?: return null
        if (port !in 1..65535 || !TOKEN.matches(token)) return null
        val ts = ReportLink.tailscaleHost(tailscale)
        return "$SCHEME://pair?h=$host&p=$port" + (if (ts != null) "&ts=$ts" else "") + "&t=$token"
    }

    /** The link as a QR code. A Tailscale name too long to fit is dropped (the phone then pairs on the LAN address only); null when even that does not fit. */
    fun qr(lan: String, port: Int, token: String, tailscale: String? = null): Qr.Code? {
        val max = Qr.capacity(Qr.MAX_VERSION)
        val l = listOfNotNull(link(lan, port, token, tailscale), link(lan, port, token)).firstOrNull { it.length <= max } ?: return null
        return Qr.encode(l)
    }
}
