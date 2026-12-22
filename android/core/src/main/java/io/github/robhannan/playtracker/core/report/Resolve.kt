package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.art.SgdbId
import io.github.robhannan.playtracker.core.art.ImageChoice
import io.github.robhannan.playtracker.core.igdb.IgdbId
import io.github.robhannan.playtracker.core.igdb.IgdbRef
import io.github.robhannan.playtracker.core.iso
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

/** A game's id in a source (Steam appid, PSN titleId, Mac bundle id), as the page and the alias payloads name it. */
data class KeyRef(val source: String, val sourceGameId: String) {
    /** Some launcher labels are abbreviated. Use the catalogue title for artwork and metadata searches only. */
    fun catalogueTitle(label: String): String =
        if (source == "android" && sourceGameId == "jp.pokemon.pokemontcgp") "Pokémon Trading Card Game Pocket" else label

    fun toJson(): JSONObject = JSONObject().put("source", source).put("source_game_id", sourceGameId)
}

/** What the user asked for on the page (the body of `POST /v1/resolve`). */
sealed class ResolveAction {
    /** Join the games of keys [a] and [b]. */
    data class Merge(val a: KeyRef, val b: KeyRef) : ResolveAction()

    /**
     * Detach [keys] from their games. With [together] (the default) the detached keys are joined to each other, so a PSN concept
     * cluster that was merged by name with a Steam game leaves as one game instead of shattering into one game per titleId.
     */
    data class Split(val keys: List<KeyRef>, val together: Boolean) : ResolveAction()

    /** The game [a] belongs to takes its name from [a] (the "primary" key of a merged game). Reset on [a] forgets it. */
    data class Primary(val a: KeyRef) : ResolveAction()

    /** Forget the user's earlier merges, splits and primary choices of [keys]; the automatic rules apply again (this is the undo). */
    data class Reset(val keys: List<KeyRef>) : ResolveAction()

    data class Visibility(val keys: List<KeyRef>, val hidden: Boolean) : ResolveAction()

    /** Name the game of an unknown-game interval (WP8): the console [device] interval that began at [start]. */
    data class Assign(val device: String, val start: String, val game: KeyRef) : ResolveAction()
}

/**
 * `POST /v1/resolve`: parsing and validating the body, and turning it into `alias`, `assign` or `visibility` observations (4.2). No `android.*`.
 *
 * Body: one JSON object, or an array of up to [MAX_ACTIONS], each with an `action`:
 *  - `{"action":"merge","a":KEY,"b":KEY}`
 *  - `{"action":"split","keys":[KEY,...],"together":true}` (or `"a":KEY` for one key)
 *  - `{"action":"primary","a":KEY}`
 *  - `{"action":"reset","keys":[KEY,...]}`
 *  - `{"action":"hide"|"restore","keys":[KEY,...]}`
 *  - `{"action":"assign","interval":{"device":"PS5","start":"...Z"},"game":KEY}`
 * where KEY is `{"source":"psn","source_game_id":"PPSA…"}`.
 */
object Resolve {
    const val MAX_ACTIONS = 32
    const val MAX_KEYS = 64
    const val MAX_PART = 200

    fun parse(text: String): List<ResolveAction> {
        val t = text.trim()
        val items: List<Any?> = try {
            if (t.startsWith("[")) JSONArray(t).let { a -> List(a.length()) { a.opt(it) } } else listOf(JSONObject(t))
        } catch (e: JSONException) {
            throw InvalidObservation("body is not JSON")
        }
        if (items.isEmpty() || items.size > MAX_ACTIONS) throw InvalidObservation("between 1 and $MAX_ACTIONS actions")
        return items.mapIndexed { i, it ->
            try {
                one(it as? JSONObject ?: throw InvalidObservation("not an object"))
            } catch (e: InvalidObservation) {
                throw InvalidObservation("action $i: ${e.message}")
            }
        }
    }

    private fun one(o: JSONObject): ResolveAction = when (o.opt("action")) {
        "merge" -> {
            val a = key(o.opt("a"), "a"); val b = key(o.opt("b"), "b")
            if (a == b) throw InvalidObservation("a and b are the same game key")
            ResolveAction.Merge(a, b)
        }
        "split" -> ResolveAction.Split(keys(o), o.opt("together") != false)
        "primary" -> ResolveAction.Primary(key(o.opt("a"), "a"))
        "reset" -> ResolveAction.Reset(keys(o))
        "hide", "restore" -> ResolveAction.Visibility(keys(o), o.getString("action") == "hide")
        "assign" -> {
            val iv = o.opt("interval") as? JSONObject ?: throw InvalidObservation("interval must be an object")
            val device = (iv.opt("device") as? String)?.trim()
            if (device.isNullOrEmpty() || device.length > 32) throw InvalidObservation("interval.device is required")
            val start = iv.opt("start") as? String ?: throw InvalidObservation("interval.start is required")
            try { Instant.parse(start) } catch (e: DateTimeParseException) { throw InvalidObservation("interval.start must be an ISO-8601 UTC time") }
            ResolveAction.Assign(device, start, key(o.opt("game"), "game"))
        }
        else -> throw InvalidObservation("action must be merge, split, primary, reset, hide, restore or assign")
    }

    /**
     * `POST /v1/art`: `{"use":"platform"|"sgdb","keys":[KEY,...]}`. "platform" makes the game (all those keys) use the platforms' images instead of the
     * SteamGridDB match; "sgdb" undoes that. Not an observation (artwork is not play data), so it has its own small parser.
     */
    data class ArtChoice(val keys: List<KeyRef>, val usePlatform: Boolean, val sgdbId: Long? = null, val igdb: IgdbRef? = null, val imageChoice: ImageChoice? = null)

    /**
     * `use: "sgdb"` may carry `sgdbId`: the SteamGridDB game the user says this game is (a positive integer of at most 10 digits; a string of digits or a
     * steamgriddb.com/game/ID address is accepted too and parsed by [SgdbId]). Anything else, or an id together with `use: "platform"`, is a 400.
     */
    fun parseArt(text: String): ArtChoice {
        val o = try { JSONObject(text.trim()) } catch (e: JSONException) { throw InvalidObservation("body is not JSON") }
        val use = o.opt("use") as? String
        if (use == "thumbnail" || use == "image") {
            val image = ImageChoice.parse(o) ?: throw InvalidObservation("Invalid artwork selection")
            return ArtChoice(keys(o), false, imageChoice = image)
        }
        if (use != "platform" && use != "sgdb" && use != "igdb") throw InvalidObservation("use must be platform, sgdb, igdb or image")
        if (use == "igdb") {
            // `use: "igdb"` pins the game's IGDB id: a number, a string of digits, or an igdb.com/games/<slug> address (looked up by the next phase run).
            if (o.has("sgdbId")) throw InvalidObservation("sgdbId needs use sgdb")
            val ref = when (val v = o.opt("igdbId")) {
                is Int -> IgdbId.fromLong(v.toLong())?.let { IgdbRef.Id(it) }
                is Long -> IgdbId.fromLong(v)?.let { IgdbRef.Id(it) }
                is String -> IgdbId.parse(v)
                else -> null
            } ?: throw InvalidObservation("igdbId must be a positive whole number of at most ${IgdbId.MAX_DIGITS} digits or an igdb.com/games/ address")
            return ArtChoice(keys(o), false, null, ref)
        }
        if (o.has("igdbId")) throw InvalidObservation("igdbId needs use igdb")
        var id: Long? = null
        if (o.has("sgdbId")) {
            if (use != "sgdb") throw InvalidObservation("sgdbId needs use sgdb")
            id = when (val v = o.opt("sgdbId")) {
                is Int -> SgdbId.fromLong(v.toLong())
                is Long -> SgdbId.fromLong(v)
                is String -> SgdbId.parse(v)
                else -> null
            } ?: throw InvalidObservation("sgdbId must be a positive whole number of at most ${SgdbId.MAX_DIGITS} digits")
        }
        return ArtChoice(keys(o), use == "platform", id)
    }

    private fun keys(o: JSONObject): List<KeyRef> {
        val arr = o.opt("keys")
        val list = when {
            arr is JSONArray -> List(arr.length()) { key(arr.opt(it), "keys[$it]") }
            o.has("a") -> listOf(key(o.opt("a"), "a"))
            else -> throw InvalidObservation("keys is required")
        }
        if (list.isEmpty() || list.size > MAX_KEYS) throw InvalidObservation("between 1 and $MAX_KEYS keys")
        return list.distinct()
    }

    private fun key(v: Any?, what: String): KeyRef {
        val j = v as? JSONObject ?: throw InvalidObservation("$what must be a game key object")
        val s = j.opt("source") as? String
        val id = j.opt("source_game_id") as? String
        if (s.isNullOrEmpty() || id.isNullOrEmpty() || s.length > MAX_PART || id.length > MAX_PART) throw InvalidObservation("$what needs source and source_game_id")
        return KeyRef(s, id)
    }

    /**
     * The observations to store. Each gets a time one second after the one before, starting at [startAt], and the caller passes a
     * [startAt] later than every decision already stored: derive applies decisions in `observed_at` order, so the order of the
     * list (a split before the merges that re-join its keys) and the order of requests are kept. Unknown keys are rejected
     * (derive would ignore them silently, so the page would look as if nothing happened).
     */
    fun toObservations(
        actions: List<ResolveAction>, startAt: Instant, isKnown: (KeyRef) -> Boolean, newId: () -> String = { UUID.randomUUID().toString() },
        isHidden: (KeyRef) -> Boolean = { false }, gameName: (KeyRef) -> String? = { null },
    ): List<Observation> {
        val out = ArrayList<Observation>()
        fun add(kind: Kind, payload: JSONObject, title: String? = null) {
            out.add(Observation("manual", kind, startAt.plusSeconds(out.size.toLong()).iso(), null, title, null, payload, "resolve:${newId()}"))
        }
        fun known(k: KeyRef) { if (!isKnown(k)) throw InvalidObservation("unknown game key") }
        for (a in actions) when (a) {
            is ResolveAction.Merge -> {
                known(a.a); known(a.b)
                add(Kind.ALIAS, JSONObject().put("action", "merge").put("a", a.a.toJson()).put("b", a.b.toJson()))
            }
            is ResolveAction.Split -> {
                a.keys.forEach(::known)
                a.keys.forEach { add(Kind.ALIAS, JSONObject().put("action", "split").put("a", it.toJson())) }
                if (a.together) a.keys.drop(1).forEach { add(Kind.ALIAS, JSONObject().put("action", "merge").put("a", a.keys[0].toJson()).put("b", it.toJson())) }
            }
            is ResolveAction.Primary -> {
                known(a.a)
                add(Kind.ALIAS, JSONObject().put("action", "primary").put("a", a.a.toJson()))
            }
            is ResolveAction.Reset -> {
                a.keys.forEach(::known)
                a.keys.forEach { add(Kind.ALIAS, JSONObject().put("action", "reset").put("a", it.toJson())) }
            }
            is ResolveAction.Visibility -> {
                if (a.hidden) a.keys.forEach(::known)
                else if (!a.keys.all(isHidden)) throw InvalidObservation("game is not hidden")
                val keys = JSONArray().apply { a.keys.forEach { put(it.toJson()) } }
                val payload = JSONObject().put("hidden", a.hidden).put("keys", keys)
                if (payload.toString().length > Observation.MAX_PAYLOAD) throw InvalidObservation("too many game keys")
                add(Kind.VISIBILITY, payload, if (a.hidden) gameName(a.keys.first()) else null)
            }
            is ResolveAction.Assign -> {
                known(a.game)
                add(Kind.ASSIGN, JSONObject().put("interval", JSONObject().put("device", a.device).put("start", a.start)).put("game", a.game.toJson()))
            }
        }
        return out
    }
}
