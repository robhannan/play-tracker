package io.github.robhannan.playtracker.core.ach

import io.github.robhannan.playtracker.core.igdb.IgdbMeta

/**
 * Story completion, stage 1 (no `android.*`): which achievement means "finished the story", from the fetched achievement items of a game's sources
 * (`ach_items`) and IGDB's modes and time to beat. Rules only, no guessing: an unclear game is [StoryOutcome.Unknown], never a coin flip. See
 * "Story completion (stage 1)" in docs/PLAN.md section 8 for the rules in prose.
 */
enum class Confidence {
    HIGH, MEDIUM, LOW;
    val wire: String get() = name.lowercase()
    fun lower(): Confidence = when (this) { HIGH -> MEDIUM; else -> LOW }
    fun atMost(o: Confidence): Confidence = if (ordinal >= o.ordinal) this else o
}

/** The achievement chosen as "finished the story". */
data class StoryRef(val source: String, val sourceGameId: String, val achId: String, val name: String?)

/** One candidate with how strongly it reads as the story's end: [tier] 3 explicit story/campaign, 2 game / credits / final chapter or boss, 1 highest numbered chapter. */
data class StoryCandidate(val item: AchItem, val tier: Int, val reasons: List<String>)

sealed class StoryOutcome {
    /** [ref] is null only for a manual "finished by hand" on a game with no known story achievement. [earnedAt] is ISO UTC, a manual date, or null (earned, time unknown). */
    data class Story(
        val ref: StoryRef?, val earned: Boolean, val earnedAt: String?, val confidence: Confidence, val why: String,
        val manual: Boolean = false, val candidates: List<StoryCandidate> = emptyList(),
    ) : StoryOutcome()
    data class NoStory(val why: String, val manual: Boolean = false) : StoryOutcome()
    data class Unknown(val why: String, val candidates: List<StoryCandidate> = emptyList()) : StoryOutcome()
}

/** What IGDB says about the game (the stored `igdb_meta` JSON, trimmed); [hasDetails] false when the game has no IGDB match or IGDB had nothing. */
data class StoryIgdb(val modes: List<String>, val genres: List<String>, val ttbNormally: Int?, val hasDetails: Boolean) {
    companion object {
        fun from(json: String?): StoryIgdb? {
            val i = IgdbMeta.parse(json) ?: return null
            return StoryIgdb(i.modes, i.genres, i.ttb?.normally, true)
        }
    }
}

/** A game for the classifier: all the items of all its source keys, IGDB's view, and the person's latest decision, if any. */
class StoryGame(val name: String, val items: List<AchItem>, val igdb: StoryIgdb? = null, val override: StoryOverride? = null)

object Story {
    // ---- text rules ----

    private val DLC = Regex("""\b(dlc|expansion|add-?on|season pass|downloadable|new campaign pack)\b""")
    /** Tutorial, first chapter, prologue, side content, completionist wording: never "finished the story". */
    private val EARLY = Regex(
        """\b(tutorial|prologue|training|introduction|intro|first (chapter|act|mission|level|episode)|(chapter|act|episode|mission)\s*(1|01|one|i)\b|""" +
            """side[- ](story|quest|mission|content)|bonus (story|chapter|mission)|mini-?game|epilogue)""",
    )
    private val ALL_WORDS = Regex("""\b(all|every|each|both|100\s?%|completionist)\b""")
    private val ANY_DIFFICULTY = Regex("""\b(any|all|every) (difficulty|difficulties|setting|level)\b""")
    private const val LEVELS = "easy|normal|casual|medium|hard|harder|hardest|veteran|legendary|insane|nightmare|expert|master|brutal|extreme|impossible|survivor|merciless|torment|apocalypse|ultimate|mythic"
    private val DIFF_CONTEXT = Regex("""\b(on|in|at|under)\s+(the\s+)?($LEVELS)\b|\b($LEVELS)\s+(difficulty|mode|setting)\b|\(($LEVELS)\)""")
    private val DIFF_BARE = Regex("""\b(hardest|nightmare|insane|legendary|veteran|merciless|impossible|apocalypse|new game\s?(\+|plus))""")
    private val DIFF_SPECIAL = Regex(
        """without (dying|taking damage|being hit|using|a single death)|no[- ]deaths?\b|deathless|never die|speed ?run|\bin (under|less than|fewer than|within) \d|\bwithin \d+|""" +
            """\bin \d+ (minutes|hours)|no damage|flawless|pacifist|iron ?man|one life|permadeath|\bng\+|challenge mode""",
    )
    private val HARD_ONLY = Regex("""\b(hard|harder|hardest|veteran|legendary|insane|nightmare|expert|brutal|extreme|impossible|merciless|apocalypse|mythic)\b""")
    /** "with / as / using X", co-op, solo: a variant of the same goal, counted once per goal. */
    private val VARIANT = Regex("""\b(with|as|using|playing as|in co-?op|in multiplayer|online|solo|co-?op|cooperative|with a friend)\b""")

    private const val VERB = "complete|completed|finish|finished|beat|beaten|clear|cleared|conclude|conquer|win"
    private val T3 = listOf(
        Regex("""\b($VERB)\b[\w\s,'"-]{0,30}?\b(story|campaign|storyline|story\s?mode|main quest|main storyline)\b"""),
        Regex("""\b(story|campaign|storyline)\s+(complete|completed|finished|cleared)\b"""),
        Regex("""\bend of the (story|campaign|storyline)\b"""),
    )
    private val T2 = listOf(
        Regex("""\b($VERB)\s+(the\s+)?(whole\s+|entire\s+|full\s+|main\s+)?game\b"""),
        Regex("""\bend of the game\b"""),
        Regex("""\b(roll|see|watch|view|reach|sit through)\s+(the\s+)?(end\s+)?credits\b|\bcredits\s+roll\b"""),
        Regex("""\b($VERB)\b[\w\s,'"-]{0,20}?\b(final|last)\s+(chapter|mission|level|act|episode|stage)\b"""),
        Regex("""\b(defeat|beat|kill|destroy|vanquish|slay|conquer)\b[\w\s,'"-]{0,20}?\b(final|last)\s+(boss|enemy|opponent|villain)\b"""),
    )
    private val NUMBERED = Regex("""\b(chapter|act|episode|mission)\s+(\d{1,3}|[ivxl]{1,5}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)\b""")
    private val WORD_NUMBERS = listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty")
    private val NO_STORY_MODES = setOf("multiplayer", "massively multiplayer online (mmo)", "battle royale")
    private val STORY_FRIENDLY_MODES = setOf("single player", "co-operative", "split screen")
    private val NO_STORY_GENRES = setOf("sport", "card & board game", "music", "quiz/trivia")

    private fun text(i: AchItem) = (i.name + ". " + (i.description ?: "")).lowercase().replace('’', '\'')

    private fun roman(s: String): Int? {
        if (s.isEmpty() || !s.all { it in "ivxl" }) return null
        val v = mapOf('i' to 1, 'v' to 5, 'x' to 10, 'l' to 50)
        var total = 0
        for (k in s.indices) { val a = v.getValue(s[k]); val b = if (k + 1 < s.length) v.getValue(s[k + 1]) else 0; total += if (a < b) -a else a }
        return total.takeIf { it in 1..60 }
    }

    private fun numberOf(s: String): Int? = s.toIntOrNull() ?: WORD_NUMBERS.indexOf(s).takeIf { it >= 0 }?.plus(1) ?: roman(s)

    private fun isDlc(i: AchItem) = i.group != null || DLC.containsMatchIn(text(i))
    private fun diffSpecific(t: String) =
        DIFF_SPECIAL.containsMatchIn(t) || DIFF_BARE.containsMatchIn(t) || DIFF_CONTEXT.containsMatchIn(t) || (t.contains("difficulty") && !ANY_DIFFICULTY.containsMatchIn(t))

    /** Tier of the strongest story phrase in [t], 0 when none, and its reason. */
    private fun tierOf(t: String): Pair<Int, String> {
        if (T3.any { it.containsMatchIn(t) }) return 3 to "names the story or campaign"
        T2.forEachIndexed { k, r ->
            if (r.containsMatchIn(t)) return 2 to listOf("finishes the game", "the end of the game", "the credits", "the final chapter or mission", "the final boss")[k]
        }
        return 0 to ""
    }

    // ---- candidates of one source key ----

    private class Cand(val item: AchItem, val tier: Int, val reason: String, val diff: Boolean, val variant: Boolean, val groupKey: String)

    private class Group(val members: List<Cand>) {
        val tier = members.maxOf { it.tier }
        val earnedMembers = members.filter { it.item.earned }
        val earned get() = earnedMembers.isNotEmpty()
        val earnedAt: String? get() = earnedMembers.mapNotNull { it.item.earnedAt }.minOrNull()
        val rep: Cand get() = earnedMembers.minByOrNull { it.item.earnedAt ?: "9999" } ?: members.first()
        val variant get() = members.all { it.variant }
        val rarity: Double? get() = rep.item.rarity
    }

    private class KeyResult(val story: StoryOutcome.Story?, val tie: List<StoryCandidate>, val all: List<StoryCandidate>, val note: String)

    private fun phraseCandidates(items: List<AchItem>): List<Cand> {
        val out = ArrayList<Cand>()
        for (i in items) {
            val t = text(i)
            if (isDlc(i) || EARLY.containsMatchIn(t)) continue
            if (ALL_WORDS.containsMatchIn(t.replace(ANY_DIFFICULTY, " "))) continue
            val (tier, why) = tierOf(t)
            if (tier == 0) continue
            val desc = (i.description ?: "").lowercase().replace('\u2019', '\'')
            val src = if (tierOf(desc).first > 0) desc else i.name.lowercase()
            val vs = VARIANT.find(src)
            val key = (if (vs != null) src.substring(0, vs.range.first) else src).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
            out.add(Cand(i, tier, why, diffSpecific(t), vs != null, key))
        }
        return out
    }

    private fun groups(cs: List<Cand>): List<Group> = cs.groupBy { it.groupKey + "|" + it.variant }.values.map { Group(it) }

    private fun firstRarity(items: List<AchItem>): Double? =
        items.filter { EARLY.containsMatchIn(text(it)) && !isDlc(it) && tierOf(text(it)).first == 0 }.mapNotNull { it.rarity }.maxOrNull()

    private fun hardestRarity(items: List<AchItem>): Double? =
        items.filter { val t = text(it); HARD_ONLY.containsMatchIn(t) && diffSpecific(t) }.mapNotNull { it.rarity }.minOrNull()

    /** True when the rarity contradicts: the story commoner than the first chapter, or rarer than the hardest-difficulty achievement. Neutral (false) without data. */
    private fun insane(r: Double?, first: Double?, hardest: Double?): Boolean =
        r != null && ((first != null && r > first + 0.5) || (hardest != null && r < hardest - 0.5))

    private fun cand(c: Cand) = StoryCandidate(c.item, c.tier, listOf(c.reason) + (if (c.diff) listOf("difficulty-specific") else emptyList()) + (if (c.variant) listOf("a variant (with/as/co-op)") else emptyList()))

    private fun story(g: Group, tier: Int, conf: Confidence, why: String, all: List<StoryCandidate>): StoryOutcome.Story {
        val i = g.rep.item
        return StoryOutcome.Story(StoryRef(i.source, i.sourceGameId, i.achId, i.name), g.earned, if (g.earned) g.earnedAt else null, conf, why, false, all)
    }

    private fun analyseKey(items: List<AchItem>): KeyResult {
        val first = firstRarity(items)
        val hardest = hardestRarity(items)
        val cs = phraseCandidates(items)
        val numbered = numberedChapter(items)
        val allCands = (cs.map(::cand) + listOfNotNull(numbered?.let { StoryCandidate(it.item, 1, listOf(it.reason)) })).sortedByDescending { it.tier }
        val anyDiff = cs.filter { !it.diff }
        if (anyDiff.isNotEmpty()) {
            val pool0 = anyDiff.filter { !it.variant }.ifEmpty { anyDiff }
            val top = pool0.maxOf { it.tier }
            val gs = groups(pool0.filter { it.tier == top })
            if (gs.size == 1) {
                val g = gs[0]
                var conf = if (top == 3) Confidence.HIGH else Confidence.MEDIUM
                if (g.variant) conf = conf.atMost(Confidence.MEDIUM)
                var why = g.rep.reason
                if (insane(g.rarity, first, hardest)) { conf = conf.lower(); why += "; rarity looks wrong for a story end" }
                return KeyResult(story(g, top, conf, why, allCands), emptyList(), allCands, "")
            }
            // several equally strong: the rarity check may break the tie, never alone
            val sane = gs.filter { it.rarity != null && !insane(it.rarity, first, hardest) }
            val knownAll = gs.all { it.rarity != null }
            if (knownAll && sane.size == 1) {
                val g = sane[0]
                return KeyResult(story(g, top, Confidence.MEDIUM, g.rep.reason + "; the only candidate whose rarity fits", allCands), emptyList(), allCands, "")
            }
            return KeyResult(null, gs.map { cand(it.rep) }, allCands, "${gs.size} equally strong candidates")
        }
        if (numbered != null) {
            var conf = Confidence.MEDIUM
            var why = numbered.reason
            if (numbered.gappy) { conf = Confidence.LOW; why += "; the numbering has gaps" }
            if (insane(numbered.item.rarity, first, hardest)) { conf = conf.lower(); why += "; rarity looks wrong for a story end" }
            val i = numbered.item
            return KeyResult(StoryOutcome.Story(StoryRef(i.source, i.sourceGameId, i.achId, i.name), i.earned, if (i.earned) i.earnedAt else null, conf, why, false, allCands), emptyList(), allCands, "")
        }
        if (cs.isNotEmpty()) {
            // only difficulty-specific candidates: earning one proves the story was finished, not earning it proves nothing
            val gs = groups(cs.filter { !it.variant }.ifEmpty { cs }.let { p -> p.filter { it.tier == p.maxOf { c -> c.tier } } })
            if (gs.size == 1) return KeyResult(story(gs[0], gs[0].tier, Confidence.LOW, gs[0].rep.reason + "; only difficulty-specific achievements exist", allCands), emptyList(), allCands, "")
            return KeyResult(null, gs.map { cand(it.rep) }, allCands, "${gs.size} difficulty-specific candidates")
        }
        return KeyResult(null, emptyList(), allCands, "no achievement reads as the story's end")
    }

    private class Numbered(val item: AchItem, val reason: String, val gappy: Boolean)

    private fun numberedChapter(items: List<AchItem>): Numbered? {
        class N(val item: AchItem, val noun: String, val n: Int, val inName: Boolean)
        val ns = ArrayList<N>()
        for (i in items) {
            if (isDlc(i)) continue
            val t = text(i)
            if (diffSpecific(t) || ALL_WORDS.containsMatchIn(t)) continue
            val inName = NUMBERED.find(i.name.lowercase())
            val m = inName ?: NUMBERED.find(t) ?: continue
            val n = numberOf(m.groupValues[2]) ?: continue
            if (n > 40) continue
            ns.add(N(i, m.groupValues[1], n, inName != null))
        }
        val best = ns.groupBy { it.noun }.values.maxByOrNull { g -> g.map { it.n }.toSet().size } ?: return null
        val nums = best.map { it.n }.toSet()
        if (nums.size < 3 || nums.min() > 2) return null
        val max = nums.max()
        if (nums.size < 0.6 * max) return null
        val top = best.filter { it.n == max }
        val pick = (top.filter { it.inName }.ifEmpty { top }).let { c -> c.firstOrNull { it.item.earned }?.let { c.filter { x -> x.item.earned }.minByOrNull { x -> x.item.earnedAt ?: "9999" } } ?: c.first() }
        return Numbered(pick.item, "the highest of ${nums.size} numbered ${pick.noun}s (${pick.noun} $max)", nums.size < 0.9 * max)
    }

    /** True when the key's items hold at least one story candidate (used to decide whether the Steam rarity list is worth a request). */
    fun hasCandidate(items: List<AchItem>): Boolean = phraseCandidates(items).isNotEmpty() || numberedChapter(items) != null

    // ---- the game ----

    private fun multiplayerOnly(g: StoryIgdb?): Boolean {
        if (g == null || g.modes.isEmpty()) return false
        val m = g.modes.map { it.lowercase() }.toSet()
        return m.none { it in STORY_FRIENDLY_MODES } && m.any { it in NO_STORY_MODES }
    }

    private fun order(source: String) = when (source) { "steam" -> 0; "psn" -> 1; "xbox" -> 2; else -> 9 }

    /** The result for a game: the person's latest decision if there is one, else the rules. */
    fun classify(g: StoryGame): StoryOutcome {
        val auto by lazy { classifyAuto(g) }
        val o = g.override ?: return auto
        return when (o.action) {
            StoryAction.RESET -> auto
            StoryAction.NO_STORY -> StoryOutcome.NoStory("marked as having no story by hand", true)
            StoryAction.FINISHED -> {
                val ref = (auto as? StoryOutcome.Story)?.ref
                StoryOutcome.Story(ref, true, o.date, Confidence.HIGH, "marked finished by hand", true)
            }
            StoryAction.NOT_FINISHED -> {
                val ref = (auto as? StoryOutcome.Story)?.ref
                StoryOutcome.Story(ref, false, null, Confidence.HIGH, "marked not finished by hand", true)
            }
            StoryAction.STORY_ACH -> {
                val r = o.ach ?: return auto
                val i = g.items.firstOrNull { it.source == r.source && it.sourceGameId == r.sourceGameId && it.achId == r.achId }
                    ?: return StoryOutcome.Unknown("the achievement chosen by hand is not in the fetched data yet")
                StoryOutcome.Story(StoryRef(i.source, i.sourceGameId, i.achId, i.name), i.earned, i.earnedAt, Confidence.HIGH, "chosen by hand", true)
            }
        }
    }

    fun classifyAuto(g: StoryGame): StoryOutcome {
        val byKey = g.items.groupBy { it.source to it.sourceGameId }
        val results = byKey.entries.sortedWith(compareBy({ order(it.key.first) }, { it.key.second })).map { analyseKey(it.value) }
        val stories = results.mapNotNull { it.story }
        val cands = results.flatMap { it.all }.sortedByDescending { it.tier }.take(3)
        if (multiplayerOnly(g.igdb)) {
            return if (stories.isEmpty()) StoryOutcome.NoStory("IGDB lists only multiplayer modes (${g.igdb!!.modes.joinToString(", ")})")
            else StoryOutcome.Unknown("IGDB says multiplayer only but an achievement reads as a story end", stories.mapNotNull { st -> st.ref?.let { r -> g.items.firstOrNull { i -> i.achId == r.achId && i.source == r.source }?.let { StoryCandidate(it, 3, listOf(st.why)) } } })
        }
        if (stories.isNotEmpty()) {
            val earned = stories.filter { it.earned }
            val pick = if (earned.isNotEmpty()) earned.minWith(compareBy({ it.earnedAt ?: "9999" })) else stories.minWith(compareBy({ it.confidence.ordinal }))
            return pick
        }
        if (g.items.isEmpty()) return StoryOutcome.Unknown("no achievement data fetched yet")
        val ig = g.igdb
        if (results.none { it.all.isNotEmpty() } && ig != null) {
            if (ig.genres.any { it.lowercase() in NO_STORY_GENRES }) return StoryOutcome.NoStory("IGDB genre ${ig.genres.first { it.lowercase() in NO_STORY_GENRES }}")
            val singlePlayer = ig.modes.any { it.equals("Single player", true) }
            if (ig.hasDetails && ig.ttbNormally == null && (ig.modes.isEmpty() || !singlePlayer)) return StoryOutcome.NoStory("IGDB has no main-story time to beat and no single-player mode")
        }
        val why = results.map { it.note }.filter { it.isNotEmpty() }.distinct().joinToString("; ").ifEmpty { "no achievement reads as the story's end" }
        return StoryOutcome.Unknown(why, cands)
    }
}
