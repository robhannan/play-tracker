// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

/** Paint only the summary. Let the browser wrap and position the actual card text (including
 * long titles), then draw at export resolution without foreignObject or a screenshot service. */
internal object ReplayDownload {
    /** The page script: `src/main/ts/replay-download.ts`, compiled by `tsc` at build time. */
    val JS: String get() = WebScripts.REPLAY_DOWNLOAD
}
