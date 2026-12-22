// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.igdb

import io.github.robhannan.playtracker.core.InvalidObservation
import io.github.robhannan.playtracker.core.report.PlayedPlatforms
import org.json.JSONArray
import org.json.JSONObject

/**
 * Adding many played games at once (games no source can trace: older consoles, discs, other people's machines). Two ways in, both from the report's
 * Discover view and both only reading IGDB: browse a platform's best-known games as a cover grid, or paste a list of titles that are matched with the
 * library's never-guess rules ([IgdbMatch]). The person ticks what they played and saves; each tick becomes an ordinary `played` observation.
 */
object BulkPlayed {
    const val PAGE = 40
    const val MAX_OFFSET = 960
    const val MAX_LINES = 200
    /** Lines per match request. With a platform a line costs two subqueries, and IGDB's multiquery takes ten. */
    const val CHUNK = 5
    const val MAX_SAVE = 200
    private const val MAX_TITLE = 100
    private const val FIELDS = "name,cover.image_id,first_release_date,platforms,game_type"
    private val TYPES = IgdbApi.ACCEPTED_TYPES.sorted().joinToString(",")

    /** One pasted line: the title and, when the line names them, a platform and a release year. */
    data class Line(val title: String, val platform: Int? = null, val year: Int? = null)

    /** A pasted line's result: up to four candidates, and the one the matching rules accept (if any). */
    data class LineMatch(val line: Line, val candidates: List<IgdbCandidate>, val pick: Long?)

    // Spaces, dots, dashes and slashes are dropped before lookup: "PS 2", "N-64", "Game Boy Advance".
    private val ALIASES: Map<String, Int> = buildMap {
        fun put(id: Int, vararg names: String) = names.forEach { put(it, id) }
        put(7, "ps1", "psx", "psone", "playstation", "playstation1")
        put(8, "ps2", "playstation2")
        put(9, "ps3", "playstation3")
        put(38, "psp", "playstationportable")
        put(46, "vita", "psvita", "playstationvita")
        put(48, "ps4", "playstation4")
        put(167, "ps5", "playstation5")
        put(4, "n64", "nintendo64")
        put(21, "gamecube", "gc", "ngc", "gcn", "nintendogamecube")
        put(5, "wii", "nintendowii")
        put(41, "wiiu")
        put(18, "nes", "famicom")
        put(19, "snes", "superfamicom", "supernintendo", "supernes")
        put(33, "gameboy", "gb", "dmg")
        put(22, "gbc", "gameboycolor", "gameboycolour")
        put(24, "gba", "gameboyadvance", "gbasp")
        put(20, "ds", "nds", "nintendods", "dsi")
        put(37, "3ds", "nintendo3ds", "2ds")
        put(137, "new3ds", "n3ds")
        put(130, "switch", "nintendoswitch", "ns")
        put(508, "switch2", "nintendoswitch2")
        put(11, "xbox", "ogxbox", "originalxbox", "xboxoriginal")
        put(12, "xbox360", "360", "x360")
        put(49, "xboxone", "xb1", "xone")
        put(169, "xboxseries", "xboxseriesx", "xboxseriess", "xboxseriesxs", "xsx")
        put(23, "dreamcast", "dc")
        put(29, "megadrive", "genesis", "segagenesis", "segamegadrive", "md")
        put(35, "gamegear", "gg")
        put(6, "pc", "windows", "win")
        put(13, "dos", "msdos")
        put(14, "mac", "macos", "osx")
        put(3, "linux")
        put(39, "ios", "iphone", "ipad")
        put(34, "android")
    }

    fun platform(token: String): Int? = ALIASES[token.lowercase().replace(Regex("[\\s._/-]"), "")]?.takeIf { it in PlayedPlatforms.ids }

    private val BULLET = Regex("^\\s*(?:[-*•·>]|\\d{1,3}[.)])\\s+")
    private val YEAR = Regex("(19[5-9]\\d|20[0-4]\\d)")
    private val TRAILING_GROUP = Regex("\\s*[(\\[]([^()\\[\\]]{1,40})[)\\]]\\s*$")
    private val TRAILING_DASH = Regex("\\s+[-–—]\\s+([^-–—]{1,24})$")

    /** Platform and year tokens fill those fields (first one wins). A group is used only when every token in it is one of them, so "(US)" stays in the title. */
    private class Facts(var platform: Int? = null, var year: Int? = null) {
        fun all(group: String): Boolean {
            val parts = group.split(',', '/', ';', '|').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty() || !parts.all { YEAR.matches(it) || platform(it) != null }) return false
            for (t in parts) {
                if (YEAR.matches(t)) { if (year == null) year = t.toInt() }
                else if (platform == null) platform = platform(t)
            }
            return true
        }
    }

    /**
     * Pasted text, one game a line: `Ico`, `Ico; PS2`, `Ico | PS2 | 2001`, `Ico<TAB>PS2`, `Ico (PS2, 2001)`, `Ico - PS2`. Bullets and numbering are ignored,
     * as are blank lines and repeats. A line without a platform gets [default]. At most [MAX_LINES] lines.
     */
    fun parse(text: String, default: Int? = null): List<Line> {
        val out = LinkedHashMap<String, Line>()
        for (raw in text.lineSequence()) {
            var s = BULLET.replace(raw, "").filter { !it.isISOControl() || it == '\t' }.trim()
            if (s.isEmpty()) continue
            val facts = Facts()
            val parts = s.split('\t', ';', '|')
            if (parts.size > 1) {
                s = parts[0]
                parts.drop(1).forEach { facts.all(it) }
            }
            while (true) {
                val group = TRAILING_GROUP.find(s) ?: TRAILING_DASH.find(s) ?: break
                if (!facts.all(group.groupValues[1])) break
                s = s.substring(0, group.range.first)
            }
            val title = IgdbApi.cleanTerm(s).take(MAX_TITLE)
            if (title.isEmpty()) continue
            val line = Line(title, facts.platform ?: default, facts.year)
            out.putIfAbsent(line.title.lowercase() + "|" + line.platform, line)
            if (out.size > MAX_LINES) throw InvalidObservation("Paste at most $MAX_LINES games at a time")
        }
        return out.values.toList()
    }

    /** A platform's best-known games, most rated first; [filter] searches within the platform instead (IGDB orders a search by relevance). */
    fun browseQuery(platform: Int, offset: Int, filter: String = ""): String {
        if (platform !in PlayedPlatforms.ids || platform <= 0) throw InvalidObservation("Unknown platform")
        if (offset !in 0..MAX_OFFSET || offset % PAGE != 0) throw InvalidObservation("Invalid page")
        val where = "where platforms = ($platform) & game_type = ($TYPES) & version_parent = null & cover != null"
        val term = IgdbApi.cleanTerm(filter)
        return if (term.isEmpty()) "fields $FIELDS; $where & total_rating_count != null; sort total_rating_count desc; limit $PAGE; offset $offset;"
        else "search ${IgdbApi.quote(term)}; fields $FIELDS; $where; limit $PAGE; offset $offset;"
    }

    private fun usable(g: IgdbCandidate) = g.type in IgdbApi.ACCEPTED_TYPES && g.name.length <= 200 && g.name.none(Char::isISOControl)

    fun browseResults(body: String): List<IgdbCandidate>? = IgdbParse.search(body)?.filter(::usable)?.distinctBy { it.id }

    /** One multiquery for up to [CHUNK] lines: a search within the line's platform (when it has one) and an open search, ten results each. */
    fun matchQuery(lines: List<Line>): String {
        if (lines.isEmpty() || lines.size > CHUNK) throw InvalidObservation("Send 1 to $CHUNK lines at a time")
        return buildString {
            lines.forEachIndexed { i, line ->
                val search = "search ${IgdbApi.quote(line.title)}; fields $FIELDS,version_parent; where game_type = ($TYPES)"
                if (line.platform != null && line.platform > 0) append("query games \"p$i\" { $search & platforms = (${line.platform}); limit 10; };\n")
                append("query games \"a$i\" { $search; limit 10; };\n")
            }
        }
    }

    /** IGDB's multiquery answer (`[{"name":"a0","result":[...]}]`) back to the lines; null when it is not that. */
    fun matchResults(body: String, lines: List<Line>): List<LineMatch>? {
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return null
        val named = HashMap<String, List<IgdbCandidate>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rows = o.optJSONArray("result") ?: continue
            named[o.optString("name")] = IgdbParse.search(rows.toString()).orEmpty()
        }
        return lines.mapIndexed { i, line ->
            val hits = (named["p$i"].orEmpty() + named["a$i"].orEmpty()).filter(::usable).distinctBy { it.id }
            val platforms = setOfNotNull(line.platform)
            val result = IgdbMatch.choose(line.title, line.year, platforms, hits)
            val pick = result.game?.takeIf { result.confidence == IgdbConfidence.EXACT || result.confidence == IgdbConfidence.NEAR }
            // The accepted match first, then the games on the line's platform, then IGDB's order.
            val ordered = hits.sortedWith(compareBy<IgdbCandidate> { it.id != pick?.id }.thenBy { line.platform != null && line.platform !in it.platforms })
            LineMatch(line, ordered.take(4), pick?.id)
        }
    }

    /** One ticked game: its platforms and whether it was marked completed. */
    data class Save(val id: Long, val platforms: Set<Int>, val completed: Boolean = false)

    /** A save request: `{"save":[{"id":7,"platforms":[8],"completed":true}]}`. Platforms are checked like the single Played choice. */
    fun saves(request: JSONObject): List<Save> {
        val list = request.optJSONArray("save") ?: throw InvalidObservation("Expected a list of games")
        if (list.length() == 0 || list.length() > MAX_SAVE) throw InvalidObservation("Save 1 to $MAX_SAVE games at a time")
        val out = LinkedHashMap<Long, Save>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: throw InvalidObservation("Invalid game")
            val id = (o.opt("id") as? Number)?.toLong()?.let(IgdbId::fromLong) ?: o.optString("id").toLongOrNull()?.let(IgdbId::fromLong)
                ?: throw InvalidObservation("Invalid game id")
            val platforms = if (o.has("platforms")) io.github.robhannan.playtracker.core.report.PlayedChoice.platforms(o) else emptySet()
            val completed = when (val c = o.opt("completed")) {
                null, false -> false
                true -> true
                else -> throw InvalidObservation("Invalid completed flag")
            }
            out.remove(id)
            out[id] = Save(id, platforms, completed)
        }
        return out.values.toList()
    }
}
