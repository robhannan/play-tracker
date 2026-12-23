// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.ach.StoredStoryOverride
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryOverrides
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryResults
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.prefs.GamePrefs
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** A historical play with optional platform choices, independent of measured play time. */
data class PlayedChoice(val igdbId: Long, val title: String, val played: Boolean, val coverId: String? = null, val platforms: Set<Int> = emptySet()) {
    val pageKey: KeyRef get() = KeyRef(PAGE_SOURCE, igdbId.toString())

    // Share the IGDB-based artwork cache with Start Playing without adding a saved game.
    val artworkEntry get() = WantToPlay(title, igdbId = igdbId, coverId = coverId)

    fun detail(now: Instant, metadata: IgdbDetail?, prefs: GamePrefs = GamePrefs(), completion: StoryResult? = null, art: GameArt = GameArt()): GameDetail {
        val shown = art(coverId, art) ?: GameArt()
        return GameDetail(now, ReportGame(0, title, emptyList()), emptyList(), emptyList(), emptyList(), 0, emptyList(),
            art = shown.copy(backdrop = shown.backdrop ?: shown.poster, igdbId = igdbId), igdb = metadata, historical = this, prefs = prefs,
            story = completion?.let { StoryDetail(it, emptyList()) })
    }

    fun observation(at: Instant, id: String = UUID.randomUUID().toString()) = Observation("manual", Kind.PLAYED, at.iso(), null, null, null,
        JSONObject().put("igdbId", igdbId).put("title", title).put("played", played).put("coverId", coverId)
            .put("platforms", JSONArray(platforms.toList())), "played:$id")

    companion object {
        /**
         * A played game's pictures: its SteamGridDB art ([sgdb], with the user's choices applied) and the IGDB cover as the poster, unless the user chose
         * a poster. Null when there is no picture at all.
         */
        fun art(coverId: String?, sgdb: GameArt?): GameArt? {
            val cover = coverId?.takeIf(IgdbMeta.imageId::matches)?.let(IgdbCover::ref)
            val a = sgdb ?: GameArt()
            val poster = a.poster?.takeIf { io.github.robhannan.playtracker.core.art.ArtRole.POSTER in a.customRoles } ?: cover ?: a.poster
            return a.copy(poster = poster).takeIf { poster != null || a.backdrop != null || a.logo != null }
        }

        const val PAGE_SOURCE = "played"

        fun platforms(request: JSONObject): Set<Int> = platforms(request, PlayedPlatforms.ids)

        private fun platforms(request: JSONObject, allowed: Set<Int>): Set<Int> {
            val ids = request.optJSONArray("platforms") ?: throw InvalidObservation("Expected a list of platforms")
            if (ids.length() > allowed.size) throw InvalidObservation("Too many platforms")
            return (0 until ids.length()).mapTo(linkedSetOf()) { index ->
                val id = ids.opt(index) as? Int
                if (id == null || id !in allowed) throw InvalidObservation("Unknown platform")
                id
            }
        }

        /** Only current finishes carry over to a platform match. Undo must not reset a platform's own choice. */
        fun finishes(rows: List<StoredStoryOverride>): Map<KeyRef, StoredStoryOverride> =
            rows.filter { it.override.game.source == PAGE_SOURCE }.groupBy { it.override.game }.mapNotNull { (key, decisions) ->
                val last = StoryOverrides.latestStoredFor(decisions, setOf(key)) ?: return@mapNotNull null
                if (last.override.action == StoryAction.FINISHED) key to last else null
            }.toMap()

        fun completions(rows: List<StoredStoryOverride>): Map<KeyRef, StoryResult> =
            finishes(rows).mapValues { (key, row) ->
                StoryResults.fromOutcome(StoryResults.outcomeFor("", listOf(key), emptyMap(), null, listOf(row)))
            }

        fun entries(rows: List<Observation>): Map<Long, PlayedChoice> {
            val result = mutableMapOf<Long, PlayedChoice>()
            for (row in rows.sortedBy { it.observedAt }) {
                if (row.source != "manual" || row.kind != Kind.PLAYED) continue
                val id = row.payload.opt("igdbId").toString().toLongOrNull()?.takeIf { it > 0 } ?: continue
                val title = row.payload.opt("title") as? String ?: continue
                if (title.isBlank()) continue
                when (row.payload.opt("played") as? Boolean) {
                    true -> {
                        val selected = if (!row.payload.has("platforms")) emptySet() else try {
                            platforms(row.payload, PlayedPlatforms.storedIds)
                        } catch (_: InvalidObservation) { continue }
                        val cover = (row.payload.opt("coverId") as? String)?.takeIf(IgdbMeta.imageId::matches)
                        result[id] = PlayedChoice(id, title, true, cover, selected)
                    }
                    false -> result.remove(id)
                    null -> continue
                }
            }
            return result
        }
    }
}
