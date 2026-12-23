// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.sources.PsnSchedule
import org.json.JSONException
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/**
 * `POST /v1/refresh`: the TV watcher (`tv/play-tracker-tv.js`) saw a console's input stop being used (picture gone, input changed, TV off)
 * after some play, so the job runs soon instead of at its next hourly window. The request is a nudge, not data: it carries no secret,
 * writes nothing, and only books one early collect run, so it needs no token (the TV then holds no secret). The bounds below keep a
 * chatty or hostile sender on the LAN cheap: at most one early run per [COOLDOWN], and the PSN titles list (about 692 KB) is forced
 * only when the last fetch is older than [PSN_MIN_GAP].
 */
object Refresh {
    /** The consoles the TV knows, and the source each one's play comes from. */
    enum class Console(val wire: String, val source: String) {
        PS5("ps5", "psn"), XBOX("xbox", "xbox"), SWITCH("switch", "nintendo");

        companion object {
            fun parse(s: String?): Console? = entries.firstOrNull { it.wire == s }
        }
    }

    /** Wait this long after the console stops before fetching: the consoles upload their play time to the platform when a session ends, not instantly. */
    val DELAY: Duration = Duration.ofMinutes(3)

    /** At most one early run per this long. A second request inside it moves the booked run, it never adds one. */
    val COOLDOWN: Duration = Duration.ofMinutes(10)

    /** The forced PSN fetch is skipped when the titles list was fetched more recently than this (the run then still fetches Xbox and Nintendo). */
    val PSN_MIN_GAP: Duration = Duration.ofMinutes(10)

    const val MAX_BODY = 1024

    /** The JobInfo extra that asks the run to force the PSN titles fetch ([forcePsn] still applies its gap). */
    const val EXTRA_FORCE_PSN = "force_psn"

    /** Parses `{"console":"ps5"|"xbox"|"switch", ...}` (other fields ignored). */
    fun parseBody(body: String): Console {
        val o = try { JSONObject(body) } catch (e: JSONException) { throw InvalidObservation("body is not a JSON object") }
        return Console.parse(o.optString("console", "")) ?: throw InvalidObservation("console must be ps5, xbox or switch")
    }

    /** When the early run starts: [DELAY] from [now], but never sooner than [COOLDOWN] after the previous early run ([lastRunAt], null if none). */
    fun runAt(now: Instant, lastRunAt: Instant?): Instant {
        val soonest = now.plus(DELAY)
        val cool = lastRunAt?.plus(COOLDOWN) ?: return soonest
        return if (cool.isAfter(soonest)) cool else soonest
    }

    /** Whether an early run asked to force PSN does so, given the psn `source_state` ([state]). */
    fun forcePsn(state: JSONObject?, now: Instant): Boolean {
        val last = PsnSchedule.titlesAt(state) ?: return true
        if (last.isAfter(now)) return true  // clock went back: as PsnSchedule
        return !now.isBefore(last.plus(PSN_MIN_GAP))
    }
}
