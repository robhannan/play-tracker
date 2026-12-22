// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

/** Local controls for the achievement page. Without JavaScript the complete server-ordered list stays visible. */
internal object AchFilter {
    const val CONTROLS = """
<div id="achfilters" hidden>
  <input type="search" id="aq" aria-label="Search achievements" placeholder="Search names and descriptions" autocomplete="off">
  <label>Status<select id="astatus"><option value="">All</option><option value="1">Unlocked</option><option value="0">Locked</option></select></label>
  <label>Sort by<select id="asort">
    <option value="new">Newest first</option><option value="old">Oldest first</option>
    <option value="az">Name A–Z</option><option value="za">Name Z–A</option>
    <option value="rare">Rarest first</option><option value="common">Most common first</option>
  </select></label>
  <label hidden>Platform<select id="aplatform"><option value="">All platforms</option></select></label>
  <div class="achresults"><span class="small muted" role="status" id="acount"></span><button class="quiet" type="button" id="areset">Reset</button></div>
</div>"""

    const val CSS = """
#achfilters{display:grid;grid-template-columns:minmax(0,2fr) minmax(0,3fr);gap:8px 10px}
#achfilters label{font-size:.85rem;color:var(--muted)}
#achfilters select{display:block;width:100%;margin-top:4px;font-size:.95rem;padding:8px}
#aq,#achfilters label:last-of-type,.achresults{grid-column:1/-1}
.achresults{display:flex;align-items:center;justify-content:space-between;gap:8px}
#areset{font-size:.85rem;padding:5px 12px}
"""

    /** The page script: `src/main/ts/ach-filter.ts`, compiled by `tsc` at build time. */
    val JS: String get() = WebScripts.ACH_FILTER
}
