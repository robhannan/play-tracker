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
import java.util.UUID

/** A title can be saved before any platform has supplied an id. Never create a play record for it. */
data class WantToPlay(
    val title: String, val add: Boolean = true, val igdbId: Long? = null,
    val coverId: String? = null, val year: Int? = null,
) {
    fun payload(): JSONObject = JSONObject().put("title", title).put("add", add)
        .put("igdbId", igdbId).put("coverId", coverId).put("year", year)

    fun observation(at: Instant) = Observation("manual", Kind.WANT, at.iso(), null, null, null, payload(), "want:${UUID.randomUUID()}")

    // A report address and artwork cache key only. Never add this key to game_aliases or the user's play history.
    val pageKey: KeyRef get() = KeyRef(PAGE_SOURCE, igdbId?.toString() ?: UUID.nameUUIDFromBytes(key(title).toByteArray()).toString())

    fun artworkInput(steamUrl: String?, match: SgdbMatchRow?, roles: Map<ArtRole, SgdbRoleRow>): SgdbGameIn {
        val appId = steamUrl?.let { steamApp.find(it)?.groupValues?.get(1) }
        return SgdbGameIn(pageKey, title, appId, null, match, roles, detailOnly = true, releaseYear = year)
    }

    fun detail(now: Instant, metadata: IgdbDetail?, art: GameArt = GameArt()) = GameDetail(
        now, ReportGame(0, title, emptyList()), emptyList(), emptyList(), emptyList(), 0, emptyList(),
        art = art.copy(poster = art.poster ?: cover, backdrop = art.backdrop ?: art.poster ?: cover, igdbId = igdbId, attention = null), igdb = metadata, wanted = this,
    )

    val cover: ArtRef? get() = coverId?.takeIf(IgdbMeta.imageId::matches)?.let {
        ArtRef("https://images.igdb.com/igdb/image/upload/t_cover_big/$it.jpg", 264, 374)
    }

    companion object {
        const val PAGE_SOURCE = "start"
        const val MAX_TITLE = Observation.MAX_FIELD
        private val steamApp = Regex("""^https?://store\.steampowered\.com/app/([0-9]+)(?:[/?#]|$)""")
        private val spaces = Regex("\\s+")
        fun key(title: String) = title.trim().replace(spaces, " ").lowercase()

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
            val saved = linkedMapOf<String, WantToPlay>()
            val pickedTitles = hashMapOf<String, Int>()
            for (row in rows.sortedBy { it.observedAt }) {
                if (row.kind != Kind.WANT || row.source != "manual") continue
                val choice = parse(row.payload) ?: continue
                val plain = "title:" + key(choice.title)
                val id = choice.igdbId?.let { "igdb:$it" } ?: plain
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
