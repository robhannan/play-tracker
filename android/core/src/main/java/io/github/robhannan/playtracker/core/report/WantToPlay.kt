// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.SgdbGameIn
import io.github.robhannan.playtracker.core.art.SgdbMatchRow
import io.github.robhannan.playtracker.core.art.SgdbRoleRow
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.igdb.IgdbApi
import io.github.robhannan.playtracker.core.igdb.IgdbCandidate
import io.github.robhannan.playtracker.core.igdb.IgdbId
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.iso
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID

/** A title can be saved before any platform has supplied an id. Never create a play record for it. */
data class WantToPlay(
    val title: String, val add: Boolean = true, val igdbId: Long? = null,
    val coverId: String? = null, val year: Int? = null,
) {
    fun payload(): JSONObject = JSONObject().put("title", title).put("add", add)
        .put("igdbId", igdbId).put("coverId", coverId).put("year", year)

    fun observation(at: Instant, id: String = UUID.randomUUID().toString()) = Observation("manual", Kind.WANT, at.iso(), null, null, null, payload(), "want:$id")

    // A report address and artwork cache key only. Never add this key to game_aliases or the user's play history.
    val pageKey: KeyRef get() = KeyRef(PAGE_SOURCE, igdbId?.toString() ?: plainId(title))

    fun artworkInput(steamUrl: String?, match: SgdbMatchRow?, roles: Map<ArtRole, SgdbRoleRow>): SgdbGameIn {
        val appId = steamUrl?.let { steamApp.find(it)?.groupValues?.get(1) }
        return SgdbGameIn(pageKey, title, appId, null, match, roles, scope = SgdbGameIn.Scope.SAVED, releaseYear = year)
    }

    fun detail(now: Instant, metadata: IgdbDetail?, art: GameArt = GameArt()) = GameDetail(
        now, ReportGame(0, title, emptyList()), emptyList(), emptyList(), emptyList(), 0, emptyList(),
        art = art.copy(poster = art.poster ?: cover, backdrop = art.backdrop ?: art.poster ?: cover, igdbId = igdbId, attention = null), igdb = metadata, wanted = this,
    )

    val cover: ArtRef? get() = coverId?.takeIf(IgdbMeta.imageId::matches)?.let {
        IgdbCover.ref(it)
    }

    /** Insert immediately before another saved game, or at the end when before is null. */
    data class Move(val move: String, val before: String?) {
        fun observation(entries: List<WantToPlay>, at: Instant, id: String = UUID.randomUUID().toString()): Observation {
            val ids = entries.map { it.pageKey.sourceGameId }
            if (move !in ids || (before != null && before !in ids)) throw InvalidObservation("List changed. Refresh and try again.")
            val payload = JSONObject().put("move", move).put("before", before ?: JSONObject.NULL)
            return Observation("manual", Kind.WANT, at.iso(), null, null, null, payload, "want:$id")
        }

        companion object {
            fun parseBody(body: String) = parse(bodyObject(body)) ?: throw InvalidObservation("Invalid Start Playing move.")

            fun parse(json: JSONObject): Move? {
                val move = json.opt("move") as? String ?: return null
                val before = if (json.opt("before") === JSONObject.NULL) null else json.opt("before") as? String ?: return null
                if (move.isBlank() || before?.isBlank() == true || move == before) return null
                return Move(move, before)
            }
        }
    }

    companion object {
        const val PAGE_SOURCE = "start"
        const val MAX_TITLE = Observation.MAX_FIELD
        private val steamApp = Regex("""^https?://store\.steampowered\.com/app/([0-9]+)(?:[/?#]|$)""")
        private val spaces = Regex("\\s+")
        private fun plainId(title: String) = UUID.nameUUIDFromBytes(key(title).toByteArray()).toString()
        fun key(title: String) = title.trim().replace(spaces, " ").lowercase()

        /**
         * "Coming 2027", "Coming Mar" or "Date TBA" while a saved pick is unreleased; null once out or when unknown. [releases] maps each IGDB id with stored
         * details to its first release (UTC epoch seconds, null when IGDB has no date). IGDB stores a year- or quarter-only date as that period's last day, so a
         * later year shows only the year and this year only the month. Before details arrive, the search pick's year decides: a pick IGDB gave no year had no date.
         */
        fun upcoming(entry: WantToPlay, releases: Map<Long, Long?>, today: LocalDate): String? {
            val id = entry.igdbId ?: return null
            if (id !in releases) return when (val year = entry.year) { null -> "Date TBA"; in (today.year + 1)..9999 -> "Coming $year"; else -> null }
            val date = Instant.ofEpochSecond(releases[id] ?: return "Date TBA").atZone(ZoneOffset.UTC).toLocalDate()
            return when {
                !date.isAfter(today) -> null
                date.year > today.year -> "Coming ${date.year}"
                else -> "Coming " + date.month.getDisplayName(TextStyle.SHORT, Locale.UK)
            }
        }

        private fun bodyObject(body: String) = try { JSONObject(body) } catch (_: JSONException) { throw InvalidObservation("expected a JSON object") }

        fun searchTerm(body: String): String {
            val title = bodyObject(body).opt("title") as? String ?: throw InvalidObservation("Enter a game title.")
            if (title.length > MAX_TITLE || title.any { it.isISOControl() }) throw InvalidObservation("Invalid game title.")
            return IgdbApi.cleanTerm(title).ifEmpty { throw InvalidObservation("Enter a game title.") }
        }

        fun fromHit(hit: IgdbCandidate) = WantToPlay(hit.name, true, hit.id, hit.coverId, hit.year)

        fun parseBody(body: String): WantToPlay = parse(bodyObject(body)) ?: throw InvalidObservation("Invalid game title or IGDB selection.")

        private fun parse(json: JSONObject): WantToPlay? {
            val title = (json.opt("title") as? String)?.trim()?.replace(spaces, " ") ?: return null
            if (title.length !in 1..MAX_TITLE || title.any { it.isISOControl() }) return null
            val id = if (json.has("igdbId")) json.opt("igdbId").toString().toLongOrNull()?.let(IgdbId::fromLong) ?: return null else null
            if (id == null && (json.has("coverId") || json.has("year"))) return null
            val cover = if (json.has("coverId")) (json.opt("coverId") as? String)?.takeIf(IgdbMeta.imageId::matches) ?: return null else null
            val year = if (json.has("year")) json.opt("year").toString().toIntOrNull()?.takeIf { it in 1000..9999 } ?: return null else null
            return WantToPlay(title, json.opt("add") as? Boolean ?: return null, id, cover, year)
        }

        /** A search pick upgrades a plain title. Different IGDB editions can coexist. */
        fun entries(rows: List<Observation>): List<WantToPlay> {
            var saved = linkedMapOf<String, WantToPlay>()
            val pickedTitles = hashMapOf<String, Int>()
            for (row in rows.sortedBy { it.observedAt }) {
                if (row.kind != Kind.WANT || row.source != "manual") continue
                if (row.payload.has("move")) {
                    val move = Move.parse(row.payload) ?: continue
                    val game = saved[move.move] ?: continue
                    if (move.before != null && move.before !in saved) continue
                    // The shelf displays the insertion map in reverse, so insert after the anchor.
                    val ordered = linkedMapOf<String, WantToPlay>()
                    if (move.before == null) ordered[move.move] = game
                    for ((id, entry) in saved) {
                        if (id != move.move) ordered[id] = entry
                        if (id == move.before) ordered[move.move] = game
                    }
                    saved = ordered
                    continue
                }
                val choice = parse(row.payload) ?: continue
                val plain = plainId(choice.title)
                val id = choice.igdbId?.toString() ?: plain
                when {
                    choice.igdbId != null -> {
                        saved[id]?.let {
                            val old = key(it.title)
                            pickedTitles[old] = pickedTitles.getValue(old) - 1
                        }
                        if (choice.add) {
                            saved.remove(plain)
                            saved[id] = choice
                            val name = key(choice.title)
                            pickedTitles[name] = (pickedTitles[name] ?: 0) + 1
                        } else saved.remove(id)
                    }
                    !choice.add -> saved.remove(plain)
                    (pickedTitles[key(choice.title)] ?: 0) == 0 -> saved.putIfAbsent(plain, choice)
                }
            }
            return saved.values.toList().asReversed()
        }

        fun match(entries: List<WantToPlay>, name: String, id: Long?): WantToPlay? {
            if (id != null) entries.firstOrNull { it.igdbId == id }?.let { return it }
            val title = key(name)
            return entries.singleOrNull { (id == null || it.igdbId == null) && key(it.title) == title }
        }
    }
}
