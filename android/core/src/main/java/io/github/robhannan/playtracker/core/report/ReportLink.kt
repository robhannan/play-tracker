// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

object ReportLink {
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    // Only accept a full MagicDNS machine name. Never interpolate a free-form URL into a token link.
    fun tailscaleHost(value: String?): String? {
        val host = value?.trim()?.removeSuffix(".")?.lowercase() ?: return null
        val parts = host.split('.')
        return host.takeIf {
            parts.size == 4 && label.matches(parts[0]) && label.matches(parts[1]) && host.endsWith(".ts.net")
        }
    }

    /** Host is either a local IPv4 address or the result of [tailscaleHost]. */
    fun qr(host: String, port: Int, token: String): Qr.Code? {
        val link = "http://$host:$port/?t=$token"
        if (link.length > Qr.capacity(Qr.MAX_VERSION)) return null
        return Qr.encode(link)
    }
}
