// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.igdb.BulkPlayed
import io.github.robhannan.playtracker.core.igdb.IgdbCandidate
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.report.Html.esc

/** "Add played games" in the Library: browse a platform or paste a list, tick what you played, save them all as Played (`bulk-played.ts`). */
object BulkPlayedView {
    /** Opens the dialog: a quiet text link at the right of the Library's heading. */
    private const val SEARCH = """<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="10" cy="10" r="7"/><path d="M15 15L21 21"/></svg>"""

    private const val PLUS = """<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 5v14M5 12h14"/></svg>"""

    /** Opens the dialog: a + after the Library's list/grid toggle, styled like it. */
    const val ENTRY = """<button type="button" id="bulk-open" class="bulk-entry" aria-haspopup="dialog" aria-label="Add played games" title="Add played games">$PLUS</button>"""

    /** The same, with words, for an empty Library (which has no toolbar). */
    const val ENTRY_TEXT = """<button type="button" id="bulk-open" class="quiet" aria-haspopup="dialog">+ Add played games</button>"""

    /** In the Library's "No games match": add what was searched for (the script names it and shows it only for a search). */
    const val FIND = """<button type="button" id="bulk-find" aria-haspopup="dialog" hidden></button>"""

    fun dialog() = buildString {
        append("""<dialog id="bulk-dialog" aria-labelledby="bulk-title"><div class="bulk-frame">
            <div class="bulk-head"><h2 id="bulk-title">Add played games</h2><p>For older consoles and anything no source tracks.</p>
            <button type="button" class="bulk-close" aria-label="Close"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M6 18L18 6"/></svg></button>
            <div class="bulk-tabs" role="tablist"><button type="button" role="tab" id="bulk-tab-browse" aria-controls="bulk-browse" aria-selected="true">Browse a platform</button>
            <button type="button" role="tab" id="bulk-tab-paste" aria-controls="bulk-paste" aria-selected="false">Paste a list</button></div></div>
            <div class="bulk-scroll">
            <div id="bulk-browse" role="tabpanel" aria-labelledby="bulk-tab-browse"><form class="bulk-bar" id="bulk-browse-form">""")
        platformSelect(this, "bulk-platform", "Platform", null)
        append("""<label class="bulk-search">$SEARCH<input type="search" id="bulk-filter" maxlength="100" placeholder="Filter by name" aria-label="Filter by name" autocomplete="off" enterkeyhint="search"></label></form>
            <p class="bulk-hint">Most-rated on IGDB first. Tap the ones you played.</p>
            <div class="bulk-grid" id="bulk-browse-grid"></div><p class="msg" role="status"></p>
            <button type="button" class="quiet bulk-more" id="bulk-more" hidden>Show more</button></div>
            <div id="bulk-paste" role="tabpanel" aria-labelledby="bulk-tab-paste" hidden><form id="bulk-paste-form">
            <label for="bulk-text" class="bulk-hint">One game a line. Add a platform or year after a semicolon or in brackets.</label>
            <textarea id="bulk-text" rows="6" spellcheck="false" placeholder="Ico; PS2&#10;Halo: Combat Evolved (Xbox, 2001)&#10;Pikmin - GameCube"></textarea>
            <div class="bulk-bar">""")
        platformSelect(this, "bulk-default", "Platform for lines without one", "Default platform: none")
        append("""<button type="submit">Find matches</button></div></form>
            <p class="msg" role="status"></p><div id="bulk-matches"></div></div>
            </div><div class="bulk-foot"><p class="msg" id="bulk-count" role="status"></p>
            <div><button type="button" class="quiet bulk-cancel">Cancel</button><button type="button" id="bulk-save" disabled>Save as played</button></div></div>
            </div></dialog>""")
    }

    private fun platformSelect(sb: StringBuilder, id: String, label: String, none: String?) {
        sb.append("""<span class="fl"><select id="$id" aria-label="${esc(label)}">""")
        if (none != null) sb.append("""<option value="">${esc(none)}</option>""")
        for ((brand, ids) in PlayedPlatforms.browseGroups()) {
            sb.append("""<optgroup label="${esc(brand)}">""")
            for (p in ids) sb.append("""<option value="$p">${esc(PlayedPlatforms.name(p))}</option>""")
            sb.append("</optgroup>")
        }
        sb.append("</select></span>")
    }

    /** One game. [owned] says why it can't be picked ("Played", "In library"); [group] makes the cards of one pasted line exclusive. */
    private fun card(sb: StringBuilder, game: IgdbCandidate, platform: Int?, owned: String?, pressed: Boolean = false, group: String? = null) {
        val img = game.coverId?.takeIf(IgdbMeta.imageId::matches)?.let { """<img loading="lazy" src="${esc(IgdbCover.ref(it).src)}" alt="">""" } ?: ""
        val badge = owned?.let { """<i class="bulk-badge">${esc(it)}</i>""" } ?: """<i class="bulk-tick"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 12.5l4.5 4.5L19 7.5"/></svg></i>"""
        val cover = """<span class="bulk-cover">$img$badge</span>"""
        val name = esc(game.name)
        val facts = game.year?.toString() ?: ""
        if (owned != null) {
            sb.append("""<div class="bulk-card owned">$cover<b>$name</b><small>${esc(facts)}</small></div>""")
            return
        }
        // The card is two buttons: the cover picks the game; once picked, a Completed toggle sits on the cover's foot (an overlay the cover's size).
        sb.append("""<div class="bulk-card" data-id="${game.id}" data-name="$name" data-platforms="${platform ?: ""}"""")
        if (group != null) sb.append(""" data-group="$group"""")
        sb.append("""><button type="button" class="bulk-pick" aria-pressed="$pressed">$cover<b>$name</b><small>${esc(facts)}</small></button>""")
        sb.append("""<span class="bulk-over"><button type="button" class="bulk-done" aria-pressed="false" aria-label="$name: completed">${Overview.FINISHED}Completed</button></span></div>""")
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
            val cls = if (pick != null) "ok" else if (r.candidates.isEmpty()) "bad" else if (r.pick != null) "" else "gold"
            append("""<div class="bulk-line" role="group" aria-label="${esc(line.title)}"><p><b>${esc(line.title)}</b>""")
            if (facts.isNotEmpty()) append("""<small>""").append(esc(facts.joinToString(" · "))).append("</small>")
            append("""<span class="pill bulk-state $cls">$state</span></p>""")
            if (r.candidates.isNotEmpty()) {
                append("""<div class="bulk-grid">""")
                for (c in r.candidates) card(this, c, line.platform, owned[c.id], c.id == pick, "g${start + i}")
                append("</div>")
            }
            append("</div>")
        }
    }

    const val CSS = """
.bulk-entry{display:grid;place-items:center;flex:none;width:46px;height:42px;padding:0;border:0;border-radius:12px;background:var(--raised);color:var(--accent)}
.bulk-entry svg{width:20px;height:20px}
#bulk-find{display:block;margin:14px auto 0;border-radius:22px;padding:9px 18px;font-size:.85rem;max-width:100%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
#bulk-find[hidden]{display:none}
.bulk-entry svg,.bulk-close svg,.bulk-search svg,.bulk-tick svg{fill:none;stroke:currentColor;stroke-width:2;stroke-linecap:round;stroke-linejoin:round}
#bulk-dialog{--poster-ratio:calc(264 / 374);--poster-radius:10px;padding:0;background:var(--surface);color:var(--text);border:1px solid var(--border);border-radius:22px;width:min(94%,760px);max-height:90vh;max-height:90dvh;overflow:hidden;box-shadow:0 20px 64px #0006}
#bulk-dialog::backdrop{background:#090616a6;backdrop-filter:blur(5px)}
.bulk-frame{display:flex;flex-direction:column;max-height:88vh;max-height:88dvh}
.bulk-head{position:relative;padding:20px 20px 14px}
.bulk-head h2{margin:0 52px 0 0;font-size:1.35rem}
.bulk-head p{color:var(--muted);margin:4px 52px 14px 0;font-size:.92rem}
.bulk-close{position:absolute;top:14px;right:14px;width:40px;height:40px;display:grid;place-items:center;padding:0;border-radius:50%;background:var(--raised);border:1px solid var(--border);color:var(--text)}
.bulk-close svg{width:18px;height:18px}
.bulk-tabs{display:grid;grid-template-columns:1fr 1fr;gap:3px;padding:4px;border-radius:32px;background:var(--raised)}
.bulk-tabs button{border:0;border-radius:24px;background:none;color:var(--muted);min-height:38px;padding:6px 10px}
.bulk-tabs button[aria-selected=true]{background:var(--btn);color:var(--btnfg)}
.bulk-scroll{overflow:auto;overscroll-behavior:contain;padding:4px 20px 14px;flex:1}
.bulk-bar{display:flex;gap:8px;flex-wrap:wrap;align-items:center}
.bulk-bar .fl{flex:1 1 150px}
.bulk-bar select,.bulk-search input{height:44px;width:100%;border:1px solid var(--border);border-radius:12px;background-color:var(--raised);color:var(--text);font-size:.87rem}
.bulk-bar .fl:after{bottom:19px}
.bulk-search{position:relative;flex:2 1 200px;min-width:0}
.bulk-search svg{position:absolute;left:14px;top:13px;width:18px;height:18px;color:var(--muted);pointer-events:none}
.bulk-search input{padding-left:40px;background:var(--surface);font-size:1rem}
.bulk-search input::placeholder,#bulk-text::placeholder{color:var(--muted)}
.bulk-bar>button{min-height:44px;border-radius:24px;padding:6px 18px;flex:none}
.bulk-hint{display:block;color:var(--muted);font-size:.85rem;margin:12px 0 8px}
#bulk-text{width:100%;box-sizing:border-box;font:inherit;font-size:.95rem;line-height:1.5;padding:10px 12px;border-radius:12px;border:1px solid var(--border);background:var(--surface);color:var(--text);margin-bottom:8px;resize:vertical}
.bulk-grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(30%,118px),1fr));gap:18px 12px;margin:8px 0 12px}
.bulk-card{position:relative;min-width:0;container-type:inline-size}
.bulk-pick,.bulk-card.owned{display:flex;flex-direction:column;align-items:stretch;gap:2px;width:100%;text-align:left;padding:0;border:0;border-radius:0;background:none;color:var(--text);min-width:0;overflow-wrap:anywhere;font-weight:400}
.bulk-over{position:absolute;inset:0 0 auto;aspect-ratio:var(--poster-ratio);display:none;align-items:flex-end;justify-content:center;padding:7px;pointer-events:none}
.bulk-card:has(>.bulk-pick[aria-pressed=true]) .bulk-over{display:flex}
.bulk-done{pointer-events:auto;display:inline-flex;align-items:center;justify-content:center;gap:5px;max-width:100%;min-height:32px;padding:4px 11px;white-space:nowrap;border-radius:24px;font-size:.76rem;font-weight:600;color:white;border:1px solid #ffffff40;background:#161321d9;-webkit-backdrop-filter:blur(6px);backdrop-filter:blur(6px)}
.bulk-done svg{width:15px;height:15px;color:#bbaaff;flex:none}
.bulk-done[aria-pressed=true]{background:var(--btn);border-color:var(--btn);color:var(--btnfg)}
.bulk-done[aria-pressed=true] svg{color:currentColor}
@container (max-width:135px){.bulk-done{padding:4px 7px;gap:4px;font-size:.7rem}.bulk-done svg{width:14px;height:14px}}
.bulk-cover{position:relative;display:block;width:100%;aspect-ratio:var(--poster-ratio);border-radius:var(--poster-radius);background:var(--raised) linear-gradient(145deg,#ffffff12,#0003);box-shadow:0 3px 9px #0002;margin-bottom:6px;overflow:hidden;transition:box-shadow .15s}
.bulk-cover img{display:block;width:100%;height:100%;object-fit:cover}
.bulk-card b{font-size:.85rem;font-weight:900;line-height:1.25}
.bulk-card small{color:var(--muted);font-size:.78rem}
.bulk-tick{position:absolute;top:8px;right:8px;width:28px;height:28px;display:grid;place-items:center;border-radius:50%;background:#161321b8;border:1.5px solid #ffffffb0;color:transparent;opacity:0;transition:opacity .15s}
.bulk-tick svg{width:16px;height:16px;stroke-width:2.6}
.bulk-pick[aria-pressed=true] .bulk-cover{box-shadow:0 0 0 3px var(--accent)}
.bulk-pick[aria-pressed=true] .bulk-tick{background:var(--btn);border-color:var(--btn);color:var(--btnfg);opacity:1}
@media(hover:hover){.bulk-pick:hover .bulk-tick{opacity:1}}
@media(hover:hover){.bulk-pick:hover .bulk-cover{box-shadow:0 0 0 2px var(--accent)}.bulk-pick[aria-pressed=true]:hover .bulk-cover{box-shadow:0 0 0 3px var(--accent)}}
.bulk-badge{position:absolute;left:8px;bottom:8px;font-style:normal;font-size:.72rem;font-weight:600;line-height:1.5;padding:3px 8px;border-radius:999px;background:#161321eb;color:white}
.bulk-card.owned img{opacity:.45}
.bulk-card.owned b{color:var(--muted)}
.bulk-line{border-top:1px solid var(--border);padding-top:14px;margin-top:14px}
.bulk-line p{margin:0;display:flex;align-items:baseline;flex-wrap:wrap;gap:4px 8px;font-size:.95rem}
.bulk-line p small{color:var(--muted);font-size:.85rem}
.bulk-state{margin-left:auto;align-self:center}
.bulk-more{width:100%;min-height:44px;border-radius:24px}
#bulk-dialog .msg:empty{display:none}
#bulk-dialog .msg{color:var(--muted)}#bulk-dialog .msg.bad{color:var(--bad)}
.bulk-foot{border-top:1px solid var(--border);padding:12px 16px 14px}
.bulk-foot>div{display:flex;gap:10px}
.bulk-foot button{flex:1;border-radius:24px;min-height:44px}
.bulk-foot #bulk-save{flex:2}
.bulk-foot .msg{margin:0 4px 10px;text-align:center}
@media(max-width:540px){#bulk-dialog{width:100%;max-width:100%;max-height:100dvh;height:100dvh;border:0;border-radius:0}.bulk-frame{max-height:100dvh;height:100%}.bulk-scroll{padding:4px 16px 14px}.bulk-head{padding:18px 16px 12px}.bulk-close{top:12px;right:12px}}
"""
}
