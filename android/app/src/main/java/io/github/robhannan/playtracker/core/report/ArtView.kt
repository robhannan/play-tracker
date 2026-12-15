package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.art.ArtOrigin
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.ArtUrls

/** An image the page loads from an image host: its address (an allow-listed https URL) and size (for width/height attributes, so nothing jumps while loading). */
data class ArtRef(val src: String, val width: Int, val height: Int)

/**
 * Where a game's SteamGridDB art stands, for the detail page: [id] and [name] of the matched SteamGridDB game (null when there is no match), and
 * [cleared] when the user chose the platform art instead.
 */
data class SgdbInfo(val id: Long?, val name: String?, val cleared: Boolean)

/** The artwork chosen for one game. Any part may be missing; the page falls back to the coloured monogram. */
data class GameArt(val poster: ArtRef? = null, val backdrop: ArtRef? = null, val logo: ArtRef? = null, val sgdb: SgdbInfo? = null) {
    /** What a small tile shows: the poster, else the wide image cropped. */
    val tile: ArtRef? get() = poster ?: backdrop
}

/** A stored image address of one key, as the page chooser sees it. [width]/[height] are 0 when not known (platform hints). */
data class ArtRow(
    val source: String, val sourceGameId: String, val role: ArtRole, val origin: ArtOrigin, val url: String, val shape: ArtShape, val width: Int = 0, val height: Int = 0,
)

/** A stored SteamGridDB match (`sgdb_game`) of one of a game's keys. */
data class SgdbMatchInfo(val source: String, val sourceGameId: String, val status: ArtStatus, val sgdbId: Long?, val name: String?)

/**
 * Which of a game's stored images to show: per role SteamGridDB first (the images stored under the game's best matched key), then the platform
 * images by fixed rules (not play time): poster by shape (portrait, square, landscape) then Steam, PSN, Xbox, Nintendo; backdrop the widest shape
 * then the same order; logo by source order. A user's "use platform art" (a cleared match on any key) hides SteamGridDB's.
 */
object ArtPick {
    private fun sourceRank(s: String) = when (s) { "steam" -> 0; "psn" -> 1; "xbox" -> 2; "nintendo" -> 3; else -> 9 }
    private fun shapeRank(s: ArtShape) = when (s) { ArtShape.PORTRAIT -> 0; ArtShape.SQUARE -> 1; ArtShape.LANDSCAPE -> 2 }
    private fun backdropRank(s: ArtShape) = when (s) { ArtShape.LANDSCAPE -> 0; ArtShape.SQUARE -> 1; ArtShape.PORTRAIT -> 2 }

    private fun ref(r: ArtRow): ArtRef {
        val (dw, dh) = r.shape.defaultSize(r.role)
        val known = r.width > 0 && r.height > 0
        return ArtRef(ArtUrls.displayUrl(r.url, r.role), if (known) r.width else dw, if (known) r.height else dh)
    }

    /** [rows] are the stored images of all of one game's keys; [matches] its keys' SteamGridDB matches. */
    fun choose(rows: List<ArtRow>, matches: List<SgdbMatchInfo> = emptyList()): GameArt {
        val cleared = matches.any { it.status == ArtStatus.CLEARED }
        val tie = compareBy<ArtRow>({ sourceRank(it.source) }, { it.source }, { it.sourceGameId })
        val sel = if (cleared) null else matches.filter { it.status == ArtStatus.OK && it.sgdbId != null }.minWithOrNull(compareBy({ sourceRank(it.source) }, { it.source }, { it.sourceGameId }))
        val sg = if (sel == null) emptyList() else rows.filter { it.origin == ArtOrigin.SGDB && it.source == sel.source && it.sourceGameId == sel.sourceGameId }
        val plat = rows.filter { it.origin == ArtOrigin.PLATFORM && ArtUrls.normalize(it.url) != null }
        fun best(role: ArtRole, order: Comparator<ArtRow>): ArtRef? =
            (sg.firstOrNull { it.role == role } ?: plat.filter { it.role == role }.minWithOrNull(order))?.let(::ref)
        return GameArt(
            poster = best(ArtRole.POSTER, compareBy<ArtRow> { shapeRank(it.shape) }.then(tie)),
            backdrop = best(ArtRole.BACKDROP, compareBy<ArtRow> { backdropRank(it.shape) }.then(tie)),
            logo = best(ArtRole.LOGO, tie),
            sgdb = when {
                cleared -> SgdbInfo(matches.firstOrNull { it.status == ArtStatus.CLEARED && it.sgdbId != null }?.sgdbId, matches.firstOrNull { it.status == ArtStatus.CLEARED && it.name != null }?.name, true)
                sel != null -> SgdbInfo(sel.sgdbId, sel.name, false)
                else -> null
            },
        )
    }
}
