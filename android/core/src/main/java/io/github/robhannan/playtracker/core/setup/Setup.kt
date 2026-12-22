// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.setup

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.report.ReportLink
import org.json.JSONException
import org.json.JSONObject

/**
 * Settings, "Accounts and keys": the integrations' setup values, saved from the report (`POST /v1/setup`) into the Keystore store under the same keys
 * `tools/push-secret` uses. A plain value (Steam ID, IGDB client id, Tailscale name) is shown in full; a secret is shown only as its last four
 * characters ([mask], the user's choice on 2026-12-21) and is never sent back whole. Each value is checked against its own shape before it is kept.
 */
object Setup {
    class Field(
        val key: String,
        val label: String,
        val secret: Boolean,
        /** Where the value comes from, shown under the field. */
        val hint: String,
        private val check: (String) -> String?,
        /** What the error says when [check] refuses a value. */
        val shape: String,
    ) {
        /** The value to keep, or null when it is not this field's shape. */
        fun normalise(raw: String): String? = check(raw.trim())
    }

    class Integration(
        val id: String,
        val name: String,
        /** The `runs` source whose last run tells whether the values work; null when nothing runs with them. */
        val source: String?,
        val fields: List<Field>,
        val note: String? = null,
    )

    private fun re(r: String): (String) -> String? { val rx = Regex(r); return { v -> v.takeIf { rx.matches(it) } } }
    /** Printable ASCII without spaces, 8 to 512 characters: keys and tokens whose exact format is not documented. */
    private val TOKEN = re("""[!-~]{8,512}""")

    const val STEAM_ID = "steam.id"

    val INTEGRATIONS: List<Integration> = listOf(
        Integration("steam", "Steam", "steam", listOf(
            Field(STEAM_ID, "SteamID64", false, "17 digits starting 7656119: your profile's number (steamid.io finds it). The profile's Game details must be Public.",
                re("""7656119\d{10}"""), "17 digits starting 7656119"),
            Field("steam.apikey", "Web API key", true, "steamcommunity.com/dev/apikey", re("""[0-9A-Fa-f]{32}"""), "32 hexadecimal characters"),
        )),
        Integration("psn", "PlayStation", "psn", listOf(
            Field("psn.npsso", "NPSSO", true, "Sign in at playstation.com, then copy the npsso value shown at ca.account.sony.com/api/v1/ssocookie. Saving it replaces the stored refresh token.",
                re("""[A-Za-z0-9]{64}"""), "64 letters and digits"),
        )),
        Integration("xbox", "Xbox", "xbox", listOf(
            Field("xbox.openxbl", "OpenXBL API key", true, "Sign in at xbl.io with your Xbox account and create an API key.", TOKEN, "8 to 512 characters without spaces"),
        )),
        Integration("nintendo", "Nintendo", "nintendo", emptyList(),
            note = "Sign in with your Nintendo Account (the Parental Controls app's sign-in). Nintendo's page ends on a Select this account button: copy that button's link and paste it here."),
        Integration("igdb", "IGDB game details", "igdb", listOf(
            Field("igdb.clientid", "Twitch client ID", false, "An application at dev.twitch.tv/console (category: Application Integration).", re("""[A-Za-z0-9]{20,64}"""), "20 to 64 letters and digits"),
            Field("igdb.secret", "Twitch client secret", true, "The same application's secret. Saving either value makes the app fetch a new IGDB token.", re("""[A-Za-z0-9]{20,64}"""), "20 to 64 letters and digits"),
        )),
        Integration("sgdb", "SteamGridDB artwork", "sgdb", listOf(
            Field("steamgriddb.apikey", "API key", true, "steamgriddb.com/profile/preferences/api. Without it artwork comes from the platforms only.", re("""[A-Za-z0-9]{16,128}"""), "16 to 128 letters and digits"),
        )),
        Integration("tailscale", "Tailscale", null, listOf(
            Field("tailscale.host", "Tailscale name", false, "The full MagicDNS name of the machine Playd runs on, from the Tailscale admin console, like playd.tail1234.ts.net. Used for the Tailscale link and phone pairing.",
                { ReportLink.tailscaleHost(it) }, "a name like playd.tail1234.ts.net"),
        )),
    )

    private val FIELDS: Map<String, Field> = INTEGRATIONS.flatMap { it.fields }.associateBy { it.key }

    /** Every key Settings shows, including the ones set by a sign-in rather than a field (their status shows, masked). */
    val SHOWN_KEYS: Set<String> = FIELDS.keys + NintendoSignIn.KEY

    fun field(key: String): Field? = FIELDS[key]

    /** A secret as Settings shows it: the last four characters, or only dots when it is too short for that to be safe. */
    fun mask(value: String): String = if (value.length >= 16) "••••" + value.takeLast(4) else "••••"

    /** What the page may hold for [key]: a plain value in full, a secret [mask]ed, null when nothing is stored. */
    fun shown(key: String, stored: String?): String? {
        val v = stored?.takeIf { it.isNotEmpty() } ?: return null
        return if (FIELDS[key]?.secret == false) v else mask(v)
    }

    /** Stored keys that a new value for [key] makes stale, removed with it: the PSN refresh token, the IGDB access token. */
    fun clears(key: String): List<String> = when (key) {
        "psn.npsso" -> listOf("psn.refresh")
        "igdb.clientid", "igdb.secret" -> listOf("igdb.token", "igdb.token.expires")
        else -> emptyList()
    }

    class Change(val field: Field, val value: String)

    /** `{"key":"…","value":"…"}`: a known field and a value of its shape. The value is never quoted in an error. */
    fun parse(body: String): Change {
        val o = try { JSONObject(body) } catch (_: JSONException) { throw InvalidObservation("body must be a JSON object") }
        if (o.length() != 2) throw InvalidObservation("expected key and value")
        val field = FIELDS[o.opt("key") as? String ?: ""] ?: throw InvalidObservation("unknown setting")
        val raw = o.opt("value") as? String ?: throw InvalidObservation("value must be a string")
        val value = field.normalise(raw) ?: throw InvalidObservation("${field.label} must be ${field.shape}")
        return Change(field, value)
    }
}

/** Where the setup values live: the Keystore store on the SHIELD, a map in tests. */
interface SetupStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

/**
 * The two Settings routes on plain inputs, so they are tested on the Mac. [save] keeps one value (`POST /v1/setup`); [nintendo] runs the Nintendo
 * sign-in (`POST /v1/setup/nintendo`): `{"action":"start"}` answers the authorize address, `{"action":"finish","link":"npf…://auth#…"}` exchanges the
 * code and keeps the session token. Answers are JSON for the page and hold only [Setup.shown] values. [changed] hears the key of each value kept.
 */
class SetupActions(
    private val store: SetupStore,
    private val http: io.github.robhannan.playtracker.core.Http,
    private val now: () -> java.time.Instant,
    private val random: java.security.SecureRandom = java.security.SecureRandom(),
    private val changed: (String) -> Unit = {},
) {
    @Volatile private var pending: NintendoSignIn.Pending? = null

    fun save(body: String): String {
        val c = Setup.parse(body)
        store.put(c.field.key, c.value)
        Setup.clears(c.field.key).forEach(store::remove)
        changed(c.field.key)
        return JSONObject().put("stored", 1).put("key", c.field.key).put("shown", Setup.shown(c.field.key, c.value)).toString()
    }

    fun nintendo(body: String): String {
        val o = try { JSONObject(body) } catch (_: JSONException) { throw InvalidObservation("body must be a JSON object") }
        return when (o.opt("action")) {
            "start" -> {
                val p = NintendoSignIn.start(random, now())
                pending = p
                JSONObject().put("url", p.url).toString()
            }
            "finish" -> {
                val p = pending ?: throw InvalidObservation("No Nintendo sign-in is waiting: start it again")
                val link = o.opt("link") as? String ?: throw InvalidObservation("Paste the Select this account link")
                val code = NintendoSignIn.code(link, p, now())
                val token = NintendoSignIn.exchange(http, code, p.verifier)
                pending = null
                store.put(NintendoSignIn.KEY, token)
                changed(NintendoSignIn.KEY)
                JSONObject().put("stored", 1).put("key", NintendoSignIn.KEY).put("shown", Setup.shown(NintendoSignIn.KEY, token)).toString()
            }
            else -> throw InvalidObservation("unknown action")
        }
    }
}
