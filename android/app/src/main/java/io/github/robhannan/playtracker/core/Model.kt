package io.github.robhannan.playtracker.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

enum class Kind {
    TOTAL, DAILY, SESSION, CONSOLE_ON, ALIAS, ASSIGN,

    /** A user's artwork choice (`POST /v1/art`), kept so a backup holds it; derive never reads it (see core/art/ArtDecision.kt). */
    ART,

    /** A manual story-completion decision (stage 1: data model only, see core/ach/StoryOverride.kt); derive never reads it. */
    STORY,

    /** Manual hide or restore decision for the source keys of a game. */
    VISIBILITY,

    /** A game's custom goals and progress on them (`POST /v1/goals`, see core/goals/Goals.kt); derive never reads it. */
    GOAL,

    /** The person's rating, favourite or bookmark of a game (`POST /v1/prefs`, see core/prefs/Prefs.kt); derive never reads it. */
    PREF,
    /** A title added to or removed from Start Playing, independent of play history. */
    WANT,

    /** A drop or restore in Continue Playing. */
    DROP,

    /** Historical play marked in Discover. */
    PLAYED;

    /** The lowercase name used in the database and on the wire. */
    val wire: String get() = name.lowercase()

    companion object {
        fun parse(s: String): Kind? = entries.firstOrNull { it.wire == s }
    }
}

/** A message safe to show: it names a field or position, never a value. */
class InvalidObservation(message: String) : IllegalArgumentException(message)

/** A failure in a source whose message is safe to store in `runs.error` and show on screen (no secrets, no URLs). */
class SourceException(message: String) : Exception(message)

data class Observation(
    val source: String,
    val kind: Kind,
    val observedAt: String,
    val sourceGameId: String?,
    val title: String?,
    val platform: String?,
    val payload: JSONObject,
    val dedupeKey: String?,
) {
    /** The receiver's wire shape (snake_case, kind lowercase). Absent optional fields are written as null. */
    fun toJson(): JSONObject = JSONObject().apply {
        put("source", source)
        put("kind", kind.wire)
        put("observed_at", observedAt)
        put("source_game_id", sourceGameId ?: JSONObject.NULL)
        put("title", title ?: JSONObject.NULL)
        put("platform", platform ?: JSONObject.NULL)
        put("payload", payload)
        put("dedupe_key", dedupeKey ?: JSONObject.NULL)
    }

    /**
     * The extra rules for what the receiver accepts: source `mac`, `tv` or `android` (the phone app, WP14), or `import:<name>` (name `[a-z0-9-]{1,32}`) with kind `total`
     * (a lifetime figure) or `daily` (a dated day of an import, kept out of tracked play, see derive/ImportDays.kt); and a dedupe key.
     */
    fun validateForReceiver() {
        if (kind == Kind.WANT || kind == Kind.DROP || kind == Kind.PLAYED) throw InvalidObservation("use the report to edit game lists")
        if (isImportSource(source)) {
            if (kind != Kind.TOTAL && kind != Kind.DAILY) throw InvalidObservation("an import source accepts only kind total or daily")
        } else if (source !in RECEIVER_SOURCES) throw InvalidObservation("source must be mac, tv, android or import:<name>")
        if (dedupeKey.isNullOrEmpty()) throw InvalidObservation("dedupe_key is required")
    }

    companion object {
        val RECEIVER_SOURCES = setOf("mac", "tv", "android")
        private val IMPORT_SOURCE = Regex("import:[a-z0-9-]{1,32}")

        /** `import:<name>`: a one-off import of a personal-data export or screen (4.2); the receiver accepts these as lifetime totals. */
        fun isImportSource(source: String): Boolean = IMPORT_SOURCE.matches(source)
        const val MAX_FIELD = 512
        const val MAX_KEY = 256
        const val MAX_PAYLOAD = 8 * 1024
        const val MAX_BATCH = 5000

        fun fromJson(o: JSONObject): Observation {
            val source = req(o, "source")
            val kindText = req(o, "kind")
            val kind = Kind.parse(kindText) ?: throw InvalidObservation("kind is not recognised")
            val observedAt = req(o, "observed_at")
            try {
                Instant.parse(observedAt)
            } catch (e: DateTimeParseException) {
                throw InvalidObservation("observed_at must be an ISO-8601 UTC time")
            }
            val payload = o.opt("payload") as? JSONObject ?: throw InvalidObservation("payload must be an object")
            if (payload.toString().length > MAX_PAYLOAD) throw InvalidObservation("payload is too large")
            val key = opt(o, "dedupe_key")
            if (key != null && (key.isEmpty() || key.length > MAX_KEY)) throw InvalidObservation("dedupe_key has a bad length")
            return Observation(source, kind, observedAt, opt(o, "source_game_id"), opt(o, "title"), opt(o, "platform"), payload, key)
        }

        /** Parses a JSON array body. Throws [InvalidObservation] naming the position of the first bad element. */
        fun parseArray(text: String, forReceiver: Boolean): List<Observation> {
            val arr = try {
                JSONArray(text)
            } catch (e: JSONException) {
                throw InvalidObservation("body is not a JSON array")
            }
            if (arr.length() > MAX_BATCH) throw InvalidObservation("too many observations")
            return List(arr.length()) { i ->
                try {
                    val o = arr.opt(i) as? JSONObject ?: throw InvalidObservation("not an object")
                    fromJson(o).also { if (forReceiver) it.validateForReceiver() }
                } catch (e: InvalidObservation) {
                    throw InvalidObservation("observation $i: ${e.message}")
                }
            }
        }

        /** Every source the app stores (4.2); `POST /v1/restore` accepts these and `import:<name>` with any kind, as a backup holds them. */
        val RESTORE_SOURCES = setOf("psn", "xbox", "steam", "ea", "nintendo", "mac", "tv", "android", "gpg", "manual")

        /**
         * A backup chunk for `POST /v1/restore`: a JSON array of rows as `GET /v1/export` writes them (the `id` is ignored: rows get new ids in the
         * order given). Same field validation as the receiver, any stored kind, any stored source; a row without a dedupe_key gets
         * [Export.restoreKey], so a repeated restore stays a no-op.
         */
        fun parseRestore(text: String): List<Observation> =
            parseArray(text, forReceiver = false).mapIndexed { i, o ->
                if (o.source !in RESTORE_SOURCES && !isImportSource(o.source)) throw InvalidObservation("observation $i: source is not recognised")
                if (o.dedupeKey == null) o.copy(dedupeKey = Export.restoreKey(o)) else o
            }

        fun toJsonArray(list: List<Observation>): JSONArray = JSONArray().also { a -> list.forEach { a.put(it.toJson()) } }

        private fun req(o: JSONObject, key: String): String {
            val v = opt(o, key)
            if (v.isNullOrEmpty()) throw InvalidObservation("$key is required")
            return v
        }

        /** A string or JSON null/absent; anything else (a number, an object) is rejected rather than coerced. */
        private fun opt(o: JSONObject, key: String): String? {
            if (!o.has(key) || o.isNull(key)) return null
            val v = o.opt(key) as? String ?: throw InvalidObservation("$key must be a string")
            if (v.length > MAX_FIELD) throw InvalidObservation("$key is too long")
            return v
        }
    }
}

/** ISO-8601 UTC at second precision, as stored in the database. */
fun Instant.iso(): String = truncatedTo(ChronoUnit.SECONDS).toString()

data class IngestResult(val stored: Int, val duplicates: Int)

/** Secrets as a source sees them. The Keystore-backed implementation is android/Secrets.kt. */
interface Secrets {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

/** [art] collects the artwork URLs the source saw this run; the job stores them (in the `art` table, never as observations) once the source's own commit succeeds. */
class SourceContext(
    val http: Http, val secrets: Secrets, val log: (String) -> Unit, val now: () -> Instant,
    val art: io.github.robhannan.playtracker.core.art.ArtSink = io.github.robhannan.playtracker.core.art.ArtSink(),
    /** Achievement rows the source saw without an extra request (Xbox), and the PSN hand-over for the trophy phase; stored by the job after the source's commit. */
    val ach: io.github.robhannan.playtracker.core.ach.AchSink = io.github.robhannan.playtracker.core.ach.AchSink(),
)

interface RemoteSource {
    val name: String

    /** Fetch and return new observations, and the state to keep for next time. Must not touch the database. */
    fun collect(ctx: SourceContext, state: JSONObject?): Pair<List<Observation>, JSONObject>
}
