// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.igdb.IgdbInfo
import io.github.robhannan.playtracker.core.igdb.IgdbMeta
import io.github.robhannan.playtracker.core.igdb.IgdbRelated
import org.json.JSONArray
import org.json.JSONObject

/** A campaign can be tracked from its ending(s), marked by hand, hidden, or returned to detection. */
enum class DlcMode(val wire: String) {
    TRACK("track"), FINISHED("finished"), OPEN("not_finished"), REMOVE("remove"), RESET("reset")
}

data class DlcChoice(val name: String, val mode: DlcMode)
/** [endings]: the names of the achievements that end it (earned first, then by unlock time), for the game page's icons. */
data class DlcProgress(val name: String, val finished: Boolean, val date: String?, val evidence: String?, val manual: Boolean, val missing: Boolean = false, val endings: List<String> = emptyList())

object Dlc {
    // Only statements about completing a named campaign qualify. An add-on's presence in
    // IGDB, a trophy group, or earning a random achievement never establishes completion.
    private val campaign = Regex("""^(?:complete|completed|finish|finished) (?:the )?(.+?) campaign(?: \(.*\))?[.!]?$""", RegexOption.IGNORE_CASE)
    private val expansion = Regex("""^(?:complete|completed|finish|finished) (?:the )?["“]?(.+?)["”]? (?:expansion|dlc pack)[.!]?$""", RegexOption.IGNORE_CASE)
    private val last = Regex("""^beat the last mission of the (.+?) expansion and complete the story arc[.!]?$""", RegexOption.IGNORE_CASE)
    private val exact = Regex("""^(?:complete|completed|finish|finished|clear) ["“]?(.+?)["”]?[.!]?$""", RegexOption.IGNORE_CASE)
    // "Complete Episode 1: Number One Fan" (Alan Wake 2's Night Springs): an add-on's episodes, each its own ending. Only inside a DLC trophy
    // group, since episodic games (Life is Strange) word their base-game episodes the same way.
    private val episode = Regex("""^episode \d+\s*[:\-–—]\s*\S.*$""", RegexOption.IGNORE_CASE)
    private val other = Regex("""\b(new game|all|every|challenge|scenarios?|multiplayer|difficulty|co-op|tutorial|missions?|main|original|solo|bonus mode|event|goal)\b""", RegexOption.IGNORE_CASE)
    private fun key(name: String) = name.trim().lowercase().removePrefix("the ").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun detect(i: AchItem, titles: Map<String, String>): String? {
        val text = i.description?.trim() ?: return null
        if (text.length !in 8..200) return null
        val pack = last.matchEntire(text) ?: expansion.matchEntire(text)
        val named = pack ?: campaign.matchEntire(text)
        val title = (named ?: exact.matchEntire(text))?.groupValues?.get(1)?.trim() ?: return null
        if (title.length !in 3..120 || other.containsMatchIn(title)) return null
        val known = titles[key(title)]
            // "Clear KINGDOM HEARTS Ⅲ Re Mind": the add-on's name after the game's (6+ characters, so "Earth" never matches "Middle Earth")
            ?: if (named == null) titles.entries.firstOrNull { (k, _) -> k.length >= 6 && key(title).endsWith(" $k") }?.value else null
        if (known != null) return known
        if (named == null && i.group != null && episode.matches(title)) return title
        if (named == null || (pack == null && i.group == null)) return null
        return title
    }

    // IGDB lists cosmetic and store items beside story add-ons ("Firepower Pack", "Season Pass", "Original Soundtrack"); those are never campaigns.
    private val notCampaign = Regex("""\b(packs?|bundles?|soundtracks?|ost|skins?|costumes?|outfits?|cosmetics?|season pass|expansion pass|dlc pass|pass|upgrades?|editions?|art ?book|avatars?|themes?|boosters?|starter|pre-?order|currency|coins|points|weapons?|vehicles?|cars?|liveries|emotes?|stickers?|music|wallpapers?)\b""", RegexOption.IGNORE_CASE)

    /** The add-ons IGDB lists for the game, as campaigns: the game's name prefix dropped, store items left out. In IGDB's order. */
    fun canon(igdbJson: String?): List<String> = names(igdbJson).filter { !notCampaign.containsMatchIn(it) }.distinctBy(::key)

    private val sep = Regex("""^\s*[:\-–—]\s*""")

    /**
     * IGDB's add-on names without the game's: "Fallout: New Vegas - Honest Hearts" is "Honest Hearts", "Mass Effect 2: Arrival" is "Arrival". When the
     * name does not start with the game's, everything up to the first ": " goes ("Alan Wake II: Night Springs" for "Alan Wake 2").
     */
    fun names(igdbJson: String?): List<String> = names(IgdbMeta.parse(igdbJson))

    fun names(info: IgdbInfo?): List<String> = named(info).map { it.first }

    /** Each add-on's box art (an IGDB image id) by the name [names] gives it; add-ons with no cover are left out. */
    fun covers(info: IgdbInfo?): Map<String, String> =
        named(info).mapNotNull { (n, a) -> a.cover?.let { n to it } }.distinctBy { it.first }.toMap()

    private fun named(info: IgdbInfo?): List<Pair<String, IgdbRelated>> {
        if (info == null) return emptyList()
        // Oldest release first; add-ons IGDB has no date for keep their order after the dated ones
        return info.addons.sortedBy { it.released ?: Long.MAX_VALUE }.map { a ->
            val n = a.name.trim()
            val rest = if (n.length > info.name.length && n.startsWith(info.name, ignoreCase = true)) n.substring(info.name.length) else null
            (rest?.takeIf { sep.containsMatchIn(it) }?.replace(sep, "") ?: n.substringAfter(": ")).trim() to a
        }.filter { it.first.length in 3..120 }
    }

    private fun order(endings: List<AchItem>) = endings.sortedWith(compareBy({ !it.earned }, { it.earnedAt ?: "9999" })).map { it.name }.distinct()

    private fun done(name: String, endings: List<AchItem>, needAll: Boolean): DlcProgress {
        val earned = endings.filter { it.earned }
        if (needAll) {
            val finished = earned.size == endings.size
            val date = if (finished && earned.none { it.earnedAt == null }) earned.mapNotNull { it.earnedAt }.maxOrNull() else null
            return DlcProgress(name, finished, date, "${earned.size}/${endings.size} episodes", false, endings = order(endings))
        }
        val first = earned.minByOrNull { it.earnedAt ?: "9999" }
        val shown = first ?: endings.firstOrNull()
        return DlcProgress(name, first != null, first?.earnedAt, shown?.name, false, endings = listOfNotNull(shown?.name))
    }

    /**
     * For a game with a story ([listAll]), IGDB's add-ons ([canon]) are the list: each is a row whether or not it was bought, ticked off by a detected ending. A PSN trophy group of unnamed
     * episode endings ("Complete Episode 1: Number One Fan") belongs to the one IGDB add-on no ending names, when exactly one such group and add-on are
     * left (Night Springs), and is finished once every episode is. Detected endings IGDB does not list are added once earned. Manual decisions apply last.
     */
    fun resolve(items: List<AchItem>, igdbJson: String?, decisions: List<StoredStoryOverride>, listAll: Boolean = true): List<DlcProgress> {
        // [listAll] false (a game without a known story: strategy, sandbox, multiplayer): IGDB's add-ons only name endings, they are not rows
        val canon = if (listAll) canon(igdbJson) else emptyList()
        val titles = names(igdbJson).associateBy(::key)
        val detected = items.mapNotNull { item -> detect(item, titles)?.let { it to item } }
        val byName = detected.groupBy({ key(it.first) }, { it.second })
        val result = linkedMapOf<String, DlcProgress>()
        for (name in canon) result[key(name)] = byName[key(name)]?.let { done(name, it, false) } ?: DlcProgress(name, false, null, null, false)
        val episodes = detected.filter { (n, i) -> i.group != null && key(n) !in result && episode.matches(n) }.groupBy { it.second.group }
        val open = canon.filter { byName[key(it)] == null }
        val claimed = if (episodes.size == 1 && open.size == 1) episodes.values.single().map { key(it.first) }.toSet() else emptySet()
        if (claimed.isNotEmpty()) result[key(open.single())] = done(open.single(), episodes.values.single().map { it.second }, true)
        // An ending IGDB does not list is shown only once earned: trophy lists carry DLC groups whether or not the add-on was bought.
        for ((k, endings) in byName) {
            if (k in result || k in claimed || endings.none { it.earned }) continue
            result[k] = done(detected.first { key(it.first) == k }.first, endings, false)
        }
        val latest = decisions.sortedWith(compareBy({ it.observedAt }, { it.id })).associateBy { key(it.override.dlc!!.name) }
        for ((id, stored) in latest) {
            val o = stored.override
            val (name, mode) = o.dlc!!
            when (mode) {
                DlcMode.RESET -> continue
                DlcMode.REMOVE -> result.remove(id)
                DlcMode.FINISHED, DlcMode.OPEN -> result[id] = DlcProgress(name, mode == DlcMode.FINISHED, o.date, null, true)
                DlcMode.TRACK -> {
                    val refs = listOfNotNull(o.ach) + o.also
                    val matches = refs.mapNotNull { r -> items.find { it.source == r.source && it.sourceGameId == r.sourceGameId && it.achId == r.achId } }
                    val earned = matches.filter { it.earned }
                    val done = if (o.needAll) earned.size == refs.size else earned.isNotEmpty()
                    val date = when {
                        !done -> null
                        !o.needAll -> earned.mapNotNull { it.earnedAt }.minOrNull()
                        earned.any { it.earnedAt == null } -> null
                        else -> earned.mapNotNull { it.earnedAt }.maxOrNull()
                    }
                    val shown = if (o.needAll) order(matches) else listOfNotNull((earned.minByOrNull { it.earnedAt ?: "9999" } ?: matches.firstOrNull())?.name)
                    val proof = if (o.needAll) "${earned.size}/${refs.size} endings" else shown.firstOrNull()
                    result[id] = DlcProgress(name, done, date, proof, false, !done && matches.size < refs.size, shown)
                }
            }
        }
        // In release order (IGDB's add-ons, oldest first), then endings IGDB does not list, then campaigns added by hand
        return result.values.toList()
    }

    fun encode(rows: List<DlcProgress>) = JSONArray().also { a ->
        rows.forEach { r -> a.put(JSONObject().put("name", r.name).put("finished", r.finished).put("date", r.date)
            .put("evidence", r.evidence).put("manual", r.manual).put("missing", r.missing)
            .also { o -> if (r.endings.isNotEmpty()) o.put("en", JSONArray(r.endings)) }) }
    }

    fun decode(json: String?): List<DlcProgress> {
        if (json == null || !json.contains("\"dlc\"")) return emptyList()
        val rows = runCatching { JSONObject(json).optJSONArray("dlc") }.getOrNull() ?: return emptyList()
        return (0 until rows.length()).mapNotNull { i ->
            val r = rows.optJSONObject(i) ?: return@mapNotNull null
            DlcProgress(r.optString("name"), r.optBoolean("finished"), r.optString("date", "").ifEmpty { null },
                r.optString("evidence", "").ifEmpty { null }, r.optBoolean("manual"), r.optBoolean("missing"),
                r.optJSONArray("en")?.let { a -> List(a.length()) { a.optString(it) }.filter { it.isNotEmpty() } }.orEmpty())
        }
    }
}
