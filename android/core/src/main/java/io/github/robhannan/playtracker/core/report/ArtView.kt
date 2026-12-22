// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.art.ArtOrigin
import io.github.robhannan.playtracker.core.art.ArtRole
import io.github.robhannan.playtracker.core.art.ArtShape
import io.github.robhannan.playtracker.core.art.ArtStatus
import io.github.robhannan.playtracker.core.art.ArtUrls

/**
 * An image the page loads from an image host: its address (an allow-listed https URL) and size (for width/height attributes, so nothing jumps while loading).
 * [large] is a sharper copy of the same picture for the game page's big poster (SteamGridDB's full grid, a bigger PSN/Xbox/IGDB size), null when [src] is all there is.
 */
data class ArtRef(val src: String, val width: Int, val height: Int, val large: String? = null)

/**
 * Where a game's SteamGridDB art stands, for the detail page: [id] and [name] of the matched SteamGridDB game (null when there is no match), and
 * [cleared] when the user chose the platform art instead.
 */
data class SgdbInfo(val id: Long?, val name: String?, val cleared: Boolean)

/**
 * Why a game needs the user, as the one warning badge says it: SteamGridDB has several entries of the same name or a pin it does not know, IGDB the same, or both
 * sources need a pick. The title names the source, so the user knows which box on the game page to use.
 */
enum class SgdbAttention(val label: String) {
    AMBIGUOUS("SteamGridDB has more than one match: pick one on the game page"),
    FAILED_PIN("SteamGridDB doesn't know that ID"),
    IGDB_AMBIGUOUS("IGDB has more than one match: pick one on the game page"),
    IGDB_FAILED_PIN("IGDB doesn't know that ID"),
    BOTH("SteamGridDB and IGDB both need a pick: see the game page");

    companion object {
        /** One badge for a game: the SteamGridDB reason, the IGDB reason, or [BOTH] when each source has one. */
        fun combine(sgdb: SgdbAttention?, igdb: SgdbAttention?): SgdbAttention? = if (sgdb != null && igdb != null) BOTH else sgdb ?: igdb
    }
}

/** The artwork chosen for one game. Any part may be missing; the page falls back to the coloured monogram. */
data class GameArt(val poster: ArtRef? = null, val backdrop: ArtRef? = null, val logo: ArtRef? = null, val sgdb: SgdbInfo? = null, val match: SgdbMatchInfo? = null, val attention: SgdbAttention? = null, val icon: ArtRef? = null,
    /** True when one of the game's keys has an IGDB match in use (the Games list's "Metadata error" filter). */
    val igdb: Boolean = false,
    val igdbId: Long? = null,
    val landscape: ArtRef? = null,
    val platformBackdrop: ArtRef? = null,
    val thumbnail: String = "auto",
    val customRoles: Set<ArtRole> = emptySet(),
) {
    val wideImages: List<String> get() {
        val normal = listOfNotNull(landscape, backdrop, platformBackdrop).filter { it.width > it.height }.map { it.src }
        val first = when (thumbnail) {
            "auto" -> null
            "backdrop" -> backdrop?.takeIf { it.width > it.height }?.src
            else -> thumbnail
        }
        return (listOfNotNull(first) + normal).distinct()
    }

    /** What a small tile shows: the poster, else the wide image cropped. */
    val tile: ArtRef? get() = poster ?: backdrop

    fun withPhoneIcon(pkg: String?): GameArt {
        if (pkg == null || tile != null) return this
        val image = ArtRef(io.github.robhannan.playtracker.core.ReceiverLogic.ICON_PATH + pkg, 144, 144)
        return copy(poster = image, icon = icon ?: image)
    }
}

/**
 * A stored image address of one key, as the page chooser sees it. [width]/[height] are 0 when not known (platform hints). [full] is SteamGridDB's full-size
 * image of a poster whose [url] is the thumb (null when not stored yet, or not a SteamGridDB poster).
 */
data class ArtRow(
    val source: String, val sourceGameId: String, val role: ArtRole, val origin: ArtOrigin, val url: String, val shape: ArtShape, val width: Int = 0, val height: Int = 0,
    val full: String? = null,
)

/** A stored SteamGridDB match (`sgdb_game`) of one of a game's keys. */
data class SgdbMatchInfo(val source: String, val sourceGameId: String, val status: ArtStatus, val sgdbId: Long?, val name: String?, val how: String? = null)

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
        val large = if (r.origin == ArtOrigin.SGDB) r.full?.let(ArtUrls::normalize)?.takeIf { r.role == ArtRole.POSTER } else ArtUrls.largeUrl(r.url, r.role)
        return ArtRef(ArtUrls.displayUrl(r.url, r.role), if (known) r.width else dw, if (known) r.height else dh, large)
    }

    /** [rows] are the stored images of all of one game's keys; [matches] its keys' SteamGridDB matches. */
    fun choose(rows: List<ArtRow>, matches: List<SgdbMatchInfo> = emptyList(), igdb: List<IgdbMatchInfo> = emptyList()): GameArt {
        val cleared = matches.any { it.status == ArtStatus.CLEARED }
        val tie = compareBy<ArtRow>({ sourceRank(it.source) }, { it.source }, { it.sourceGameId })
        // A match the user set (how "user") wins over automatic ones on the game's other keys.
        val sel = if (cleared) null else matches.filter { it.status == ArtStatus.OK && it.sgdbId != null }
            .minWithOrNull(compareBy({ if (it.how == "user") 0 else 1 }, { sourceRank(it.source) }, { it.source }, { it.sourceGameId }))
        val sg = if (sel == null) emptyList() else rows.filter { it.origin == ArtOrigin.SGDB && it.source == sel.source && it.sourceGameId == sel.sourceGameId }
        val plat = rows.filter { it.origin == ArtOrigin.PLATFORM && ArtUrls.normalize(it.url) != null }
        fun best(role: ArtRole, order: Comparator<ArtRow>): ArtRef? =
            (sg.firstOrNull { it.role == role } ?: plat.filter { it.role == role }.minWithOrNull(order))?.let(::ref)
        val poster = best(ArtRole.POSTER, compareBy<ArtRow> { shapeRank(it.shape) }.then(tie))
        val selected = IgdbPick.select(igdb)?.takeIf { it.status == ArtStatus.OK }
        val cover = selected?.takeIf { it.source == "android" && it.igdbId != null }?.coverId
        return GameArt(
            poster = poster ?: cover?.let { IgdbCover.ref(it) },
            landscape = sg.firstOrNull { it.role == ArtRole.LANDSCAPE }?.let(::ref),
            platformBackdrop = plat.filter { it.role == ArtRole.BACKDROP && it.shape == ArtShape.LANDSCAPE }.minWithOrNull(tie)?.let(::ref),
            backdrop = best(ArtRole.BACKDROP, compareBy<ArtRow> { backdropRank(it.shape) }.then(tie)),
            logo = best(ArtRole.LOGO, tie),
            icon = sg.firstOrNull { it.role == ArtRole.ICON }?.let(::ref),   // SteamGridDB only; the platforms have no icon (the day card falls back to the tile)
            // The row the page's Artwork section describes: the one in use, else a user's pin that failed, else any other (ambiguous, none, ...).
            // A badge only while nothing is in use and the user has not chosen the platform art: a pin that came back 404, else an ambiguous name.
            attention = SgdbAttention.combine(if (sel != null || cleared) null else when {
                matches.any { it.how == "user" && it.status == ArtStatus.FAILED } -> SgdbAttention.FAILED_PIN
                matches.any { it.how == "ambiguous" && it.status != ArtStatus.OK } -> SgdbAttention.AMBIGUOUS
                else -> null
            }, IgdbPick.attention(igdb)),
            igdb = selected?.igdbId != null, igdbId = selected?.igdbId,
            match = sel ?: matches.minWithOrNull(compareBy({ if (it.how == "user" && it.sgdbId != null) 0 else 1 }, { sourceRank(it.source) }, { it.source }, { it.sourceGameId })),
            sgdb = when {
                cleared -> SgdbInfo(matches.firstOrNull { it.status == ArtStatus.CLEARED && it.sgdbId != null }?.sgdbId, matches.firstOrNull { it.status == ArtStatus.CLEARED && it.name != null }?.name, true)
                sel != null -> SgdbInfo(sel.sgdbId, sel.name, false)
                else -> null
            },
        )
    }
}

/** An IGDB cover by image id: `t_cover_big` (264x374) for tiles, `t_cover_big_2x` for the game page's big poster. */
object IgdbCover {
    fun ref(imageId: String): ArtRef {
        val url = "https://images.igdb.com/igdb/image/upload/t_cover_big/$imageId.jpg"
        return ArtRef(url, 264, 374, ArtUrls.igdbLarge(url))
    }
}
