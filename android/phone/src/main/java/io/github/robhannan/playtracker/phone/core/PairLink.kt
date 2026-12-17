package io.github.robhannan.playtracker.phone.core

import java.net.URI

/**
 * The receiver and the phone-only token the phone sends with (WP14 A6). [urls] are tried in order: the LAN address first, then the SHIELD's
 * Tailscale name when the pairing link had one. Kept only in the Keystore-encrypted store (`android/SecretStore.kt`), never logged.
 */
data class Pairing(val urls: List<String>, val token: String) {
    /** What the screen shows: the receivers' host and port, never the token. */
    fun describe(): String = urls.joinToString(" or ") { it.removePrefix("http://") }

    fun toStored(): String = org.json.JSONObject().put("urls", org.json.JSONArray(urls)).put("token", token).toString()

    companion object {
        fun fromStored(text: String?): Pairing? = try {
            val o = org.json.JSONObject(text ?: return null)
            val a = o.optJSONArray("urls") ?: return null
            val urls = (0 until a.length()).mapNotNull { a.opt(it) as? String }.filter { PairLink.receiverUrl(it) == it }
            val t = o.optStr("token")
            if (urls.isEmpty() || t == null || !PairLink.TOKEN.matches(t)) null else Pairing(urls, t)
        } catch (e: org.json.JSONException) {
            null
        }
    }
}

/**
 * Parses the pairing link the SHIELD shows as a QR code (`core/report/PhonePair.kt` in the SHIELD app):
 * `playd-pair://pair?h=<private IPv4>&p=<port>[&ts=<name>.<tailnet>.ts.net]&t=<64 hex>`. The same rules are checked again here, so a link from
 * anywhere else can only ever point the phone at a private address or a Tailscale name, over plain HTTP on the given port.
 */
object PairLink {
    const val SCHEME = "playd-pair"
    val TOKEN = Regex("[0-9a-f]{64}")
    private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")
    private val LABEL = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    /** A private (RFC 1918) or Tailscale (100.64.0.0/10) IPv4 address. */
    fun isPrivateIpv4(h: String): Boolean {
        val m = IPV4.matchEntire(h) ?: return false
        val o = m.groupValues.drop(1).map { if (it.length > 1 && it.startsWith("0")) return false else it.toInt() }
        if (o.any { it > 255 }) return false
        return o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168) || (o[0] == 100 && o[1] in 64..127)
    }

    /** A full MagicDNS machine name: exactly four labels ending `.ts.net` (as the SHIELD's `ReportLink.tailscaleHost`). */
    fun isTailscaleName(h: String): Boolean {
        val parts = h.split('.')
        return parts.size == 4 && h.endsWith(".ts.net") && LABEL.matches(parts[0]) && LABEL.matches(parts[1])
    }

    /** `http://host:port` when [url] is exactly that with an allowed host, else null. */
    fun receiverUrl(url: String): String? {
        val m = Regex("""http://([a-z0-9.-]+):(\d{1,5})""").matchEntire(url) ?: return null
        val port = m.groupValues[2].toInt()
        val h = m.groupValues[1]
        if (port !in 1..65535 || m.groupValues[2].startsWith("0")) return null
        return if (isPrivateIpv4(h) || isTailscaleName(h)) url else null
    }

    /** The pairing in [link], or null when it is not a valid pairing link. */
    fun parse(link: String): Pairing? {
        val uri = try { URI(link.trim()) } catch (e: Exception) { return null }
        if (uri.scheme != SCHEME || uri.rawAuthority != "pair" || !(uri.rawPath.isNullOrEmpty()) || uri.rawFragment != null) return null
        val q = uri.rawQuery ?: return null
        val params = HashMap<String, String>()
        for (part in q.split('&')) {
            val i = part.indexOf('=')
            if (i <= 0) return null
            val k = part.substring(0, i)
            if (k in params) return null
            params[k] = part.substring(i + 1)
        }
        if (!params.keys.all { it in setOf("h", "p", "ts", "t") }) return null
        val h = params["h"] ?: return null
        val p = params["p"]?.takeIf { Regex("[1-9][0-9]{0,4}").matches(it) }?.toInt()?.takeIf { it in 1..65535 } ?: return null
        val t = params["t"]?.takeIf { TOKEN.matches(it) } ?: return null
        if (!isPrivateIpv4(h)) return null
        val urls = mutableListOf("http://$h:$p")
        params["ts"]?.let { ts -> if (!isTailscaleName(ts)) return null; urls.add("http://$ts:$p") }
        return Pairing(urls, t)
    }
}
