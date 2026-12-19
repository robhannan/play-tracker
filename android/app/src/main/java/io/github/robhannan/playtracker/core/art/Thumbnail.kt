package io.github.robhannan.playtracker.core.art

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** Scoped to a SteamGridDB match so correcting a wrong match also hides its thumbnail. */
data class Thumbnail(val gameId: Long, val image: String) {
    fun observations(keys: List<KeyRef>, start: Instant) = keys.mapIndexed { index, key ->
        val payload = JSONObject().put("use", "thumbnail").put("key", key.toJson())
            .put("sgdbId", gameId).put("image", image)
        Observation("manual", Kind.ART, start.plusSeconds(index.toLong()).iso(), null, null, null, payload, "art:${UUID.randomUUID()}")
    }

    companion object {
        private val grid = Regex("""https://cdn2\.steamgriddb\.com/(thumb|grid)/[a-zA-Z0-9_-]{1,128}\.(jpg|jpeg|png|webp)""")

        fun parse(o: JSONObject): Thumbnail? {
            if (o.opt("use") != "thumbnail" || o.has("igdbId")) return null
            val id = SgdbId.parse(o.optString("sgdbId")) ?: return null
            val image = o.opt("image") as? String ?: return null
            return Thumbnail(id, image).takeIf { image == "auto" || image == "backdrop" || grid.matches(image) }
        }

        fun validGrid(url: String) = grid.matches(url)
    }
}

/** Feed decisions in observation order, including resets. */
class ThumbnailChoices {
    private val picks = mutableMapOf<Pair<KeyRef, Long>, String>()

    fun add(payload: JSONObject) {
        val pick = Thumbnail.parse(payload) ?: return
        val key = payload.optJSONObject("key") ?: return
        picks[KeyRef(key.optString("source"), key.optString("source_game_id")) to pick.gameId] = pick.image
    }

    fun applyTo(art: GameArt): GameArt {
        val match = art.match ?: return art
        val id = art.sgdb?.takeUnless { it.cleared }?.id ?: return art
        val image = picks[KeyRef(match.source, match.sourceGameId) to id] ?: return art
        return art.copy(thumbnail = image)
    }
}
