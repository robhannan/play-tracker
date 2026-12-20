package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.igdb.IgdbPlatforms
import io.github.robhannan.playtracker.core.report.Html.esc

/** IGDB release platforms are choices, not measured sources. Keep exact console generations on the saved entry. */
internal object PlayedPlatforms {
    private val names = IgdbPlatforms.NAMES + mapOf(11 to "Original Xbox", 22 to "Game Boy Color", 24 to "Game Boy Advance")
    private val shared = mapOf(14 to "mac", 34 to "android", 48 to "ps4", 130 to "switch", 167 to "ps5", 508 to "switch2")
    private val xbox = setOf(11, 12, 49, 169)

    fun filters(ids: Set<Int>): Set<String> = buildSet {
        for (id in ids) {
            add(shared[id] ?: "igdb-$id")
            if (id in xbox) add("xbox")
        }
    }

    fun filterName(key: String, both: Boolean): String {
        if (key == "igdb-6") return "PC (manual)"
        if (key.startsWith("igdb-")) return key.substringAfter('-').toIntOrNull()?.let(names::get) ?: key
        return Fmt.platform(key, both)
    }

    // Reuse family logos. Original line icons distinguish older controllers, handhelds and computers.
    fun icon(id: Int): String {
        val logo = shared[id] ?: when (id) {
            7, 8, 9, 38, 46 -> "ps4"
            in xbox -> "xbox"
            39 -> "mac"
            6 -> "pc"
            else -> null
        }
        if (logo != null) return PlatformIcons.use(logo)
        val path = when (id) {
            3, 13 -> "M3 4h18v13H3zM12 17v3M7 20h10M7 8l2 2-2 2m5 0h4"
            4 -> "M3 8Q4 4 8 6h8q4-2 5 2l1 10-5-5h-2l-2 8h-2l-2-8H7l-5 5zM5 9h4M7 7v4M17 9h.1M19 11h.1M12 11v2"
            5 -> "M9 2h6q1 0 1 2v16q0 2-2 2h-4q-2 0-2-2V4q0-2 1-2zM10 7h4M12 5v4M12 12v1M12 18v.1"
            18 -> "M2 6h20v12H2zM5 12h4M7 10v4M15 13h.2M18 13h.2M11 15h2"
            20, 37, 137 -> "M4 3h16v9H4zM4 12h16l2 9H2zM8 6h8v3H8zM9 14h6v5H9zM5 16h2M6 15v2M18 16h.2"
            21 -> "M12 2l9 5v10l-9 5-9-5V7zM3 7l9 5 9-5M12 12v10M8 5l9 5v5l-5 3"
            22, 33 -> "M6 2h12v16q0 4-4 4H6zM9 5h6v6H9zM8 16h4M10 14v4M14 16h.2M16 14h.2"
            23 -> "M14 12a2 2 0 1 1-2-2 4 4 0 1 1-4 4 6 6 0 1 1 6 6 8 8 0 1 1 8-8"
            24, 35, 41 -> "M4 5h16q2 0 2 3v8q0 3-2 3H4q-2 0-2-3V8q0-3 2-3zM8 8h8v8H8zM4 12h2M5 11v2M19 11h.1M19 14h.1"
            else -> "M7 6h10q4 0 5 10 0 5-6 0H8q-6 5-6 0Q3 6 7 6zM5 11h4M7 9v4M15 12h.2M18 10h.2"
        }
        return """<svg class="hardware" viewBox="0 0 24 24" aria-hidden="true"><path d="$path"/></svg>"""
    }

    fun labels(sb: StringBuilder, ids: Set<Int>) {
        sb.append("""<span class="played-labels">""")
        for (id in ids) sb.append("""<span>${icon(id)}${esc(names.getValue(id))}</span>""")
        sb.append("</span>")
    }

    fun editButton(sb: StringBuilder, entry: PlayedChoice, releases: List<Int>) {
        sb.append("""<div class="edit played-edit"><button type="button" id="edit-played" data-id="${entry.igdbId}"
            data-releases="${releases.joinToString(" ")}" data-selected="${entry.platforms.joinToString(" ")}" aria-haspopup="dialog" aria-label="Edit played platforms${if (entry.platforms.isEmpty()) "" else ": " + esc(entry.platforms.joinToString { names.getValue(it) })}">""")
        if (entry.platforms.isEmpty()) sb.append("Set platform") else labels(sb, entry.platforms)
        sb.append("""<svg class="pencil" viewBox="0 0 24 24" aria-hidden="true"><path d="M4 16 17 3l4 4-13 13-5 1zM14 6l4 4"/></svg></button>
            <span class="msg" role="status"></span></div>""")
    }

    fun dialog() = buildString {
        append("""<dialog id="played-picker" aria-labelledby="played-title"><form>
            <div class="played-head"><h2 id="played-title">Played on</h2><p></p></div>
            <div class="played-scroll"><div class="played-options"></div><details><summary>Other platforms</summary>
            <div class="played-options">""")
        for ((id, name) in names.entries.sortedBy { it.value.lowercase() }) {
            append("""<label><input type="checkbox" value="$id">${icon(id)}<span>${esc(name)}</span></label>""")
        }
        append("""</div></details></div>
            <div class="played-footer"><button type="button" class="quiet">Cancel</button><button type="submit">Save</button></div>
            </form></dialog>""")
    }

    const val CSS = """
.played-labels,.played-labels span{display:flex;align-items:center;flex-wrap:wrap;gap:5px}
.played-labels{margin-top:5px;gap:6px;font-size:.8rem;color:var(--muted)}
.played-labels span{background:var(--raised);padding:4px 8px;border-radius:8px}
.played-labels svg,.played-options svg{width:18px;height:18px;fill:currentColor;flex:none}
.played-labels .pw,.played-options .pw{width:26px}
.played-labels .hardware,.played-options .hardware,.pick-platform .hardware,.pencil{fill:none;stroke:currentColor;stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round}
#edit-played{color:var(--accent);min-height:44px;font-size:.88rem;max-width:100%}
#edit-played .played-labels{color:white;margin:0}
#edit-played .played-labels span{background:#ffffff18;padding:6px 10px}
.pencil{width:16px;height:16px;flex:none}
.played-edit .msg:empty{display:none}
#played-picker{padding:0;background:var(--surface);color:var(--text);border:1px solid var(--border);border-radius:22px;width:min(94%,480px);max-height:90vh;max-height:90dvh;overflow:hidden;box-shadow:0 20px 64px #0006}
#played-picker::backdrop{background:#090616a6;backdrop-filter:blur(5px)}
#played-picker form{display:flex;flex-direction:column;max-height:88vh;max-height:88dvh}
.played-head{padding:20px 20px 14px}
.played-head h2{margin:0;font-size:1.35rem}
.played-head p{color:var(--muted);margin:4px 0 0;font-size:.92rem;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.played-scroll{overflow:auto;overscroll-behavior:contain;padding:0 16px 12px}
.played-options{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
.played-options label{display:flex;align-items:center;gap:8px;padding:10px;min-height:48px;font-size:.86rem;font-weight:550;border-radius:12px;background:var(--raised);border:1px solid var(--border);cursor:pointer}
.played-options input{order:1;flex:none;accent-color:var(--btn);width:17px;height:17px;margin:0 0 0 auto}
.played-options label:has(:checked){background:var(--accent-bg);border-color:var(--accent);color:var(--accent)}
.played-scroll summary{padding:14px 4px 8px;font-weight:600}
.played-footer{display:flex;gap:10px;border-top:1px solid var(--border);padding:14px 16px}
.played-footer button{flex:1;border-radius:24px;min-height:44px}
.played-footer button[type=submit]{flex:2}
@media(max-width:370px){.played-options{grid-template-columns:1fr}}
@media(max-width:660px){.gb>.played-labels{grid-column:1/-1}}
@media(max-width:640px){.played-edit,.played-edit .played-labels{justify-content:center}}
"""
}
