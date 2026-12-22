package io.github.robhannan.playtracker.core

import java.time.DateTimeException
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The time zone "a date" means (4.2): the local days of play days, weeks, the heatmap, the report's times, and the zone Nintendo is asked to count its
 * days in. Europe/London on the SHIELD, always. On the home server (WP15) it is Settings' value ([KEY]), else the machine's `TZ`; it is set at start and
 * when Settings changes it. Every `zone` parameter in core defaults to [current], read at each call.
 */
object LocalZone {
    val LONDON: ZoneId = ZoneId.of("Europe/London")

    /** Settings' value on the home server: a region id such as `Europe/Paris`. Not a secret, but kept in the same store as the other settings. */
    const val KEY = "time.zone"

    @Volatile var current: ZoneId = LONDON

    /** A region id ([ZoneId.of], so `Europe/Paris` or `UTC`), or null: fixed offsets like `+02:00` are refused, because they miss the clock changes. */
    fun parse(id: String?): ZoneId? {
        val t = id?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: return null
        return try { ZoneId.of(t).takeIf { it !is ZoneOffset } } catch (e: DateTimeException) { null }
    }

    /**
     * Derive's signature with the zone in it when it is not London, so the derived tables are rebuilt when the zone changes (Settings, or a new `TZ`),
     * while the SHIELD's stored signature stays as it was.
     */
    fun signature(sig: String, zone: ZoneId = current): String = if (zone == LONDON) sig else "$sig|tz=${zone.id}"
}
