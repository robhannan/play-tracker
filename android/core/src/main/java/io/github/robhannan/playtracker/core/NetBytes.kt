// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core

/**
 * Bytes moved between two readings of a cumulative counter (`TrafficStats.getUidRxBytes` and friends). Null when either reading is
 * `UNSUPPORTED` (-1) or the counter went backwards (reboot), so a bad reading is stored as "unknown", not as a huge or negative number.
 */
fun byteDelta(before: Long, after: Long): Long? = if (before < 0 || after < before) null else after - before
