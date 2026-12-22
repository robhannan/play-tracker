package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.igdb.BulkPlayed
import io.github.robhannan.playtracker.core.igdb.IgdbCandidate
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.report.Html.esc

/** "Add played games" in the Library: browse a platform or paste a list, tick what you played, save them all as Played (`bulk-played.ts`). */
internal object BulkPlayedView {
    /** Opens the dialog: a quiet text link at the right of the Library's heading. */
    const val ENTRY = """<button type="button" id="bulk-open" aria-haspopup="dialog" title="Browse a platform or paste a list, for older consoles and anything no source tracks">+ Add played games</button>"""

    fun dialog() = buildString {
        append("""<dialog id="bulk-dialog" aria-labelledby="bulk-title"><div class="bulk-frame">
            <div class="bulk-head"><h2 id="bulk-title">Add played games</h2>
            <button type="button" class="bulk-close" aria-label="Close"><svg width="20" height="20" viewBox="0 0 20 20" aria-hidden="true"><path d="M5 5 15 15M5 15 15 5" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg></button>
            <div class="bulk-tabs" role="tablist"><button type="button" role="tab" id="bulk-tab-browse" aria-controls="bulk-browse" aria-selected="true">Browse a platform</button>
            <button type="button" role="tab" id="bulk-tab-paste" aria-controls="bulk-paste" aria-selected="false">Paste a list</button></div></div>
            <div class="bulk-scroll">
            <div id="bulk-browse" role="tabpanel" aria-labelledby="bulk-tab-browse"><form class="bulk-bar" id="bulk-browse-form">""")
        platformSelect(this, "bulk-platform", "Platform", null)
        append("""<input type="search" id="bulk-filter" maxlength="100" placeholder="Filter by name" aria-label="Filter by name" autocomplete="off">
            <button type="submit">Show</button></form>
            <p class="small muted">Most-rated games on IGDB first. Tap the ones you played.</p>
            <div class="bulk-grid" id="bulk-browse-grid"></div><p class="msg" role="status"></p>
            <button type="button" class="quiet bulk-more" id="bulk-more" hidden>Show more</button></div>
            <div id="bulk-paste" role="tabpanel" aria-labelledby="bulk-tab-paste" hidden><form id="bulk-paste-form">
            <label for="bulk-text">One game a line. Add a platform or year after a semicolon or in brackets.</label>
            <textarea id="bulk-text" rows="7" spellcheck="false" placeholder="Ico; PS2&#10;Halo: Combat Evolved (Xbox, 2001)&#10;Pikmin - GameCube"></textarea>
            <div class="bulk-bar">""")
        platformSelect(this, "bulk-default", "Platform for lines without one", "Lines without a platform: unknown")
        append("""<button type="submit">Find matches</button></div></form>
            <p class="msg" role="status"></p><div id="bulk-matches"></div></div>
            </div><div class="bulk-foot"><span id="bulk-count" role="status">None selected</span><button type="button" id="bulk-save" disabled>Save as played</button></div>
            </div></dialog>""")
    }

    private fun platformSelect(sb: StringBuilder, id: String, label: String, none: String?) {
        sb.append("""<select id="$id" aria-label="${esc(label)}">""")
        if (none != null) sb.append("""<option value="">${esc(none)}</option>""")
        for ((brand, ids) in PlayedPlatforms.browseGroups()) {
            sb.append("""<optgroup label="${esc(brand)}">""")
            for (p in ids) sb.append("""<option value="$p"${if (none == null && p == 8) " selected" else ""}>${esc(PlayedPlatforms.name(p))}</option>""")
            sb.append("</optgroup>")
        }
        sb.append("</select>")
    }

    /** One game. [owned] says why it can't be picked ("Played", "In library"); [group] makes the cards of one pasted line exclusive. */
    private fun card(sb: StringBuilder, game: IgdbCandidate, platform: Int?, owned: String?, pressed: Boolean = false, group: String? = null) {
        val cover = game.coverId?.takeIf(IgdbMeta.imageId::matches)?.let { """<img loading="lazy" src="${esc(IgdbCover.ref(it).src)}" alt="">""" } ?: "<span></span>"
        val name = esc(game.name)
        val facts = listOfNotNull(game.year?.toString(), owned).joinToString(" · ")
        if (owned != null) {
            sb.append("""<div class="bulk-card owned">$cover<b>$name</b><small>${esc(facts)}</small></div>""")
            return
        }
        sb.append("""<button type="button" class="bulk-card" data-id="${game.id}" data-name="$name" data-platforms="${platform ?: ""}"""")
        if (group != null) sb.append(""" data-group="$group"""")
        sb.append(""" aria-pressed="$pressed">$cover<b>$name</b><small>${esc(facts)}</small></button>""")
    }

    fun browse(games: List<IgdbCandidate>, platform: Int, owned: Map<Long, String>) = buildString {
        for (g in games) card(this, g, platform, owned[g.id])
    }

    /** Pasted lines from [start] on: the accepted match ticked, other candidates to choose from instead, or none. */
    fun matches(results: List<BulkPlayed.LineMatch>, start: Int, owned: Map<Long, String>) = buildString {
        results.forEachIndexed { i, r ->
            val line = r.line
            val facts = listOfNotNull(line.platform?.let(PlayedPlatforms::name), line.year?.toString())
            val pick = r.pick?.takeIf { it !in owned }
            val state = when {
                r.candidates.isEmpty() -> "No match on IGDB"
                r.pick != null && r.pick in owned -> "Already " + owned.getValue(r.pick).lowercase()
                pick != null -> "Matched"
                else -> "Pick the right game"
            }
            val cls = if (pick != null) "ok" else if (r.candidates.isEmpty()) "bad" else ""
            append("""<div class="bulk-line" role="group" aria-label="${esc(line.title)}"><p><b>${esc(line.title)}</b>""")
            if (facts.isNotEmpty()) append(" · ").append(esc(facts.joinToString(" · ")))
            append(""" <span class="bulk-state $cls">$state</span></p>""")
            if (r.candidates.isNotEmpty()) {
                append("""<div class="bulk-grid">""")
                for (c in r.candidates) card(this, c, line.platform, owned[c.id], c.id == pick, "g${start + i}")
                append("</div>")
            }
            append("</div>")
        }
    }

    const val CSS = """
.lib-head{display:flex;align-items:baseline;justify-content:space-between;gap:12px}
#bulk-open{flex:none;background:none;border:0;padding:8px 0;min-height:0;font:inherit;font-size:.85rem;color:var(--muted);text-decoration:underline;text-underline-offset:3px;cursor:pointer}
#bulk-open:hover,#bulk-open:focus-visible{color:var(--text)}
#bulk-dialog{--poster-ratio:calc(264 / 374);--poster-radius:10px;padding:0;background:var(--surface);color:var(--text);border:1px solid var(--border);border-radius:22px;width:min(96%,760px);max-height:92vh;max-height:92dvh;overflow:hidden;box-shadow:0 20px 64px #0006}
#bulk-dialog::backdrop{background:#090616a6;backdrop-filter:blur(5px)}
.bulk-frame{display:flex;flex-direction:column;max-height:90vh;max-height:90dvh}
.bulk-head{position:relative;padding:18px 18px 0}
.bulk-head h2{margin:0 48px 12px 0;font-size:1.3rem}
.bulk-close{position:absolute;top:10px;right:10px;width:44px;height:44px;display:grid;place-items:center;border:0;background:none;color:var(--muted);padding:0}
.bulk-tabs{display:flex;gap:4px;border-bottom:1px solid var(--border)}
.bulk-tabs button{flex:1;border:0;border-bottom:3px solid transparent;border-radius:0;background:none;color:var(--muted);min-height:44px;font-weight:600}
.bulk-tabs button[aria-selected=true]{color:var(--accent);border-bottom-color:currentColor}
.bulk-scroll{overflow:auto;overscroll-behavior:contain;padding:14px 18px;flex:1}
.bulk-bar{display:flex;gap:8px;flex-wrap:wrap;align-items:center}
.bulk-bar select,.bulk-bar input{flex:1 1 160px;min-height:44px;min-width:0}
.bulk-bar button{min-height:44px;border-radius:24px;padding:6px 18px}
#bulk-paste label{display:block;font-size:.9rem;margin-bottom:6px}
#bulk-text{width:100%;box-sizing:border-box;font:inherit;font-size:.92rem;padding:10px;border-radius:12px;border:1px solid var(--border);background:var(--raised);color:var(--text);margin-bottom:8px;resize:vertical}
.bulk-grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(30%,112px),1fr));gap:12px 10px;margin:10px 0}
.bulk-card{display:flex;flex-direction:column;gap:3px;text-align:left;padding:4px;border-radius:12px;border:2px solid transparent;background:none;color:inherit;position:relative;min-width:0;overflow-wrap:anywhere;font-size:.85rem}
.bulk-card img,.bulk-card>span{display:block;width:100%;aspect-ratio:var(--poster-ratio);object-fit:cover;border-radius:var(--poster-radius);background:var(--raised)}
.bulk-card small{color:var(--muted);font-size:.78rem}
.bulk-card[aria-pressed=true]{border-color:var(--accent);background:var(--accent-bg)}
.bulk-card[aria-pressed=true]:after{content:"✓";position:absolute;top:8px;right:8px;width:26px;height:26px;display:grid;place-items:center;border-radius:50%;background:var(--btn);color:var(--btnfg);font-weight:700}
.bulk-card.owned{opacity:.55}
.bulk-line{border-top:1px solid var(--border);padding-top:10px;margin-top:10px}
.bulk-line p{margin:0;font-size:.92rem}
.bulk-state{display:inline-block;font-size:.78rem;color:var(--muted);margin-left:4px}
.bulk-state.ok{color:var(--ok)}.bulk-state.bad{color:var(--bad)}
.bulk-more{width:100%;min-height:44px;color:var(--accent)}
#bulk-dialog .msg:empty{display:none}
.bulk-foot{display:flex;align-items:center;gap:12px;justify-content:space-between;border-top:1px solid var(--border);padding:12px 18px}
#bulk-count{font-size:.9rem;color:var(--muted)}
#bulk-save{border-radius:24px;min-height:44px;padding:6px 20px}
@media(max-width:540px){#bulk-dialog{width:100%;max-width:100%;max-height:100dvh;height:100dvh;border-radius:0}.bulk-frame{max-height:100dvh;height:100%}}
"""
}
