// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.igdb.IgdbPlatforms
import io.github.robhannan.playtracker.core.report.Html.esc

/** Manual choices never contribute measured playtime. Keep exact console generations on the saved entry. */
object PlayedPlatforms {
    // Persisted local IDs stay separate from positive IGDB platform IDs.
    private const val STEAM = -1
    private const val DECK = -2
    private const val XBOX_PC = -3
    private const val LEGACY_XBOX = -4
    private const val EA = -5
    private val local = mapOf(STEAM to "steam", DECK to "deck", XBOX_PC to "pc", LEGACY_XBOX to "xbox", EA to "ea")
    private val names = IgdbPlatforms.NAMES + mapOf(7 to "PlayStation", 11 to "Original Xbox", 22 to "Game Boy Color", 24 to "Game Boy Advance",
        STEAM to "Steam", DECK to "Steam Deck", XBOX_PC to "Xbox PC", LEGACY_XBOX to "Xbox", EA to "EA app")
    val storedIds = names.keys
    val ids = storedIds - LEGACY_XBOX
    private val shared = local + mapOf(14 to "mac", 34 to "android", 48 to "ps4", 130 to "switch", 167 to "ps5", 508 to "switch2")
    // First worldwide launch, including handhelds. IGDB's PC entry means Windows.
    private val xbox = setOf(11, 12, 49, 169)
    private val groups = mapOf(
        "Nintendo" to listOf(18, 33, 19, 4, 22, 24, 21, 20, 5, 37, 41, 137, 130, 508),
        "PlayStation" to listOf(7, 8, 38, 9, 46, 48, 167),
        "Sega" to listOf(29, 35, 23),
        "Xbox" to xbox,
        "Computers" to listOf(13, 14, 6, 3, STEAM, XBOX_PC, EA, DECK),
        "Mobile" to listOf(39, 34),
    )
    private val orderedIds = groups.values.flatten() + LEGACY_XBOX

    /** IGDB platforms only (no Steam, EA or other local ids): what a platform's catalogue can be browsed by. */
    fun browseGroups(): Map<String, List<Int>> = groups.mapValues { (_, ids) -> ids.filter { it > 0 } }.filterValues { it.isNotEmpty() }

    // Suggest related tracking choices without adding them to IGDB release metadata.
    fun suggestions(releases: List<Int>): String = buildSet {
        addAll(releases)
        if (6 in releases) addAll(listOf(STEAM, XBOX_PC, DECK))
        if (3 in releases || 14 in releases) add(STEAM)
    }.joinToString(" ")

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

    private val sprite = mapOf(XBOX_PC to "xbox", LEGACY_XBOX to "xbox")
    private val shaded = setOf(4, 13, 18, 24, 29)
    private fun logoPath(id: Int) = when (id) {
        STEAM -> "/platforms/steam.svg"
        DECK -> "/platforms/deck.svg"
        EA -> "/platforms/ea.svg"
        7, 169 -> "/platforms/$id.png"
        else -> "/platforms/$id.svg"
    }
    val logoPaths = (names.keys - sprite.keys).mapTo(mutableSetOf(), ::logoPath)

    fun icon(id: Int): String {
        sprite[id]?.let { return PlatformIcons.use(it) }
        val shape = when (id) {
            7 -> "wordmark ps-wordmark"
            3 -> "mark"
            else -> "wordmark"
        }
        val tone = when (id) {
            in shaded -> " shaded"
            3, 11, 12 -> " silver"
            else -> " mono"
        }
        val version = when (id) {
            4, 13, 23, 35 -> "?v=2"
            else -> ""
        }
        val symbol = if (id == 7) PlatformIcons.use("ps4") else ""
        return """$symbol<img class="system-logo $shape$tone" alt="" src="${logoPath(id)}$version"${Html.imgAttrs(Html.ON_ERROR_DROP)}>"""
    }

    private val trackedIds = shared.entries.associate { (id, key) -> key to id }

    /** The IGDB platform a tracked entry shows as when nothing else is known (Steam as PC, PS5 as PS5), or null. */
    fun trackedId(platform: String): Int? = trackedIds[platform]

    private fun mark(sb: StringBuilder, colour: String, name: String, content: String) {
        val label = esc(name)
        sb.append("""<span class="$colour" aria-label="$label" role="img" title="$label">$content</span>""")
    }

    fun name(id: Int) = if (id == 6) "Windows" else names.getValue(id)

    fun colour(id: Int) = shared[id] ?: when (id) {
        6 -> "pc"
        in xbox -> "xbox"
        37, 137 -> "switch2"
        in groups.getValue("Nintendo") -> "switch"
        in groups.getValue("PlayStation") -> "ps4"
        in groups.getValue("Sega") -> "mac"
        else -> "px"
    }

    fun compact(id: Int): String = when {
        id == 6 -> PlatformIcons.use("pc")
        id in shared -> PlatformIcons.use(shared.getValue(id))
        else -> LibraryIcons.use(id)
    }

    fun cardMark(sb: StringBuilder, platform: String, label: String, edition: Int? = null) {
        if (edition != null) mark(sb, colour(edition), name(edition), compact(edition))
        else mark(sb, Html.pcls(platform), label, PlatformIcons.use(platform).ifEmpty { esc(label) })
    }

    fun cardMarks(sb: StringBuilder, ids: Set<Int>) {
        sb.append("""<div class="gm manual-platforms">""")
        for (id in orderedIds) if (id in ids) mark(sb, colour(id), names.getValue(id), compact(id))
        sb.append("</div>")
    }

    private fun logo(sb: StringBuilder, id: Int?, fallback: String) {
        val name = esc(id?.let(::name) ?: fallback)
        sb.append("""<span title="$name">${id?.let(::icon).orEmpty()}<span class="platform-name">$name</span></span>""")
    }

    fun displayPlatforms(game: ReportGame?, platforms: List<String>): List<Pair<String, Int?>> {
        val seen = mutableSetOf<Int>()
        return buildList {
            for (platform in platforms.distinct()) {
                val editions = game?.editions(platform).orEmpty()
                if (editions.isEmpty()) {
                    val id = trackedIds[platform]
                    if (id == null || seen.add(id)) add(platform to null)
                } else for (id in editions) if (seen.add(id)) add(platform to id)
            }
        }
    }

    fun trackedLogos(sb: StringBuilder, platforms: List<String>, game: ReportGame? = null) {
        sb.append("""<a class="devices" href="#platforms"><span class="played-labels">""")
        for ((platform, edition) in displayPlatforms(game, platforms)) {
            logo(sb, edition ?: trackedIds[platform], Fmt.platform(platform))
        }
        sb.append("</span></a>")
    }

    fun labels(sb: StringBuilder, ids: Set<Int>) {
        sb.append("""<span class="played-labels">""")
        for (id in orderedIds) if (id in ids) logo(sb, id, names.getValue(id))
        sb.append("</span>")
    }

    fun editButton(sb: StringBuilder, entry: PlayedChoice, releases: List<Int>) {
        sb.append("""<div class="edit played-edit"><button type="button" id="edit-played" data-id="${entry.igdbId}"
            data-releases="${suggestions(releases)}" data-selected="${entry.platforms.joinToString(" ")}" aria-haspopup="dialog" aria-label="Edit played platforms${if (entry.platforms.isEmpty()) "" else ": " + esc(entry.platforms.joinToString { names.getValue(it) })}">""")
        if (entry.platforms.isEmpty()) sb.append("Set platform") else labels(sb, entry.platforms)
        sb.append("""$PENCIL</button>
            <span class="msg" role="status"></span></div>""")
    }

    private const val PENCIL = """<svg class="pencil" viewBox="0 0 24 24" aria-hidden="true"><path d="M4 16 17 3l4 4-13 13-5 1zM14 6l4 4"/></svg>"""

    fun trackedHeader(sb: StringBuilder, d: GameDetail, platforms: List<String>) {
        val editable = platforms.filter { it in PlatformIcons.IDS }
        if (d.game.keys.isEmpty() || editable.isEmpty()) return trackedLogos(sb, platforms, d.game)
        val releases = suggestions(d.igdb?.info?.releases.orEmpty().map { it.first })
        sb.append("""<div class="edit tracked-platforms">""")
        trackedLogos(sb, platforms, d.game)
        sb.append("""<button type="button" id="edit-tracked" data-releases="$releases" aria-haspopup="dialog" aria-label="Change platforms" title="Change platforms">$PENCIL</button>
            <span class="msg" role="status"></span></div>""")
    }

    private fun trackedOptions(d: GameDetail, platforms: List<String>) = buildString {
        val editable = platforms.filter { it in PlatformIcons.IDS }
        append("""<select id="tracked-platform" aria-label="Tracked entry"${if (editable.size == 1) " hidden" else ""}>""")
        val both = Fmt.pcBoth(editable)
        for (platform in editable) {
            val fact = d.facts.firstOrNull { it.platform == platform }
            val key = fact?.let { KeyRef(it.source, it.sourceGameId) } ?: requireNotNull(GameKey.linkKey(d.game))
            val automatic = d.game.automatic(platform).ifEmpty { setOfNotNull(trackedIds[platform]) }
            val label = automatic.joinToString(" + ", transform = ::name).ifEmpty { Fmt.platform(platform, true) }
            val selected = d.game.platformOverrides[platform].orEmpty().joinToString(" ")
            val entry = Fmt.platform(platform, both)
            val current = d.game.platformName(platform, both)
            val description = if (entry == current) entry else "$entry → $current"
            append("""<option value="$platform" data-key="${esc(Html.keyStr(key))}" data-selected="$selected" data-auto="${esc(label)}" data-id="${automatic.joinToString(" ")}">${esc(description)}</option>""")
        }
        append("""</select><button type="button" class="auto-platform" aria-pressed="false">Automatic</button>""")
    }

    fun dialog(tracked: GameDetail? = null, platforms: List<String> = emptyList()) = buildString {
        append("""<dialog id="played-picker" aria-labelledby="played-title"><form>
            <div class="played-head"><h2 id="played-title">${if (tracked == null) "Played on" else "Change platforms"}</h2><p></p></div>
            <div class="played-scroll">""")
        if (tracked != null) {
            append("""<p class="muted">Select all platforms you played on. Playtime stays combined.</p>""")
            append(trackedOptions(tracked, platforms))
        }
        append("""<div id="platform-groups">""")
        for ((brand, ids) in groups) {
            append("""<fieldset class="played-brand"><legend>$brand</legend><div class="played-options">""")
            for (id in ids) {
                val name = esc(names.getValue(id))
                append("""<button type="button" value="$id" aria-pressed="false" aria-label="$name" title="$name">${icon(id)}<span class="platform-name">$name</span></button>""")
            }
            append("</div></fieldset>")
        }
        append("""</div>
            <button type="button" class="show-platforms quiet" aria-controls="platform-groups">Show all platforms</button></div>
            <div class="played-footer"><button type="button" class="quiet">Cancel</button><button type="submit">Save</button></div>
            </form></dialog>""")
    }

    const val CSS = """
.played-labels,.played-labels>span{display:flex;align-items:center;justify-content:center;gap:6px}
.played-labels{flex-wrap:wrap;gap:12px 18px;color:white;font-weight:600}
.played-labels svg,.played-options svg{width:18px;height:18px;fill:currentColor;flex:none}
.played-labels svg,.played-labels .system-logo.mark{width:28px;height:28px}
.played-labels .system-logo.wordmark{width:auto;max-width:136px;height:30px}
.played-labels .system-logo.wordmark.ps-wordmark{width:100px;height:auto}
.pencil{fill:none;stroke:currentColor;stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round}
#edit-played{color:var(--accent);min-height:44px;font-size:.88rem;max-width:100%}
.pencil{width:16px;height:16px;flex:none}
.played-edit .msg:empty,.tracked-platforms .msg:empty{display:none}
.band .tracked-platforms{flex-wrap:nowrap;gap:0;margin-top:0}
#edit-tracked{color:var(--accent);width:44px;min-height:44px;flex:none}
@media(max-width:700px){.band .tracked-platforms{justify-content:center}}
#tracked-platform,.auto-platform{width:100%;min-height:44px;margin-bottom:12px}
.auto-platform{background:var(--raised);border:1px solid var(--border);border-radius:12px;color:var(--text)}
.auto-platform[aria-pressed=true]{color:var(--accent);border-color:currentColor}
#played-picker{padding:0;background:var(--surface);color:var(--text);border:1px solid var(--border);border-radius:22px;width:min(94%,480px);max-height:90vh;max-height:90dvh;overflow:hidden;box-shadow:0 20px 64px #0006}
#played-picker::backdrop{background:#090616a6;backdrop-filter:blur(5px)}
#played-picker form{display:flex;flex-direction:column;max-height:88vh;max-height:88dvh}
.played-head{padding:20px 20px 14px}
.played-head h2{margin:0;font-size:1.35rem}
.played-head p{color:var(--muted);margin:4px 0 0;font-size:.92rem;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.played-scroll{overflow:auto;overscroll-behavior:contain;padding:0 16px 12px}
.played-options,#platform-groups.compact{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
.played-options button{display:flex;align-items:center;justify-content:center;gap:8px;padding:8px 12px;min-height:48px;font-size:.86rem;border-radius:999px;background:var(--raised);border:1px solid var(--border);color:var(--text)}
.played-options button[aria-pressed=true]{background:var(--btn);border-color:var(--btn);color:var(--btnfg)}
.played-options button:focus-visible{outline-offset:1px}
.system-logo{display:block;object-fit:contain;width:22px;height:22px;flex:none}
.system-logo.wordmark{width:72px;height:20px}
.played-options .system-logo.wordmark{width:min(96px,100%);height:28px}
.played-options button:is([value="4"],[value="508"],[value="130"],[value="23"],[value="34"],[value="-5"]) .system-logo{width:min(112px,100%)}
/* The original PlayStation lettering occupies rows 340–440 of the 512px square. */
.system-logo.wordmark.ps-wordmark{object-fit:cover;object-position:center 82.8%;width:68px;height:auto;aspect-ratio:4.94;flex-shrink:1;min-width:0}
.played-options .system-logo.ps-wordmark{width:80px}
.played-options button[value="14"] .system-logo{height:23px}
.played-options .system-logo.mark{height:26px;width:26px}
.wordmark+.platform-name{position:absolute;width:1px;height:1px;overflow:hidden;clip-path:inset(50%)}
.system-logo.mono{filter:brightness(0)}
.system-logo.shaded{filter:grayscale(1) contrast(1.25)}
.system-logo.silver{filter:grayscale(1) invert(1) contrast(1.6)}
.played-labels .system-logo.mono,.played-options button[aria-pressed=true] .mono{filter:brightness(0) invert(1)}
.played-labels .system-logo.silver,.played-options button[aria-pressed=true] .silver{filter:grayscale(1) brightness(1.35)}
.played-labels .system-logo.shaded,.played-options button[aria-pressed=true] .shaded{filter:grayscale(1) invert(1) contrast(1.6)}
@media(prefers-color-scheme:dark){
 .system-logo.mono{filter:brightness(0) invert(1)}
 .system-logo.silver{filter:grayscale(1) brightness(1.35)}
 .played-options button[aria-pressed=true] .silver{filter:grayscale(1) invert(1) contrast(1.6)}
 .system-logo.shaded{filter:grayscale(1) invert(1) contrast(1.6)}
 .played-options button[aria-pressed=true] .mono{filter:brightness(0)}
 .played-options button[aria-pressed=true] .shaded{filter:grayscale(1) contrast(1.6)}
}

.played-brand{border:0;min-width:0;padding:0;margin:0 0 16px}
.played-brand:last-child{margin-bottom:4px}
.played-brand legend{font-size:.9rem;font-weight:600;color:var(--muted);padding:0 4px 7px}
.played-options button[hidden],.played-scroll [hidden]{display:none}
.compact .played-brand,.compact .played-options{display:contents}
.compact legend{display:none}
.played-scroll .show-platforms{min-height:44px;width:100%;margin-top:12px;color:var(--accent)}
.played-footer{display:flex;gap:10px;border-top:1px solid var(--border);padding:14px 16px}
.played-footer button{flex:1;border-radius:24px;min-height:44px}
.played-footer button[type=submit]{flex:2}
@media(max-width:370px){.played-options button{padding:6px;gap:4px;font-size:.8rem}}
@media(max-width:700px){.played-edit{justify-content:center}}
"""
}
