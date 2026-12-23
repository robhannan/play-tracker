package io.github.robhannan.playtracker.core.host

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.LocalZone
import io.github.robhannan.playtracker.core.report.Qr
import io.github.robhannan.playtracker.core.report.ServerPanel
import io.github.robhannan.playtracker.core.report.ServerStatus
import io.github.robhannan.playtracker.core.setup.SignInCode
import org.json.JSONObject
import java.time.Instant

/**
 * The home server's Settings (WP15 step 6): its status for the page, and `POST /v1/server` (the cookie, same-origin and CSRF checks of every report
 * action). The body is `{"action":"sign-in"|"pair","origin":<the address the browser used>}`:
 * - `sign-in` makes a one-time code ([SignInCode], replacing any other) and answers it with a link that opens the sign-in page with it filled in, and
 *   that link as a QR code. The address is `PLAYD_URL`'s first, else the browser's.
 * - `pair` answers the phone app's pairing code ([io.github.robhannan.playtracker.core.report.PhonePair]) for the first address the phone can use
 *   (`PLAYD_URL`'s, then the browser's): plain HTTP to a private IPv4 address. It holds the phone-only token, never the receiver token.
 * - `time-zone` (`{"zone":"Europe/Paris"}`, or empty for the machine's) sets [LocalZone] and keeps it in Settings, then rebuilds the derived tables in it.
 * The log says which was made, never a code or token.
 */
object ServerActions {
    fun status(c: Host, info: ServerInfo): ServerStatus =
        ServerStatus(info.urls, info.lastRun(), info.nextRun(), c.db.observationCount(), info.dbBytes(), info.log(),
            LocalZone.current, LocalZone.parse(c.secrets.get(LocalZone.KEY)) != null, info.defaultZone)

    /** The zone at start: Settings' value when there is a valid one, else [ServerInfo.defaultZone] (the machine's `TZ`). */
    fun startZone(c: Host, info: ServerInfo) = LocalZone.parse(c.secrets.get(LocalZone.KEY)) ?: info.defaultZone

    /** [random] makes the sign-in code; the API suite passes a deterministic one. */
    fun handle(c: Host, info: ServerInfo, body: String, now: Instant, random: java.security.SecureRandom = java.security.SecureRandom()): String {
        val o = try { JSONObject(body) } catch (e: Exception) { throw InvalidObservation("bad request") }
        val origin = o.optString("origin").takeIf { it.isNotEmpty() }?.let(ServerPanel::baseUrl)
        return when (o.optString("action")) {
            "sign-in" -> {
                val base = info.urls.firstOrNull() ?: origin ?: throw InvalidObservation("This page's address can't be used in a link. Set PLAYD_URL.")
                val code = SignInCode.issue(store(c.secrets), now, random)
                val link = ServerPanel.signInLink(base, code)
                val qr = if (link.length <= Qr.capacity(Qr.MAX_VERSION)) ServerPanel.svg(Qr.encode(link)) else null
                Journal.log("settings: sign-in code made")
                JSONObject().put("code", code).put("link", link).put("svg", qr ?: JSONObject.NULL).put("minutes", SignInCode.VALID.toMinutes()).toString()
            }
            "pair" -> {
                val token = c.secrets.get(SecretStore.PHONE_TOKEN) ?: throw InvalidObservation("The phone token is not made yet. Try again in a moment.")
                val tailscale = c.secrets.get("tailscale.host")
                val (base, qr) = (info.urls + listOfNotNull(origin)).firstNotNullOfOrNull { b -> ServerPanel.pairQr(b, token, tailscale)?.let { b to it } }
                    ?: throw InvalidObservation(
                        "The phone app connects by this machine's home network address, like http://192.168.1.20:8473. " +
                            "Open Settings at that address, or add it to PLAYD_URL.",
                    )
                Journal.log("settings: phone pairing code shown")
                JSONObject().put("svg", ServerPanel.svg(qr)).put("address", ServerPanel.hostPort(base)).toString()
            }
            "time-zone" -> {
                val given = o.optString("zone").trim()
                val zone = if (given.isEmpty()) info.defaultZone
                    else LocalZone.parse(given) ?: throw InvalidObservation("Not a time zone name. Use one like Europe/Paris or America/New_York.")
                if (given.isEmpty()) c.secrets.remove(LocalZone.KEY) else c.secrets.put(LocalZone.KEY, zone.id)
                val changed = zone != LocalZone.current
                LocalZone.current = zone
                Journal.log("settings: time zone ${zone.id}" + (if (given.isEmpty()) " (the machine's)" else ""))
                // The derive signature carries the zone, so this rebuilds the play days in it (and does nothing when it did not change).
                val s = if (changed) DeriveRunner.runNow(c) else null
                JSONObject().put("zone", zone.id).put("rebuilt", s != null).toString()
            }
            else -> throw InvalidObservation("unknown action")
        }
    }

    private fun store(secrets: SecretStore) = object : SignInCode.Store {
        override fun get(key: String) = secrets.get(key)
        override fun put(key: String, value: String) = secrets.put(key, value)
        override fun remove(key: String) = secrets.remove(key)
    }
}
