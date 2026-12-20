package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.ach.StoredStoryOverride
import io.github.robhannan.playtracker.core.ach.StoryAction
import io.github.robhannan.playtracker.core.ach.StoryOverrides
import io.github.robhannan.playtracker.core.ach.StoryResult
import io.github.robhannan.playtracker.core.ach.StoryResults
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import org.json.JSONObject
import io.github.robhannan.playtracker.core.prefs.GamePrefs
import java.time.Instant
import java.util.UUID

/** A historical play without a platform, play date or duration. */
data class PlayedChoice(val igdbId: Long, val title: String, val played: Boolean, val coverId: String? = null) {
    val pageKey: KeyRef get() = KeyRef(PAGE_SOURCE, igdbId.toString())

    fun detail(now: Instant, metadata: IgdbDetail?, prefs: GamePrefs = GamePrefs(), completion: StoryResult? = null): GameDetail {
        val cover = coverId?.takeIf(IgdbMeta.imageId::matches)?.let(IgdbCover::ref)
        return GameDetail(now, ReportGame(0, title, emptyList()), emptyList(), emptyList(), emptyList(), 0, emptyList(),
            art = GameArt(poster = cover, backdrop = cover, igdbId = igdbId), igdb = metadata, historicalKey = pageKey, prefs = prefs,
            story = completion?.let { StoryDetail(it, emptyList()) })
    }

    fun observation(at: Instant) = Observation("manual", Kind.PLAYED, at.iso(), null, null, null,
        JSONObject().put("igdbId", igdbId).put("title", title).put("played", played).put("coverId", coverId), "played:${UUID.randomUUID()}")

    companion object {
        const val PAGE_SOURCE = "played"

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
                    true -> result[id] = PlayedChoice(id, title, true,
                        (row.payload.opt("coverId") as? String)?.takeIf(IgdbMeta.imageId::matches))
                    false -> result.remove(id)
                    null -> continue
                }
            }
            return result
        }
    }
}
