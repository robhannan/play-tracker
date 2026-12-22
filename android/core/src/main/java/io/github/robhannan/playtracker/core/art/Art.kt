// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.art

import java.net.URI

/**
 * Game artwork (no `android.*`): what is wanted and where its address comes from. Nothing is downloaded: the table `art` (4.2) holds image URLs
 * and the report's browser loads them from the image hosts ([ArtUrls.IMG_HOSTS], the same list the pages' CSP allows). Artwork is not play data:
 * never in observations, not exported.
 */
enum class ArtRole(val wire: String, val maxWidth: Int) {
    /** A poster / box art / tile; shown in game cards, day rows and beside the detail header. */
    POSTER("poster", 300),

    /** A wide image; shown dimmed and blurred behind the detail header. */
    BACKDROP("backdrop", 640),

    /** A transparent title logo (fanart.tv "clearlogo"). */
    LOGO("logo", 400),

    /**
     * A small square icon (SteamGridDB `GET /icons/game/{id}`), shown beside the game's name in the heatmap's day card. SteamGridDB only: the platforms have
     * no such image, so a game with none falls back to its tile art or monogram on the page.
     */
    ICON("icon", 64),

    /** Horizontal SteamGridDB library art for Continue Playing. */
    LANDSCAPE("landscape", 460);

    companion object {
        fun parse(s: String): ArtRole? = entries.firstOrNull { it.wire == s }
    }
}

/** The shape of an image: from its stated size (SteamGridDB) or from what the platform says it is. */
enum class ArtShape(val wire: String) {
    PORTRAIT("portrait"), SQUARE("square"), LANDSCAPE("landscape");

    companion object {
        fun parse(s: String?): ArtShape? = entries.firstOrNull { it.wire == s }

        /** Taller than 5:4 is a portrait, wider than 5:4 a landscape, in between a square. */
        fun of(w: Int, h: Int): ArtShape = when {
            w <= 0 || h <= 0 -> SQUARE
            h * 4 >= w * 5 -> PORTRAIT
            w * 4 >= h * 5 -> LANDSCAPE
            else -> SQUARE
        }
    }

    /** A size for the page's width/height attributes when the real one is not known (platform hints carry no size). */
    fun defaultSize(role: ArtRole): Pair<Int, Int> = when {
        role == ArtRole.LOGO -> 300 to 100
        role == ArtRole.ICON -> 64 to 64
        this == PORTRAIT -> 300 to 450
        this == SQUARE -> 300 to 300
        else -> 640 to 360
    }
}

/** Where a stored image address came from. */
enum class ArtOrigin(val wire: String) {
    SGDB("sgdb"), PLATFORM("platform");

    companion object { fun parse(s: String?): ArtOrigin = entries.firstOrNull { it.wire == s } ?: PLATFORM }
}

/** Where an `art` or `sgdb_game` row stands. */
enum class ArtStatus(val wire: String) {
    /** Platform hints, and SteamGridDB images found. */
    OK("ok"),

    /** A transient failure; retried with backoff. */
    FAILED("failed"),

    /** SteamGridDB has nothing (no match, no image for the role); checked again after [SgdbPlanner.NONE_RETRY]. */
    NONE("none"),

    /** The user chose the platform art for this game: SteamGridDB is not asked and its art is not shown. */
    CLEARED("cleared");

    companion object { fun parse(s: String?): ArtStatus = entries.firstOrNull { it.wire == s } ?: OK }
}

/** One artwork URL a source reported for one of its game keys. [shape] is what the source says it is. */
data class ArtHint(val source: String, val sourceGameId: String, val role: ArtRole, val url: String, val shape: ArtShape)

/** Collects hints while a source runs; the job stores them after the source's own commit. Not thread safe on purpose: one source, one thread. */
class ArtSink {
    private val map = LinkedHashMap<Triple<String, String, ArtRole>, ArtHint>()
    val size: Int get() = map.size

    fun add(h: ArtHint) {
        val url = ArtUrls.normalize(h.url) ?: return
        map[Triple(h.source, h.sourceGameId, h.role)] = h.copy(url = url)
    }

    fun drain(): List<ArtHint> = map.values.toList().also { map.clear() }
}

/** One poster/backdrop/logo candidate: a URL and the shape it is expected to have. */
data class ArtCand(val url: String, val shape: ArtShape)

/** A source's artwork for one game, by role. */
data class ArtSet(val poster: ArtCand? = null, val backdrop: ArtCand? = null, val logo: String? = null) {
    fun hints(source: String, id: String): List<ArtHint> = buildList {
        poster?.let { add(ArtHint(source, id, ArtRole.POSTER, it.url, it.shape)) }
        backdrop?.let { add(ArtHint(source, id, ArtRole.BACKDROP, it.url, it.shape)) }
        logo?.let { add(ArtHint(source, id, ArtRole.LOGO, it, ArtShape.LANDSCAPE)) }
    }
}

object ArtUrls {
    const val MAX_URL = 512

    /**
     * The image hosts the pages may load from: the exact names, and the CSP's `img-src` is built from this very list, so a URL that passes
     * [normalize] is one the browser is allowed to load, and nothing else is. `cdn2.steamgriddb.com` is the host SteamGridDB's API returned for every
     * grid, hero and logo (and their thumbs) in the lookups of 2026-12-15.
     */
    val IMG_HOSTS = listOf(
        "cdn2.steamgriddb.com", "images.igdb.com",
        "cdn.cloudflare.steamstatic.com", "cdn.akamai.steamstatic.com",
        "image.api.playstation.com",
        "store-images.s-microsoft.com", "images-eds.xboxlive.com", "images-eds-ssl.xboxlive.com",
        // achievement icons: PSN trophy icons (PS3/PS4 sets; PS5 sets use image.api.playstation.com) and Xbox 360 achievement images (https only here, see icon())
        "psnobj.prod.dl.playstation.net", "image-ssl.xboxlive.com",
        // Google Play Games achievement icons (WP14 part B): the `unlockedIconUrl` / `revealedIconUrl` hosts seen in the user's own answer of 2026-12-17
        // (lh3.googleusercontent.com, and the older lh3 to lh6.ggpht.com); the game icons of the played list are on lh3.googleusercontent.com too
        "lh3.googleusercontent.com", "lh3.ggpht.com", "lh4.ggpht.com", "lh5.ggpht.com", "lh6.ggpht.com",
    )

    /** Nintendo's image host is not verified yet (no real game with an image has been seen), so its domains are allowed as wildcards until it is. */
    val IMG_SUFFIXES = listOf("nintendo.net", "nintendo.com")

    /** The CSP `img-src` value: nothing but the hosts above. */
    val CSP_IMG_SRC: String = "img-src " + (IMG_HOSTS.map { "https://$it" } + IMG_SUFFIXES.map { "https://*.$it" }).joinToString(" ")

    /** Query parameters that mean the URL expires or is personal; such URLs are not stored. */
    private val SIGNED = Regex("(?i)(^|&)(x-amz-[a-z-]+|signature|sig|token|expires|policy|key-pair-id|auth|hdnts|hmac|se|sp)=")

    fun hostAllowed(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h in IMG_HOSTS || IMG_SUFFIXES.any { h.endsWith(".$it") }
    }

    /**
     * The URL to store: https (http upgraded), an allowed host, no credentials, no expiring/signed query, no fragment, bounded length;
     * null otherwise.
     */
    fun normalize(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > MAX_URL) return null
        val u = try { URI(raw) } catch (e: java.net.URISyntaxException) { return null }
        val scheme = u.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") return null
        if (u.userInfo != null || !hostAllowed(u.host)) return null
        if (u.port != -1 && u.port != 443 && u.port != 80) return null
        val q = u.rawQuery
        if (q != null && SIGNED.containsMatchIn(q)) return null
        val path = u.rawPath?.takeIf { it.startsWith("/") } ?: return null
        return "https://" + u.host.lowercase() + path + (if (q.isNullOrEmpty()) "" else "?$q")
    }

    /** Steam's other hosts for the same files (all serve identical paths, checked 2026-12-17); stored as the one allowed host. */
    private val STEAM_ALIASES = setOf("cdn.fastly.steamstatic.com", "cdn.cloudflare.steamstatic.com", "steamcdn-a.akamaihd.net", "media.steampowered.com", "cdn.steamstatic.com")
    private const val STEAM_ICON_HOST = "cdn.akamai.steamstatic.com"

    /**
     * An achievement icon address to store: [normalize] after Steam's alternative hosts are mapped to the allowed one. [steamAppId] is given for Steam, whose
     * schema may carry just a file name or hash (`<hash>` or `<hash>.jpg`), which is expanded to the community images path of that app. Null when not allowed.
     */
    fun icon(url: String?, steamAppId: String? = null): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (steamAppId != null && !raw.contains('/') && !raw.contains(':') && steamAppId.all { it.isDigit() } && raw.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '-' }) {
            val file = if (raw.contains('.')) raw else "$raw.jpg"
            return normalize("https://$STEAM_ICON_HOST/steamcommunity/public/images/apps/$steamAppId/$file")
        }
        val u = try { URI(raw) } catch (e: java.net.URISyntaxException) { return null }
        val host = u.host?.lowercase()
        if (host != null && host in STEAM_ALIASES && (u.rawPath ?: "").startsWith("/steamcommunity/")) {
            return normalize("https://$STEAM_ICON_HOST${u.rawPath}" + (u.rawQuery?.let { "?$it" } ?: ""))
        }
        if (host == "image.xboxlive.com") return normalize("https://image-ssl.xboxlive.com${u.rawPath ?: ""}" + (u.rawQuery?.let { "?$it" } ?: ""))   // the plain host has no TLS certificate
        return normalize(raw)
    }

    /**
     * The address the page puts in `src`. PSN's and Microsoft's image servers resize on request (`w=`; a 514 KB PSN cover came back at 8 KB), so those
     * are asked for about the role's width and the browser downloads a small file. SteamGridDB stores thumbs (see [SgdbPick]); Steam's files are small.
     */
    fun displayUrl(stored: String, role: ArtRole): String {
        val u = try { URI(stored) } catch (e: java.net.URISyntaxException) { return stored }
        val host = u.host?.lowercase() ?: return stored
        val resizes = host == "image.api.playstation.com" || host == "store-images.s-microsoft.com"
        if (!resizes || !u.rawQuery.isNullOrEmpty()) return stored
        return "$stored?w=${role.maxWidth}"
    }

    /** The width the game page's big poster asks a resizing image server for: its column is up to about 370 CSS px, so about 2x of that. */
    const val LARGE_POSTER_WIDTH = 720

    /**
     * A sharper address of a stored platform poster for the game page's big poster ([displayUrl] stays for the small tiles), or null when the host has
     * nothing bigger: PSN and Microsoft resize to [LARGE_POSTER_WIDTH]; IGDB's `t_cover_big` (264x374) has a `t_cover_big_2x` (528x748). Steam's
     * `library_600x900` is already large enough.
     */
    fun largeUrl(stored: String, role: ArtRole): String? {
        if (role != ArtRole.POSTER) return null
        val u = try { URI(stored) } catch (e: java.net.URISyntaxException) { return null }
        val host = u.host?.lowercase() ?: return null
        if ((host == "image.api.playstation.com" || host == "store-images.s-microsoft.com") && u.rawQuery.isNullOrEmpty()) return "$stored?w=$LARGE_POSTER_WIDTH"
        return igdbLarge(stored)
    }

    /** IGDB's double-size cover of a `t_cover_big` address, else null. */
    fun igdbLarge(url: String): String? =
        if (url.startsWith("https://images.igdb.com/igdb/image/upload/t_cover_big/")) url.replace("/t_cover_big/", "/t_cover_big_2x/") else null
}
