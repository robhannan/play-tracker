package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtRow
import io.github.robhannan.playtracker.core.art.ArtShape

/** A cached image the page can show: its address (`/art/...`) and pixel size (for width/height attributes, so nothing jumps while loading). */
data class ArtRef(val src: String, val width: Int, val height: Int)

/** The artwork chosen for one game. Any part may be missing; the page falls back to the coloured monogram. */
data class GameArt(val poster: ArtRef? = null, val backdrop: ArtRef? = null, val logo: ArtRef? = null) {
    /** What a small tile shows: the poster, else the wide image cropped. */
    val tile: ArtRef? get() = poster ?: backdrop
}

/**
 * `GET /art/<source>%7C<id>/<role>.<ext>`: one stored image of one source key (the key that holds the file, so the address does not change when
 * games are merged or ids are rebuilt; `?v=` changes when the file is replaced). Same percent-encoding as [GameKey].
 */
object ArtRoute {
    const val PREFIX = "/art/"

    fun href(source: String, sourceGameId: String, role: ArtRole, version: Long): String =
        PREFIX + GameKey.encode("$source|$sourceGameId") + "/" + role.wire + "." + role.ext + "?v=" + version

    /** The key and role named by a request path (query removed); null unless well formed with the extension that role uses. */
    fun parsePath(path: String): Pair<KeyRef, ArtRole>? {
        if (!path.startsWith(PREFIX)) return null
        val rest = path.substring(PREFIX.length)
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val file = rest.substring(slash + 1)
        val dot = file.indexOf('.')
        if (dot <= 0 || file.indexOf('/') >= 0) return null
        val role = ArtRole.parse(file.substring(0, dot)) ?: return null
        if (file.substring(dot + 1) != role.ext) return null
        val key = GameKey.parsePath(GameKey.PREFIX + rest.substring(0, slash)) ?: return null
        return key to role
    }
}

/** Which of a game's stored images to show. A merged game has several keys with art; the choice is fixed, not dependent on play time. */
object ArtPick {
    /** Native stores first: Steam's library art is the best of the four, then PlayStation, Xbox, Nintendo. */
    private fun sourceRank(s: String) = when (s) { "steam" -> 0; "psn" -> 1; "xbox" -> 2; "nintendo" -> 3; else -> 9 }
    private fun shapeRank(s: ArtShape) = when (s) { ArtShape.PORTRAIT -> 0; ArtShape.SQUARE -> 1; ArtShape.LANDSCAPE -> 2 }

    private fun ref(r: ArtRow) = ArtRef(ArtRoute.href(r.source, r.sourceGameId, r.role, r.version), r.width, r.height)

    /** [rows] are the downloaded images of all of one game's keys. */
    fun choose(rows: List<ArtRow>): GameArt {
        fun best(role: ArtRole, order: Comparator<ArtRow>) = rows.filter { it.role == role && it.width > 0 && it.height > 0 }.minWithOrNull(order)?.let(::ref)
        val tie = compareBy<ArtRow>({ sourceRank(it.source) }, { it.source }, { it.sourceGameId })
        return GameArt(
            poster = best(ArtRole.POSTER, compareBy<ArtRow> { shapeRank(it.shape) }.then(tie)),
            backdrop = best(ArtRole.BACKDROP, compareByDescending<ArtRow> { it.width }.then(tie)),
            logo = best(ArtRole.LOGO, tie),
        )
    }
}
