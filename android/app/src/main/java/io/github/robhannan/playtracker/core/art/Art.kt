package io.github.robhannan.playtracker.core.art

import java.net.URI
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

/**
 * Game artwork (no `android.*`): what is wanted, where it comes from, what to download next, what to evict. The pieces are small pure
 * functions so the Android glue (download, decode, files, SQL) stays thin. Artwork is not play data: it lives in the `art` table (4.2),
 * never in observations, and is not exported.
 */
enum class ArtRole(val wire: String, val ext: String, val contentType: String, val maxWidth: Int, val quality: Int) {
    /** A poster / box art / tile; shown in game cards, day rows and beside the detail header. */
    POSTER("poster", "jpg", "image/jpeg", 300, 80),

    /** A wide image; shown dimmed and blurred behind the detail header. */
    BACKDROP("backdrop", "jpg", "image/jpeg", 640, 70),

    /** A transparent title logo (fanart.tv "clearlogo"); PNG so the alpha survives. */
    LOGO("logo", "png", "image/png", 400, 100);

    /** Rough size of one stored file, for planning only (real sizes are counted once downloaded). */
    val estimateBytes: Int get() = when (this) { POSTER -> 30_000; BACKDROP -> 45_000; LOGO -> 30_000 }

    companion object {
        fun parse(s: String): ArtRole? = entries.firstOrNull { it.wire == s }
    }
}

/** The shape of an image, from its pixels (or, before it is downloaded, from what the source says it is). */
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
}

/** One artwork URL a source reported for one of its game keys. [shape] is what the source says it is (corrected after download). */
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

    /** Public image CDNs only (host suffixes). Anything a source reports outside them is ignored, so a bad response cannot point the app elsewhere. */
    private val HOSTS = listOf("playstation.com", "playstation.net", "s-microsoft.com", "xboxlive.com", "steamstatic.com", "nintendo.net", "nintendo.com")

    /** Query parameters that mean the URL expires or is personal; such URLs are not stored. */
    private val SIGNED = Regex("(?i)(^|&)(x-amz-[a-z-]+|signature|sig|token|expires|policy|key-pair-id|auth|hdnts|hmac|se|sp)=")

    fun hostAllowed(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return HOSTS.any { h == it || h.endsWith(".$it") }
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

    /**
     * The URL to request. PSN's and Microsoft's image servers resize on request (`w=`; a 514 KB PSN cover came back at 8 KB), so those ask for
     * about the stored width; the others are fetched as they are and shrunk on the device.
     */
    fun downloadUrl(stored: String, role: ArtRole): String {
        val u = try { URI(stored) } catch (e: java.net.URISyntaxException) { return stored }
        val host = u.host?.lowercase() ?: return stored
        val resizes = host == "image.api.playstation.com" || host == "store-images.s-microsoft.com"
        if (!resizes || !u.rawQuery.isNullOrEmpty()) return stored
        return "$stored?w=${role.maxWidth}"
    }

    /** A redirect's target, resolved against [base]; null when it is not an allowed image URL. */
    fun redirectTarget(base: String, location: String?): String? =
        try { normalize(URI(base).resolve(location ?: return null).toString()) } catch (e: Exception) { null }
}

object ArtFiles {
    /** The on-disk name: a hash of the key (no game name or id in the file system), the role and its extension. */
    fun fileName(source: String, sourceGameId: String, role: ArtRole): String {
        val d = MessageDigest.getInstance("SHA-256").digest("$source|$sourceGameId".toByteArray(Charsets.UTF_8))
        return d.take(10).joinToString("") { "%02x".format(it) } + "-" + role.wire + "." + role.ext
    }
}

object ArtMath {
    /** The largest power-of-two `inSampleSize` that keeps the decoded width at least [targetWidth] (so decoding a 3840 px image costs a quarter or less). */
    fun sampleSize(width: Int, targetWidth: Int): Int {
        var s = 1
        while (width / (s * 2) >= targetWidth) s *= 2
        return s
    }

    /** Final size: [width] x [height] shrunk to [maxWidth] wide, never enlarged. */
    fun target(width: Int, height: Int, maxWidth: Int): Pair<Int, Int> {
        if (width <= maxWidth) return width to height
        return maxWidth to maxOf(1, Math.round(height.toDouble() * maxWidth / width).toInt())
    }
}

/** Where an `art` row stands. */
enum class ArtStatus(val wire: String) {
    /** Not downloaded yet, or due again after [ArtPlanner.EVICTED_RETRY] / a changed URL. */
    PENDING("pending"),
    OK("ok"),

    /** A transient failure (network, 5xx, timeout, not an image); retried with backoff. */
    FAILED("failed"),

    /** The source has no such image (404/410); checked again rarely. */
    NONE("none");

    companion object { fun parse(s: String?): ArtStatus = entries.firstOrNull { it.wire == s } ?: PENDING }
}

/** One `art` row as the planner sees it, joined with how recently its game was played ([lastPlayed] is a local date `YYYY-MM-DD`, null if never). */
data class ArtJobRow(
    val source: String, val sourceGameId: String, val role: ArtRole, val url: String, val status: ArtStatus,
    val tries: Int, val nextTry: String?, val lastPlayed: String?,
)

/** How much one run may download: at most [maxImages] and about [maxBytes], and never push the run's whole network use past [runCapBytes]. */
data class ArtBudget(val maxImages: Int = 8, val maxBytes: Long = 400_000, val runCapBytes: Long = 900_000) {
    /** The budget for a run that has already used [rxSoFar] bytes on its sources. */
    fun forRun(rxSoFar: Long): ArtBudget = copy(maxBytes = minOf(maxBytes, maxOf(0L, runCapBytes - maxOf(0L, rxSoFar))))

    /** True while another image may be started after [count] images and [bytes] bytes. */
    fun allows(count: Int, bytes: Long): Boolean = count < maxImages && bytes < maxBytes
}

object ArtPlanner {
    /** Games played this recently are "recent": art for them is fetched first and never evicted. */
    val RECENT: Duration = Duration.ofDays(30)

    /** Backdrops and logos (only shown on the detail page) are fetched for games played within this long; older games keep a poster only. */
    val ACTIVE: Duration = Duration.ofDays(365)

    /** After a failure: 2 h, 4 h, 8 h ... capped at a week. */
    fun backoff(tries: Int): Duration = Duration.ofHours(2L shl minOf(maxOf(tries - 1, 0), 8)).coerceAtMost(Duration.ofDays(7))

    val NONE_RETRY: Duration = Duration.ofDays(30)
    val EVICTED_RETRY: Duration = Duration.ofDays(30)

    private fun Duration.coerceAtMost(max: Duration) = if (this > max) max else this

    private fun daysSince(lastPlayed: String?, now: Instant): Long? {
        val d = try { java.time.LocalDate.parse(lastPlayed ?: return null) } catch (e: java.time.format.DateTimeParseException) { return null }
        return now.atZone(java.time.ZoneOffset.UTC).toLocalDate().toEpochDay() - d.toEpochDay()
    }

    fun isRecent(lastPlayed: String?, now: Instant): Boolean = daysSince(lastPlayed, now)?.let { it <= RECENT.toDays() } ?: false

    /** Priority tier, lower first: recent posters, recent logos, recent backdrops, then the same for older games. Dormant games get posters only (null). */
    private fun tier(r: ArtJobRow, now: Instant): Int? {
        val age = daysSince(r.lastPlayed, now)
        val recent = age != null && age <= RECENT.toDays()
        val active = age != null && age <= ACTIVE.toDays()
        if (r.role != ArtRole.POSTER && !active) return null
        val base = if (recent) 0 else 3
        return base + when (r.role) { ArtRole.POSTER -> 0; ArtRole.LOGO -> 1; ArtRole.BACKDROP -> 2 }
    }

    /** True when the row may be tried now: not downloaded, and any wait (backoff, "none" re-check) is over. */
    fun due(r: ArtJobRow, now: Instant): Boolean {
        if (r.status == ArtStatus.OK) return false
        val t = r.nextTry?.let { try { Instant.parse(it) } catch (e: java.time.format.DateTimeParseException) { null } } ?: return true
        return !t.isAfter(now)
    }

    /**
     * The downloads to try this run, in order: due rows only, recently played games first (tiers above), most recently played first within a
     * tier, then by key so the order is stable. At most [limit] rows (the caller stops earlier when the byte budget runs out); [cacheFull]
     * (the cache is near its cap) allows only recent games, so a full cache does not churn.
     */
    fun plan(rows: List<ArtJobRow>, now: Instant, limit: Int, cacheFull: Boolean = false): List<ArtJobRow> =
        rows.mapNotNull { r -> if (!due(r, now)) null else tier(r, now)?.let { it to r } }
            .filter { (t, _) -> !cacheFull || t < 3 }
            .sortedWith(
                compareBy<Pair<Int, ArtJobRow>> { it.first }
                    .thenByDescending { it.second.lastPlayed ?: "" }
                    .thenBy { it.second.source }.thenBy { it.second.sourceGameId }.thenBy { it.second.role.ordinal },
            )
            .take(limit).map { it.second }

    /** What to record after an attempt that did not work. [permanent] is a 404/410; otherwise the failure count rises and the next try backs off. */
    fun afterFailure(r: ArtJobRow, permanent: Boolean, now: Instant): Triple<ArtStatus, Int, String> =
        if (permanent) Triple(ArtStatus.NONE, 0, now.plus(NONE_RETRY).toString())
        else Triple(ArtStatus.FAILED, r.tries + 1, now.plus(backoff(r.tries + 1)).toString())
}

/** A cached file, for eviction. [recent] files belong to a game played within [ArtPlanner.RECENT] and are never evicted. [mtime] is when it was last shown. */
data class ArtFileInfo(val name: String, val bytes: Long, val mtime: Long, val recent: Boolean)

object ArtCache {
    const val CAP_BYTES = 30L * 1024 * 1024

    /** At or above this the planner only fetches for recent games. */
    const val FULL_FRACTION = 0.9

    fun isFull(total: Long, cap: Long = CAP_BYTES): Boolean = total >= cap * FULL_FRACTION

    /** The files to delete so the cache is back under 80% of [cap]: least recently shown first, recent games' files never. Empty while under [cap]. */
    fun evict(files: List<ArtFileInfo>, cap: Long = CAP_BYTES): List<ArtFileInfo> {
        var total = files.sumOf { it.bytes }
        if (total <= cap) return emptyList()
        val target = (cap * 0.8).toLong()
        val out = ArrayList<ArtFileInfo>()
        for (f in files.filter { !it.recent }.sortedWith(compareBy({ it.mtime }, { it.name }))) {
            if (total <= target) break
            out.add(f); total -= f.bytes
        }
        return out
    }
}

/** A stored, downloaded image of one key, as the page chooser sees it. [version] changes when the file is replaced (cache busting). */
data class ArtRow(val source: String, val sourceGameId: String, val role: ArtRole, val shape: ArtShape, val width: Int, val height: Int, val version: Long)
