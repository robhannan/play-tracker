// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.derive

/**
 * Policy for "at most one derive run a minute" with no timer: the caller supplies the clock. [request] says how long to wait
 * before running (0 = now), or null when a run is already waiting and will pick this request up too (it reads the db when it
 * starts). [started] records a run starting, whoever triggered it, so the minute is counted from the latest start.
 */
class Debounce(private val minGapMs: Long) {
    private var lastStart: Long? = null
    private var waiting = false

    @Synchronized fun request(now: Long): Long? {
        if (waiting) return null
        waiting = true
        val last = lastStart ?: return 0L
        return (last + minGapMs - now).coerceIn(0L, minGapMs)
    }

    /** The waiting run is about to start (new requests after this schedule another). */
    @Synchronized fun woke() { waiting = false }

    @Synchronized fun started(now: Long) { lastStart = now }
}
