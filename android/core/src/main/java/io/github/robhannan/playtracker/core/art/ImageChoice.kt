// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.art

import io.github.robhannan.playtracker.core.Kind
import io.github.robhannan.playtracker.core.Observation
import io.github.robhannan.playtracker.core.iso
import io.github.robhannan.playtracker.core.report.ArtRef
import io.github.robhannan.playtracker.core.report.GameArt
import io.github.robhannan.playtracker.core.report.KeyRef
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** An empty selection resets one role. A landscape may also follow the current backdrop. */
data class ImageChoice(val gameId: Long, val role: ArtRole, val ref: ArtRef? = null, val useBackdrop: Boolean = false) {
    fun payload(): JSONObject = JSONObject().put("use", "image").put("sgdbId", gameId).put("role", role.wire)
        .put("image", ref?.src ?: if (useBackdrop) "backdrop" else "auto").also { json ->
            ref?.let { json.put("width", it.width).put("height", it.height).put("full", it.large) }
        }

    fun observations(keys: List<KeyRef>, start: Instant, newId: () -> String = { UUID.randomUUID().toString() }) = keys.mapIndexed { index, key ->
        Observation("manual", Kind.ART, start.plusSeconds(index.toLong()).iso(), null, null, null,
            payload().put("key", key.toJson()), "art:${newId()}")
    }

    companion object {
        private val path = Regex("""https://cdn2\.steamgriddb\.com/([a-z_]+)/[a-zA-Z0-9_-]{1,128}(/32/256x256)?\.(jpg|jpeg|png|webp)""")

        private fun valid(role: ArtRole, url: String): Boolean {
            val (folder, suffix, extension) = path.matchEntire(url)?.destructured ?: return false
            if (suffix.isNotEmpty() && folder != "icon") return false
            return when (role) {
                ArtRole.POSTER, ArtRole.LANDSCAPE -> folder == "thumb" || folder == "grid"
                ArtRole.BACKDROP -> folder == "hero" || folder == "hero_thumb"
                ArtRole.LOGO -> (folder == "logo" || folder == "logo_thumb") && extension in listOf("png", "webp")
                ArtRole.ICON -> (folder == "icon" || folder == "icon_thumb") && extension == "png"
            }
        }

        fun parse(o: JSONObject): ImageChoice? {
            val legacy = o.opt("use") == "thumbnail"
            if ((!legacy && o.opt("use") != "image") || o.has("igdbId")) return null
            val id = SgdbId.parse(o.optString("sgdbId")) ?: return null
            val role = if (legacy) ArtRole.LANDSCAPE else ArtRole.parse(o.optString("role")) ?: return null
            val image = o.opt("image") as? String ?: return null
            if (image == "auto") return ImageChoice(id, role)
            if (role == ArtRole.LANDSCAPE && image == "backdrop") return ImageChoice(id, role, useBackdrop = true)
            val width = if (legacy) 920 else o.optInt("width")
            val height = if (legacy) 430 else o.optInt("height")
            return forImage(id, role, ArtRef(image, width, height, o.opt("full") as? String))
        }

        fun forImage(id: Long, role: ArtRole, ref: ArtRef): ImageChoice? {
            if (!valid(role, ref.src) || ref.width !in 1..16384 || ref.height !in 1..16384) return null
            val full = ref.large
            if (full != null && (role != ArtRole.POSTER || !valid(role, full) || !full.contains("/grid/"))) return null
            return ImageChoice(id, role, ref)
        }
    }
}

/** Feed decisions in observation order. Changing a game match hides the previous match's choices. */
class ImageChoices {
    private val picks = mutableMapOf<Pair<KeyRef, Long>, MutableMap<ArtRole, ImageChoice>>()

    fun add(payload: JSONObject) {
        val pick = ImageChoice.parse(payload) ?: return
        val key = payload.optJSONObject("key") ?: return
        val owner = KeyRef(key.optString("source"), key.optString("source_game_id")) to pick.gameId
        val roles = picks.getOrPut(owner) { mutableMapOf() }
        if (pick.ref == null && !pick.useBackdrop) roles.remove(pick.role) else roles[pick.role] = pick
    }

    fun poster(key: KeyRef, id: Long): ArtRef? = picks[key to id]?.get(ArtRole.POSTER)?.ref

    fun applyTo(art: GameArt): GameArt {
        val match = art.match ?: return art
        val id = art.sgdb?.takeUnless { it.cleared }?.id ?: return art
        val roles = picks[KeyRef(match.source, match.sourceGameId) to id] ?: return art
        val wide = roles[ArtRole.LANDSCAPE]
        return art.copy(
            poster = roles[ArtRole.POSTER]?.ref ?: art.poster,
            backdrop = roles[ArtRole.BACKDROP]?.ref ?: art.backdrop,
            logo = roles[ArtRole.LOGO]?.ref ?: art.logo,
            icon = roles[ArtRole.ICON]?.ref ?: art.icon,
            thumbnail = wide?.ref?.src ?: if (wide?.useBackdrop == true) "backdrop" else "auto",
            customRoles = roles.keys.toSet(),
        )
    }
}
