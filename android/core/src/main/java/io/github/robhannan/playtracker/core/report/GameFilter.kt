// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.ach.AchRow
import io.github.robhannan.playtracker.core.ach.StoryState
import io.github.robhannan.playtracker.core.igdb.IgdbBrief
import io.github.robhannan.playtracker.core.report.Html.esc
import java.time.LocalDate

/**
 * Sorting and filtering of the Games list, all in the browser (no request, no re-render). The server renders each card once with a few short
 * data attributes ([attrs]); the controls ([controls]) and the script ([JS]) work on those. State lives in the URL hash
 * (`#games?sort=total&dir=desc&p=ps5,switch2&c=done&t=10-50&s=30d&q=zelda`), never in storage, and the access token is not in the URL.
 * Without JS the controls stay hidden and the list is in its default order.
 *
 * Card attributes (a missing one means none/zero): `p` platform ids, space separated; `t` total minutes (lifetime + tracked); `k` tracked minutes;
 * `l` last played (date); `f` first played (date); `d` play days (summed over platforms); `a` best achievement percent; `c` completion: `1` = at least
 * one source with achievement data is completed, `0` = has achievement data, none completed; no `c` = no achievement data. `z` = every distinct list is complete.
 * `u` = `1` when the game's play time is **unknown** on every platform (not zero: such games sort last by total in both directions, match no playtime
 * range and only the "Unknown" option); `x` = `1` when `l`/`f` are approximate, taken from the first and last achievement unlock because nothing was
 * tracked (Xbox titles of unknown time; see `XboxDates`).
 * IGDB details (stored with the game, read in one query for the whole list): `w` story state (`f` finished, `n` not finished, `x` no story; no `w` = not known) and `e` the day the story was finished (`YYYY-MM-DD`, finished games with a known date only);
 * `g` genre tokens ([IgdbView.slug]), space separated; `r` first release date
 * (`YYYY-MM-DD`); a game without them has neither attribute, matches no genre and sorts last by release date.
 * Links ([missing]): `o` the links the game lacks, space separated: `s` no SteamGridDB match (choosing the platform art counts as linked), `i` no IGDB match,
 * `a` a match needs the user's pick (the tile's warning badge); no `o` = nothing missing. The "Metadata error" filter is shown only when some game lacks one.
 */
internal object GameFilter {
    internal val ORDER = listOf("ps5", "ps4", "switch2", "switch", "xbox", "steam", "ea", "pc", "deck", "mac", "android")

    /** The ` data-p=".." data-t=".."` run for one game's card; [totals] are all its platform totals. */
    fun attrs(
        sb: StringBuilder, totals: List<ReportTotal>, last: String?, ach: List<AchRow>?, igdb: IgdbBrief? = null,
        story: StoryBrief? = null, zone: java.time.ZoneId = io.github.robhannan.playtracker.core.LocalZone.current,
        platforms: Collection<String> = totals.map { it.platform },
    ) {
        if (story != null && story.state != StoryState.UNKNOWN) {
            sb.append(" data-w=\"").append(when (story.state) { StoryState.FINISHED -> "f"; StoryState.NOT_FINISHED -> "n"; else -> "x" }).append('"')
            if (story.state == StoryState.FINISHED) StoryView.day(story.finishedAt, zone)?.let { sb.append(" data-e=\"").append(it).append('"') }
        }
        if (igdb != null) {
            val g = igdb.genres.map(IgdbView::slug).filter { it.isNotEmpty() }.distinct()
            if (g.isNotEmpty()) sb.append(" data-g=\"").append(esc(g.joinToString(" "))).append('"')
            if (igdb.released != null) sb.append(" data-r=\"").append(esc(igdb.released)).append('"')
        }
        if (platforms.isNotEmpty()) sb.append(" data-p=\"").append(esc(platforms.joinToString(" "))).append('"')
        val tracked = totals.sumOf { it.trackedMinutes }
        val total = totals.sumOf { it.lifetimeMinutes ?: 0 } + tracked
        if (total > 0) sb.append(" data-t=\"").append(total).append('"')
        if (tracked > 0) sb.append(" data-k=\"").append(tracked).append('"')
        last?.let { sb.append(" data-l=\"").append(esc(it)).append('"') }
        totals.flatMap { listOfNotNull(it.firstPlayed, it.trackedSince) }.map { it.take(10) }.filter { it.length == 10 }.minOrNull()
            ?.let { sb.append(" data-f=\"").append(esc(it)).append('"') }
            ?: AchView.span(ach)?.let { sb.append(" data-f=\"").append(it.first).append('"') }
        val span = if (last == null) AchView.span(ach, zone) else null
        if (Fmt.allUnknown(totals)) sb.append(" data-u=\"1\"")
        if (span != null) sb.append(" data-l=\"").append(span.last).append("\" data-x=\"1\"")
        val days = totals.sumOf { it.trackedDays }
        if (days > 0) sb.append(" data-d=\"").append(days).append('"')
        if (!ach.isNullOrEmpty()) {
            val lists = AchView.distinctLists(ach)
            if (lists.all { it.completed }) sb.append(" data-z=\"1\"")
            sb.append(" data-a=\"").append(lists.maxOf { if (it.completed) 100 else it.percent }).append("\" data-c=\"").append(if (lists.any { it.completed }) 1 else 0).append('"')
        }
    }

    /** Link tokens for the `o` attribute, in [LINKS] order: what [art] (null: nothing stored) is missing. */
    fun missing(art: GameArt?): List<String> = listOfNotNull(
        "s".takeIf { art?.sgdb == null },
        "i".takeIf { art?.igdb != true },
        "a".takeIf { art?.attention != null },
    )

    private val LINKS = listOf("s" to "No SteamGridDB", "i" to "No IGDB", "a" to "Needs a pick")

    /** Thresholds the script compares dates against, as attributes of the list. */
    fun listAttrs(sb: StringBuilder, today: LocalDate) {
        sb.append(" data-y=\"").append(today.year).append("-01-01\" data-m=\"").append(today.minusDays(30)).append('"')
    }

    private fun ordered(platforms: Set<String>) = ORDER.filter { it in platforms } +
        platforms.filter { it !in ORDER }.sortedBy { PlayedPlatforms.filterName(it, false).lowercase() }

    /** One toggle per platform id present (a single "PC" unless both the Steam and Xbox PC platforms exist). */
    private fun chips(sb: StringBuilder, present: Set<String>) {
        val both = Fmt.pcBoth(present)
        sb.append("<div class=\"pfs\" role=\"group\" aria-label=\"Platforms\">")
        for (p in ordered(present))
            sb.append("<button type=\"button\" class=\"pf\" aria-pressed=\"false\" data-p=\"").append(esc(p)).append("\"><i class=\"d ").append(Html.pcls(p)).append("\"></i>")
                .append(esc(PlayedPlatforms.filterName(p, both))).append("</button>")
        sb.append("</div>")
    }

    private fun select(sb: StringBuilder, id: String, label: String, opts: List<Pair<String, String>>) {
        sb.append("<label class=\"fl\"><span>").append(label).append("</span><select id=\"").append(id).append("\">")
        for ((v, t) in opts) sb.append("<option value=\"").append(v).append("\">").append(t).append("</option>")
        sb.append("</select></label>")
    }

    /** Controls for sorting and for the platform, completion, playtime and played filters, a count and a reset; hidden until the script runs. */
    fun controls(sb: StringBuilder, platforms: Set<String>, genres: List<Pair<String, String>> = emptyList(), release: Boolean = false, story: Boolean = false, links: Set<String> = emptySet()) {
        sb.append("""<div class="fx" id="gfx" hidden><div class="search-row">
            <label class="search"><svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="10" cy="10" r="7"/><path d="M15 15L21 21"/></svg>
            <input id="q" type="search" placeholder="Search games" aria-label="Search games" autocomplete="off"></label>
            <div class="layouts" role="group" aria-label="Games layout">
            <button type="button" data-layout="list" aria-label="List view" title="List view" aria-pressed="false"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 6h1m4 0h11M4 12h1m4 0h11M4 18h1m4 0h11"/></svg></button>
            <button type="button" data-layout="grid" aria-label="Cover grid" title="Cover grid" aria-pressed="true"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z"/></svg></button>
            </div>${BulkPlayedView.ENTRY}</div>
            <div class="shortcuts" role="group" aria-label="Quick filters">
            <button type="button" data-shortcut="fav" aria-pressed="false"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 21 3.7 12.7C-2 7 5.8-.5 11 5l1 1 1-1c5.2-5.5 13 2 7.3 7.7Z"/></svg>Favourites</button>
            <button type="button" data-shortcut="finished" aria-pressed="false" title="Completed story"${if (story) "" else " disabled"}>${Overview.FINISHED}Completed</button>
            <button type="button" data-shortcut="prog" aria-pressed="false" title="Achievements in progress"><svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9" opacity=".3"/><path d="M12 3a9 9 0 1 1-9 9"/></svg>In progress</button>
            <button type="button" data-shortcut="done" aria-pressed="false" title="100% on any list or by hand">${Overview.PERFECT}100%</button>
            </div><div class="quick">""")
        sb.append("""<div class="sort-pair">""")
        select(sb, "gs", "Sort", listOf("last" to "Last played", "total" to "Total playtime", "tracked" to "Tracked playtime", "name" to "Name A–Z",
            "ach" to "Achievement progress", "first" to "First played", "days" to "Days played") + (if (release) listOf("release" to "Release date") else emptyList()) + (if (story) listOf("story" to "Completed (story)") else emptyList()))
        sb.append("""<button type="button" id="gd" class="quiet"></button></div>""")
        val choices = ordered(platforms)
        val both = Fmt.pcBoth(platforms)
        select(sb, "device", "Platform", listOf("" to "All platforms") + choices.map { esc(it) to esc(PlayedPlatforms.filterName(it, both)) })
        if (story) select(sb, "gw", "Story", listOf("" to "Story status", "f" to "Completed", "n" to "Not completed", "x" to "No story", "u" to "Not known"))
        sb.append("""</div>
            <details id="gfd"><summary title="More filters"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 7h4m4 0h10M3 17h10m4 0h4"/><circle cx="9" cy="7" r="2"/><circle cx="15" cy="17" r="2"/></svg>More filters<span id="gfn"></span></summary><div class="frow">""")
        select(sb, "gc", "Achievements", listOf("" to "All", "perfect" to "100% on all lists", "done" to "100% on any list or by hand", "prog" to "In progress", "has" to "Has achievements", "none" to "No achievement data"))
        select(sb, "gt", "Playtime", listOf("" to "Any", "0-1" to "&lt; 1 h", "1-10" to "1–10 h", "10-50" to "10–50 h", "50-100" to "50–100 h", "100-" to "100 h+", "unk" to "Unknown"))
        select(sb, "gp", "Played", listOf("" to "Any time", "year" to "This year", "30d" to "Last 30 days", "never" to "Never tracked"))
        if (genres.isNotEmpty()) select(sb, "gg", "Genre", listOf("" to "All") + genres.map { it.first to esc(it.second) })
        if (links.isNotEmpty()) select(sb, "gl", "Metadata error", listOf("" to "All", "any" to "Missing any") + LINKS.filter { it.first in links })
        sb.append("</div>")
        if (platforms.isNotEmpty()) chips(sb, platforms)
        sb.append("</details>")
        sb.append("""<div class="fstat small muted"><span id="gcount" role="status" aria-live="polite"></span>
            <button type="button" id="grs" class="quiet link" hidden>Reset</button></div>
            </div>""")
    }

    /** Shown by the script when nothing matches (outside the list so the cards stay its only children). */
    const val EMPTY = "<p class=\"muted\" id=\"gempty\" hidden>No games match. <button type=\"button\" class=\"quiet link\" data-gr=\"1\">Reset filters</button>${BulkPlayedView.FIND}</p>"

    const val CSS = """
.fx{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:10px;align-items:center;margin:0 0 18px}
.search-row{grid-column:1/-1;display:flex;gap:10px;align-items:center}
.shortcuts{grid-column:1/-1;display:flex;flex-wrap:wrap;gap:8px}
.shortcuts button{display:inline-flex;align-items:center;justify-content:center;gap:6px;min-height:38px;padding:6px 13px;border-radius:24px;font-size:.82rem;font-weight:550;color:var(--text);border-color:var(--border);background:transparent}
.shortcuts button[aria-pressed=true]{background:var(--accent-bg);color:var(--accent);border-color:currentColor}
.fx .shortcuts svg{width:16px;height:16px;color:var(--accent)}
.fx .shortcuts use{stroke:none;fill:currentColor}
.fx [data-shortcut=done] svg{color:var(--gold)}
.fx [data-shortcut=fav] svg{color:var(--bad)}
.fx [data-shortcut=fav][aria-pressed=true] svg{fill:currentColor}
@media(hover:hover){.shortcuts button:enabled:hover{border-color:var(--accent)}}
.fx .search{position:relative;min-width:0;flex:1}
.quick{display:flex;align-items:center;gap:8px;min-width:0;overflow-x:auto;padding:4px;margin:-4px;scrollbar-width:thin}
.quick>.fl,.sort-pair{flex:none}
.frow{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,155px),1fr));gap:10px}
.fx svg{width:18px;height:18px;fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
.search svg{position:absolute;left:14px;top:13px;color:var(--muted);pointer-events:none}
#q,.fl select,#gd{border:1px solid var(--border);border-radius:12px;background-color:var(--raised);height:44px;font-size:.87rem;width:100%;color:var(--text)}
#q{padding-left:40px;background:var(--surface);font-size:1rem}
#q::placeholder{color:var(--muted)}
.fl{min-width:0;position:relative;display:flex;flex-direction:column;gap:5px;color:var(--muted);font-size:.77rem}
.fl select{appearance:none;-webkit-appearance:none;padding:0 30px 0 12px;flex:none;text-overflow:ellipsis}
.fl:after{content:"";position:absolute;right:14px;bottom:20px;width:6px;height:6px;border:solid currentColor;border-width:0 1.7px 1.7px 0;transform:rotate(45deg);pointer-events:none}
.quick .fl span{position:absolute;width:1px;height:1px;overflow:hidden;clip-path:inset(50%)}
.quick select,#gd{height:38px;font-size:.82rem;border-radius:24px}
.quick .fl:after{bottom:17px}
.quick select{width:145px;field-sizing:content;min-width:110px;max-width:210px}
@supports(field-sizing:content){.quick select{width:auto}}
.sort-pair{display:flex}
.sort-pair .fl{flex:1}
.sort-pair select{border-radius:24px 0 0 24px}
#gd{width:auto;border-radius:0 24px 24px 0;border-left:0;padding:0 11px;font-size:.8rem;color:var(--accent)}
#gfd{grid-area:3/2;justify-self:end}
#gfd>summary{display:flex;max-width:100%;align-items:center;gap:6px;width:fit-content;min-height:40px;list-style:none;font-weight:600}
#gfd>summary:after{content:"";width:6px;height:6px;border:solid currentColor;border-width:0 1.5px 1.5px 0;transform:rotate(45deg);margin-bottom:3px}
#gfd[open]>summary:after{transform:rotate(225deg);margin-bottom:-3px}
#gfn:empty{display:none}
#gfd>summary::-webkit-details-marker{display:none}
.fx:has(#gfd[open]) .quick{grid-column:1/-1}
#gfd[open]{grid-area:4/1/5/-1;justify-self:stretch;padding-bottom:12px;border-bottom:1px solid var(--border)}
#gfd[open] summary{margin-bottom:6px}
.fstat:has(#grs[hidden]){display:none}
.fstat{grid-column:1/-1;display:flex;align-items:center;justify-self:end;flex-wrap:wrap;gap:6px;font-variant-numeric:tabular-nums}
.layouts{display:flex;padding:3px;border-radius:12px;background:var(--raised)}
.layouts button{display:grid;place-items:center;background:none;border:0;color:var(--muted);width:40px;height:36px;padding:0;border-radius:9px}
.layouts [aria-pressed=true]{color:var(--btnfg);background:var(--btn)}
#gempty{text-align:center;padding:36px 12px;background:var(--raised);border-radius:var(--r)}
@media(max-width:660px){
 .frow{grid-template-columns:repeat(2,minmax(0,1fr))}
 .fl select{font-size:.8rem}
 .fx{gap:8px}
 .layouts button{width:36px}
 .shortcuts{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:6px}
 .shortcuts button{padding:5px;font-size:.8rem}
 #gfd:not([open])>summary{font-size:0;gap:0;width:38px;min-height:38px;justify-content:center;border-radius:50%;background:var(--accent-bg)}
 #gfd:not([open])>summary:after{display:none}
 #gfd:not([open]) #gfn:not(:empty):before{content:"";display:block;width:6px;height:6px;border-radius:50%;background:var(--accent);margin:-16px -6px 0 0}
}
@media(max-width:660px){
 .quick{grid-area:3/1/4/-1;display:grid;grid-template-columns:repeat(2,minmax(0,1fr));overflow:visible}
 .sort-pair{grid-column:1/-1;margin-right:46px}
 .quick .fl,.quick select{min-width:0;width:100%;max-width:none}
 .quick>.fl:only-of-type{grid-column:1/-1}
 #gfd:not([open]){align-self:start;grid-row:3}
 .fx:has(#gfd[open]) .sort-pair{margin:0}
}
@media(max-width:380px){
 .search-row{flex-wrap:wrap;justify-content:space-between}
 .fx .search{flex-basis:100%}
}
@media(forced-colors:active){.fl:after{display:none}.fl select{appearance:auto}}
.pfs{display:flex;flex-wrap:wrap;gap:6px;margin:8px 0 2px}
button.pf{display:inline-flex;align-items:center;gap:6px;font-size:.8rem;font-weight:500;padding:7px 12px;border-radius:999px;background:transparent;color:var(--text);border:1px solid var(--border)}
button.pf[aria-pressed=true]{border-color:var(--accent);background:var(--accent-bg);color:var(--accent)}
button.link{border:0;padding:0 2px;font-weight:500;text-decoration:underline}

@media print{.fx{display:none}}
"""

    /** The page script: `src/main/ts/game-filter.ts`, compiled by `tsc` at build time. */
    val JS: String get() = WebScripts.GAME_FILTER
}
