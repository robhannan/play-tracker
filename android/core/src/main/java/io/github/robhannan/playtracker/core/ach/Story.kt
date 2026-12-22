// Frozen for the Rust port (WP16, decision 11): change only with the matching Rust change.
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

/** One achievement of an ending group with its own earned state. */
data class StoryMember(val ref: StoryRef, val earned: Boolean, val earnedAt: String?, val campaign: String? = null, val missing: Boolean = false)

sealed class StoryOutcome {
    /** [ref] is null for named collections and manual completions without an achievement. [earnedAt] is ISO UTC, a manual date, or null (earned, time unknown). */
    data class Story(
        val ref: StoryRef?, val earned: Boolean, val earnedAt: String?, val confidence: Confidence, val why: String,
        val manual: Boolean = false, val candidates: List<StoryCandidate> = emptyList(),
        /** The ending group (v2): the game is finished when ANY member is earned; [ref] is one of them (the earliest earned core member, else the first core one), [earnedAt] the earliest earned date among all members. Empty for a manual pick. */
        val members: List<StoryMember> = emptyList(),
        /** A manual "all of" pick (a collection of several games): finished only when every member is earned. False for "any of". */
        val allOf: Boolean = false,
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

/**
 * A game for the classifier: all the items of all its source keys, IGDB's view, and the person's latest decision, if any. [otherPicks]: the endings picked by
 * hand on the game's other keys (each key's own latest decision, see [StoryOverrides.otherKeyPicks]), so a merge of two editions that each had the same
 * ending picked keeps both: the latest pick also counts as finished by an ending of the same name on another key.
 */
class StoryGame(val name: String, val items: List<AchItem>, val igdb: StoryIgdb? = null, val override: StoryOverride? = null, val otherPicks: List<AchRef> = emptyList())

object Story {
    /** A group larger than this is not a set of endings (a roguelike's ten) and stays unknown. */
    const val MAX_GROUP = 6

    // ---- text rules ----

    private val DLC = Regex("""\b(dlc|expansion|add-?on|season pass|downloadable|new campaign pack)\b""")
    /** Tutorial, first chapter, prologue, side content, completionist wording: never "finished the story". */
    private val EARLY = Regex(
        """\b(tutorial|prologue|training|introduction|intro|first (chapter|act|mission|level|episode)|(chapter|act|episode|mission)\s*(1|01|one|i)\b|""" +
            """side[- ](story|quest|mission|content)|bonus (story|chapter|mission)|mini-?game|epilogue)""",
    )
    /** The start, a side ending or a challenge mode, not the story's end: origin stories, secrets, challenge playlists and skull runs (Halo MCC). */
    private val NOT_END = Regex("""\borigin stor(y|ies)\b|\bsecrets?\b|\bplaylists?\b|\bskulls?\b|\b(a|an|one|another)\s+(?:[a-z'-]+\s+){0,2}(story|campaign)\b""")
    /** "Complete all chapters": the whole main sequence. Exempt from the all/count rules (which would otherwise drop it), still subject to the rest. */
    private val ALL_UNITS = Regex("""\b(complete|completed|finish|finished|beat|clear|cleared)\s+all\s+(the\s+)?(main\s+|story\s+)?(chapters|acts|episodes)\b(?!\s+(on|in|with|without|at|under|of\s+(the\s+)?(dlc|expansion)))\s*\.?$""")
    /** A chapter inside an episode/act/part ("Chapter 5 of Episode 1"): only the last chapter of the last episode could count, so these never form a sequence. */
    private val INNER = Regex("""\b(chapter|act|part|mission|level|scene)\s+\S+\s+(of|in)\s+(the\s+)?(episode|act|part|season)\b""")
    private val EXPLICIT_STORY_UNIT = Regex("""\bstory\s+(mission|chapter|act|episode)\s""")
    private val ALL_WORDS = Regex("""\b(all|every|each|both|100\s?%|completionist)\b""")
    private val ANY_DIFFICULTY = Regex("""\b(any|all|every) (difficulty|difficulties|setting|level)\b""")
    /** "any ... level/mission/chapter": one of many, never the end. (Run on text with "any difficulty" removed.) */
    private val ANY_UNIT = Regex("""\bany\b[a-z' -]{0,20}?\b(level|mission|chapter|stage|act|episode|quest|map)s?\b""")
    /** An achievement about achievements (an all-achievements / platinum one). */
    private val META_ACH = Regex("""\b(achievements?|trophies|trophy|platinum|gamerscore)\b""")
    /** Quantities and multiplayer: counts of things, matches, maps, online play. */
    private val COUNTED = Regex(
        """\b(complete|completed|finish|finished|beat|win|kill|killed|destroy|collect|earn|reach|score|play|get|use|defeat|capture)\s+(at least\s+|over\s+)?\d|""" +
            """\boutnumbered\b|\b\d+-to-\d+\b|\bplay (a|an|one)\s+(complete|full|whole)\b|\bat least\b(?!\s+(easy|normal|medium|hard|heroic|veteran|nightmare|legendary|insanity|insane)\b)|\bat most\b|\bfewer than\b|\bless than\b|\bmore than\b|\bdifferent\b|\ba total of\b|""" +
            """\b\d+\s+(kills?|killing|sprees?|deaths?|times|matches|games|maps|missions|levels|enemies|players|rounds|minutes|hours|days|stars|points)\b|""" +
            """\b(missions|levels|chapters|stages|quests|maps|matches|rounds|games)\b|\b(multiplayer|multi-player|online|ranked|versus|pvp|deathmatch|lobby|match)\b""",
    )
    /** The difficulty / mode table. Words count in quotes, after on/in/at, or next to difficulty/mode/setting/level. */
    private const val LEVELS = "easy|normal|casual|medium|hard|harder|hardest|veteran|legendary|heroic|insane|insanity|nightmare|expert|master|brutal|extreme|impossible|survivor|merciless|torment|" +
        "apocalypse|ultimate|mythic|hardcore|tactician|honou?r|ironman|iron man|permadeath|crushing|grounded|realistic|deity|immortal|suicidal|ruthless|lunatic"
    private val DIFF_CONTEXT = Regex("""\b(on|in|at|under)\s+(the\s+)?($LEVELS)\b|\b($LEVELS)\s+(difficulty|mode|setting|level)\b|\(($LEVELS)\)|["“]($LEVELS)["”]""")
    private val DIFF_BARE = Regex("""\b(hardest|nightmare|insane|insanity|legendary|veteran|merciless|impossible|apocalypse|hardcore|tactician|permadeath|iron ?man|1999 mode|survivor mode|honou?r mode|new game\s?(\+|plus)|ng\+)""")
    /** Constraints on how the game is finished: not a difficulty, an extra condition (no deaths, one bullet, without buying, speedrun, one sitting...). */
    private val CHALLENGE = Regex(
        """\bwithout\b(?!\s+(changing|lowering|reducing)\b)|\bno[- ]deaths?\b|deathless|never die|speed ?run|""" +
            """\bin (under|less than|fewer than|within)\b|\bwithin \d+|\bin \d+ (minutes|hours)|no damage|flawless|pacifist|one life|challenge mode|\bexactly\b|\bbullets?\b|\bfiring\b|""" +
            """\bsitting\b|\bdeaths?\b|\bdying\b|\bwhile (using|in|playing|having|wearing|being|with|only)\b|\bonly (using|with)\b""",
    )
    private val HARD_ONLY = Regex("""\b(hard|harder|hardest|veteran|legendary|heroic|insane|insanity|nightmare|expert|brutal|extreme|impossible|merciless|apocalypse|mythic|hardcore|tactician|deity|crushing)\b""")
    /** A rung a casual player gets: a difficulty ladder that includes one of these covers anyone who finished. */
    private val LOW_RUNG = Regex("""\b(easy|normal|casual|medium|any)\b""")
    /** "with / as / using X", co-op, solo: a variant of the same goal (ships, characters, karma paths). */
    private val VARIANT = Regex("""\b(with|as|using|playing as|in co-?op|solo|co-?op|cooperative)\b""")
    private val VICTORY = Regex("""\b(win|won|victory|conquer|conquest|dominat\w*)\b""")

    private const val VERB = "complete|completed|finish|finished|beat|beaten|clear|cleared|conclude|conquer|win"
    /** Up to four plain words between the verb and the noun; no action verbs (so "kill 50 enemies in the campaign" is not "finish the campaign"). */
    private const val FILL = """(?:(?!kill|destroy|collect|find|capture|steal|earn|defeat)[a-z'™-]+\s+){0,4}?"""
    private val T3 = listOf(
        Regex("""\b($VERB)\s+$FILL(story|campaign|storyline|story\s?mode|main quest|main storyline)\b(?!\s+(missions?|chapters?|battles?|maps?|levels?|stages?|quests?|acts?|episodes?|parts?|objectives?|scenarios?|skirmish\w*))"""),
        Regex("""\b(story|campaign|storyline)\s+(complete|completed|finished|cleared)\b"""),
        Regex("""(?<!\bat the\s)(?<!\bat the very\s)\bend of the (story|campaign|storyline)\b"""),
    )
    private val T2 = listOf(
        Regex("""\b($VERB)\s+(the\s+)?(whole\s+|entire\s+|full\s+|main\s+)?game\b(?!\s+(records?|sections?|logs?|books?|journals?|collections?|catalog(ue)?s?|encyclopedia|gallery|boards?|rooms?|centers?|centres?)\b)"""),
        Regex("""(?<!\bat the\s)\bend of the game\b|\b(reach|reached|see|saw)\s+the\s+(very\s+)?end\b(?!\s*[-\w])"""),
        Regex("""\b(roll|see|watch|view|reach|sit through)\s+(the\s+)?(end\s+)?credits\b|\bcredits\s+roll\b"""),
        Regex("""\b($VERB)\s+$FILL(final|last)\s+(chapter|mission|level|act|episode|stage)\b"""),
        Regex("""\b(defeat|beat|kill|destroy|vanquish|slay|conquer)\s+$FILL(final|last)\s+(boss|opponent|villain)\b"""),
        ALL_UNITS,
    )
    private val NUMBERED = Regex("""\b(chapter|act|episode|mission|sequence)\s+(\d{1,3}|[ivxl]{1,5}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)\b""")
    /** A numbered unit that belongs to a side track, not the main sequence. */
    private val SIDE_TRACK = Regex("""present[- ]day|\bside\b|optional|bonus|extra|co-?op|multiplayer|online|survival|challenge|special|training|contract""")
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

    /** Share the automatic classifier's exclusions with the manual ending picker. Extra groups
     * sometimes hold a whole game in a collection, so they can still be selected explicitly. */
    fun isAdditional(group: String?, name: String, description: String?) =
        group != null || DLC.containsMatchIn((name + ". " + description.orEmpty()).lowercase())

    private fun isDlc(i: AchItem) = isAdditional(i.group, i.name, i.description)
    private fun diffSpecific(t: String) =
        DIFF_BARE.containsMatchIn(t) || DIFF_CONTEXT.containsMatchIn(t) || (t.contains("difficulty") && !ANY_DIFFICULTY.containsMatchIn(t))
    private fun challenge(t: String) = CHALLENGE.containsMatchIn(t)
    private fun constrained(t: String) = diffSpecific(t) || challenge(t)

    /** Tier of the strongest story phrase in [t], 0 when none, and its reason. */
    private fun tierOf(t: String): Pair<Int, String> {
        if (T3.any { it.containsMatchIn(t) }) return 3 to "names the story or campaign"
        T2.forEachIndexed { k, r ->
            if (r.containsMatchIn(t)) return 2 to listOf("finishes the game", "the end of the game", "the credits", "the final chapter or mission", "the final boss", "every chapter")[k]
        }
        return 0 to ""
    }

    // ---- candidates of one source key ----

    /** PLAIN: an unconditioned completion. VARIANT: with/as/using X. DIFF: tied to a difficulty or mode. CHALLENGE: finish plus an extra constraint. */
    private enum class Kind { PLAIN, VARIANT, DIFF, CHALLENGE }

    private class Cand(val item: AchItem, val tier: Int, val reason: String, val kind: Kind)

    private class KeyResult(val story: StoryOutcome.Story?, val all: List<StoryCandidate>, val note: String, val victory: Boolean = false)

    /** Lower case, no trademark signs or bracketed suffix ("(2013)"), punctuation as spaces: for comparing a description with the game's name. */
    private fun norm(s: String) = s.lowercase().replace(Regex("""[™®©]"""), "").replace(Regex("""\([^)]*\)"""), " ")
        .replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    /** "Complete Alan Wake 2", "Complete FINAL FANTASY VII": the description is just "finish <the game's own name>". */
    private fun finishesByName(desc: String, gameName: String?): Boolean {
        val full = gameName?.let(::norm) ?: return false
        // "the" before the name only when the name has it ("Complete The Outer Worlds"); "Completed The Maquette" is a chapter of "Maquette"
        val n = full.removePrefix("the ").takeIf { it.length >= 3 } ?: return false
        val the = if (full.startsWith("the ")) "(the\\s+)?" else ""
        val d = norm(desc)
        return Regex("""^(complete|completed|finish|finished|beat|beaten|clear|cleared)\s+(the\s+game\s+)?""" + the + Regex.escape(n) + """(\s+(on|in|at)\s+(any|[a-z]+)\s+(difficulty|mode|setting)(\s+level)?)?$""").matches(d)
    }

    private fun phraseCandidates(items: List<AchItem>, gameName: String? = null): List<Cand> {
        val out = ArrayList<Cand>()
        for (i in items) {
            val t = text(i)
            if (isDlc(i) || EARLY.containsMatchIn(t) || NOT_END.containsMatchIn(t)) continue
            val noAnyDiff = t.replace(ANY_DIFFICULTY, " ")
            val desc0 = (i.description ?: "").lowercase().replace('’', '\'').trim()
            val allUnits = ALL_UNITS.containsMatchIn(desc0) || ALL_UNITS.containsMatchIn(i.name.lowercase().trim())
            if (!allUnits && (ALL_WORDS.containsMatchIn(noAnyDiff) || ANY_UNIT.containsMatchIn(noAnyDiff) || META_ACH.containsMatchIn(t) || COUNTED.containsMatchIn(noAnyDiff))) continue
            if (allUnits && (META_ACH.containsMatchIn(t) || ANY_UNIT.containsMatchIn(noAnyDiff))) continue
            val (tier, why) = if (finishesByName(i.description ?: "", gameName)) 2 to "finishes the game (by its name)" else tierOf(t)
            if (tier == 0) continue
            val desc = (i.description ?: "").lowercase().replace('’', '\'')
            val src = if (tierOf(desc).first > 0) desc else i.name.lowercase()
            val kind = when {
                challenge(t) -> Kind.CHALLENGE
                diffSpecific(t) -> Kind.DIFF
                VARIANT.containsMatchIn(src) -> Kind.VARIANT
                else -> Kind.PLAIN
            }
            out.add(Cand(i, tier, why, kind))
        }
        return out
    }

    private fun firstRarity(items: List<AchItem>): Double? =
        items.filter { EARLY.containsMatchIn(text(it)) && !isDlc(it) && tierOf(text(it)).first == 0 }.mapNotNull { it.rarity }.maxOrNull()

    private fun hardestRarity(items: List<AchItem>): Double? =
        // only completions on a hard setting ("Nightmare Territory: pick up a map" is a name, not a difficulty)
        items.filter { val t = text(it); HARD_ONLY.containsMatchIn(t) && diffSpecific(t) && tierOf(t).first > 0 }.mapNotNull { it.rarity }.minOrNull()

    /** True when the rarity contradicts: the story commoner than the first chapter, or rarer than the hardest-difficulty achievement. Neutral (false) without data. */
    private fun insane(r: Double?, first: Double?, hardest: Double?): Boolean =
        r != null && ((first != null && r > first + 0.5) || (hardest != null && r < hardest - 0.5))

    private fun cand(c: Cand) = StoryCandidate(c.item, c.tier, listOf(c.reason) + when (c.kind) {
        Kind.DIFF -> listOf("difficulty-specific"); Kind.CHALLENGE -> listOf("a challenge variant"); Kind.VARIANT -> listOf("a variant (with/as/co-op)"); Kind.PLAIN -> emptyList()
    })

    private fun ref(i: AchItem) = StoryRef(i.source, i.sourceGameId, i.achId, i.name)

    /**
     * An ending group: [core] are the candidates the confidence rests on, the variants / difficulty / challenge forms of the completion in [all] are added as
     * implied members (finishing on Insanity or with one bullet finishes the game; earning one can only add true positives). Over [MAX_GROUP] members the implied
     * ones are dropped; still over, the result is unknown.
     */
    private fun group(core: List<Cand>, all: List<Cand>, conf: Confidence, why: String, cands: List<StoryCandidate>): KeyResult {
        var members = (core + all.filter { it.kind != Kind.PLAIN && it !in core }).distinctBy { it.item.achId }
        if (members.size > MAX_GROUP) members = core
        if (members.size > MAX_GROUP) return KeyResult(null, cands, "${members.size} equally strong candidates (too many to be endings)")
        val earned = members.filter { it.item.earned }
        val rep = (earned.filter { it in core }.ifEmpty { earned }).minByOrNull { it.item.earnedAt ?: "9999" } ?: core.first()
        val at = earned.mapNotNull { it.item.earnedAt }.minOrNull()
        val ms = members.map { StoryMember(ref(it.item), it.item.earned, if (it.item.earned) it.item.earnedAt else null) }
        val victory = core.all { it.tier < 3 && VICTORY.containsMatchIn(text(it.item)) }
        return KeyResult(StoryOutcome.Story(ref(rep.item), earned.isNotEmpty(), if (earned.isNotEmpty()) at else null, conf, why, false, cands, ms), cands, "", victory)
    }

    private fun analyseKey(items: List<AchItem>, gameName: String? = null): KeyResult {
        val first = firstRarity(items)
        val hardest = hardestRarity(items)
        val cs = phraseCandidates(items, gameName)
        val numbered = numberedChapter(items)
        val allCands = (cs.map(::cand) + listOfNotNull(numbered?.let { StoryCandidate(it.item, 1, listOf(it.reason)) })).sortedByDescending { it.tier }
        fun bad(c: Cand) = insane(c.item.rarity, first, hardest)
        val plain = cs.filter { it.kind == Kind.PLAIN }
        if (plain.isNotEmpty()) {
            // the strongest tier, unless it is too crowded to be endings ("complete the story" of each of nine worlds) and a weaker one is not
            val tiers = plain.map { it.tier }.distinct().sortedDescending()
            val top = tiers.firstOrNull { t -> plain.count { it.tier == t } <= MAX_GROUP } ?: tiers.first()
            var pool = plain.filter { it.tier == top }
            var conf: Confidence
            var why: String
            if (pool.size == 1) {
                conf = if (top == 3) Confidence.HIGH else Confidence.MEDIUM
                why = pool[0].reason
                if (bad(pool[0])) { conf = conf.lower(); why += "; rarity looks wrong for a story end" }
            } else {
                // several equally strong: several endings; rarity may prune the ones that look wrong (only when every rarity is known)
                val known = pool.all { it.item.rarity != null }
                val sane = if (known) pool.filter { !bad(it) } else emptyList()
                if (known && sane.isNotEmpty() && sane.size < pool.size) { pool = sane; why = "only ${if (sane.size == 1) "the candidate" else "the candidates"} whose rarity fits" }
                else why = "${pool.size} equally strong candidates: any of them finishes the story"
                conf = if (pool.size <= 3) Confidence.MEDIUM else Confidence.LOW
                if (known && sane.isEmpty()) { conf = Confidence.LOW; why += "; rarity looks wrong for every one" }
            }
            return group(pool, cs, conf, why, allCands)
        }
        val variants = cs.filter { it.kind == Kind.VARIANT }
        if (variants.size >= 2) {
            // ships, characters, karma paths: all are the same completion, finishing with any of them counts
            val top = variants.maxOf { it.tier }
            val pool = variants.filter { it.tier == top }.let { if (it.size >= 2) it else variants }
            return group(pool, cs, Confidence.MEDIUM, "${pool.size} variants of the same completion (with/as/co-op): any of them finishes the game", allCands)
        }
        if (numbered != null) {
            var conf = Confidence.MEDIUM
            var why = numbered.reason
            if (numbered.gappy) { conf = Confidence.LOW; why += "; the numbering has gaps" }
            if (insane(numbered.item.rarity, first, hardest)) { conf = conf.lower(); why += "; rarity looks wrong for a story end" }
            val i = numbered.item
            return KeyResult(StoryOutcome.Story(ref(i), i.earned, if (i.earned) i.earnedAt else null, conf, why, false, allCands), allCands, "")
        }
        val diffs = cs.filter { it.kind == Kind.DIFF }
        if (diffs.isNotEmpty()) {
            // only difficulty-specific completions: the group is the ladder; earning one proves the story was finished, not earning one proves little
            val top = diffs.maxOf { it.tier }
            val pool = diffs.filter { it.tier == top }
            val ladder = pool.size >= 2 && pool.any { LOW_RUNG.containsMatchIn(text(it.item)) }
            val conf = if (ladder) Confidence.MEDIUM else Confidence.LOW
            return group(pool, cs, conf, if (ladder) "a difficulty ladder (${pool.size}) including a low rung" else "only difficulty-specific achievements exist", allCands)
        }
        if (cs.isNotEmpty()) {
            val what = if (cs.all { it.kind == Kind.CHALLENGE }) "only challenge variants (no deaths, one bullet, without buying...) read as the end" else "only a single variant (with/as/co-op) reads as the end"
            return KeyResult(null, allCands, what)
        }
        return KeyResult(null, allCands, "no achievement reads as the story's end")
    }

    private class Numbered(val item: AchItem, val reason: String, val gappy: Boolean)

    /** The highest of a clear sequence of numbered chapters: at least 3 consecutive numbers, max >= 3, at most 20% missing, and no side-track ("present day mission 4"). */
    private fun numberedChapter(items: List<AchItem>): Numbered? {
        class N(val item: AchItem, val noun: String, val n: Int, val inName: Boolean)
        val ns = ArrayList<N>()
        for (i in items) {
            if (isDlc(i)) continue
            val t = text(i)
            if (constrained(t) || ALL_WORDS.containsMatchIn(t) || SIDE_TRACK.containsMatchIn(t) || INNER.containsMatchIn(t)) continue
            val inName = NUMBERED.find(i.name.lowercase())
            val m = inName ?: NUMBERED.find(t) ?: continue
            val n = numberOf(m.groupValues[2]) ?: continue
            if (n > 40) continue
            ns.add(N(i, m.groupValues[1], n, inName != null))
        }
        val best = ns.groupBy { it.noun }.values.maxByOrNull { g -> g.map { it.n }.toSet().size } ?: return null
        val nums = best.map { it.n }.toSet()
        val max = nums.max()
        // "Complete story mission N" for 4 or more distinct N: the numbering may have gaps (some missions have no achievement), the highest is the last
        val explicit = nums.size >= 4 && best.all { EXPLICIT_STORY_UNIT.containsMatchIn(text(it.item)) }
        if (explicit) {
            val top = best.filter { it.n == max }
            val pick = top.filter { it.item.earned }.minByOrNull { it.item.earnedAt ?: "9999" } ?: top.first()
            return Numbered(pick.item, "the highest of ${nums.size} explicitly numbered story ${pick.noun}s (${pick.noun} $max)", false)
        }
        if (nums.size < 3 || max < 3 || nums.min() > 2) return null
        if (nums.size < 0.8 * max) return null
        var run = 0; var longest = 0
        for (k in 1..max) { if (k in nums) { run++; longest = maxOf(longest, run) } else run = 0 }
        if (longest < 3) return null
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

    private fun order(source: String) = when (source) { "steam" -> 0; "psn" -> 1; "xbox" -> 2; "android" -> 3; else -> 9 }

    /** The result for a game: the person's latest decision if there is one, else the rules. */
    fun classify(g: StoryGame): StoryOutcome {
        val auto by lazy { classifyAuto(g) }
        val o = g.override ?: return auto
        return when (o.action) {
            StoryAction.DLC, StoryAction.RESET, StoryAction.PERFECT, StoryAction.RESET_PERFECT -> auto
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
                fun find(r: AchRef) = g.items.firstOrNull { it.source == r.source && it.sourceGameId == r.sourceGameId && it.achId == r.achId }
                if (o.campaigns.isNotEmpty()) {
                    val members = (listOf(r) + o.also).zip(o.campaigns).map { (primary, campaign) ->
                        val available = listOfNotNull(primary, campaign.alternate).mapNotNull(::find)
                        val first = available.filter { it.earned }.minByOrNull { it.earnedAt ?: "9999" }
                        val evidence = first ?: available.firstOrNull()
                        val marker = evidence?.let(::ref) ?: StoryRef(primary.source, primary.sourceGameId, primary.achId, null)
                        StoryMember(marker, first != null, if (campaign.proofOnly) null else first?.earnedAt,
                            campaign.name, missing = evidence == null)
                    }
                    val done = members.all { it.earned }
                    val date = if (done && members.all { it.earnedAt != null }) members.mapNotNull { it.earnedAt }.maxOrNull() else null
                    return StoryOutcome.Story(null, done, date, Confidence.HIGH, "collection", true, members = members, allOf = true)
                }
                val i = find(r) ?: return StoryOutcome.Unknown("the achievement chosen by hand is not in the fetched data yet")
                // The same ending picked on another key of a merged game (another edition): an extra "any of" member. Matched by name, never by id
                // (PSN trophy ids repeat across every game), and only for a plain pick, never a collection.
                val names = (listOf(i) + o.also.mapNotNull(::find)).mapTo(HashSet()) { it.name.trim().lowercase() }
                val editions = if (o.needAll) emptyList() else g.otherPicks.mapNotNull(::find).filter { it.name.trim().lowercase() in names }
                    .filter { e -> e.source != i.source || e.sourceGameId != i.sourceGameId }
                if (o.also.isEmpty() && editions.isEmpty()) return StoryOutcome.Story(ref(i), i.earned, i.earnedAt, Confidence.HIGH, "chosen by hand", true)
                if (o.also.isEmpty() && !o.needAll) {
                    val all = (listOf(i) + editions).distinctBy { Triple(it.source, it.sourceGameId, it.achId) }
                    val earned = all.filter { it.earned }
                    val rep = earned.minByOrNull { it.earnedAt ?: "9999" } ?: i
                    return StoryOutcome.Story(ref(rep), earned.isNotEmpty(), earned.mapNotNull { it.earnedAt }.minOrNull(), Confidence.HIGH,
                        "chosen by hand (the same ending on ${all.size} merged keys)", true)
                }
                val all = (listOf(i) + o.also.mapNotNull(::find) + editions).distinctBy { Triple(it.source, it.sourceGameId, it.achId) }
                val earned = all.filter { it.earned }
                val ms = all.map { StoryMember(ref(it), it.earned, if (it.earned) it.earnedAt else null) }
                if (o.needAll) {
                    // "all of" (a collection): finished when the last one is earned, on that date; one not fetched yet means not finished
                    val done = earned.size == all.size && all.size == 1 + o.also.size
                    val rep = if (done) earned.maxByOrNull { it.earnedAt ?: "" } ?: i else all.firstOrNull { !it.earned } ?: i
                    val at = if (done && earned.all { it.earnedAt != null }) earned.mapNotNull { it.earnedAt }.maxOrNull() else null
                    return StoryOutcome.Story(ref(rep), done, at, Confidence.HIGH, "chosen by hand (all of ${1 + o.also.size}, ${earned.size} earned)", true, members = ms, allOf = true)
                }
                // an "any of" pick: finished when any of them is earned, on the earliest date
                val rep = earned.minByOrNull { it.earnedAt ?: "9999" } ?: i
                StoryOutcome.Story(ref(rep), earned.isNotEmpty(), earned.mapNotNull { it.earnedAt }.minOrNull(), Confidence.HIGH, "chosen by hand (any of ${all.size})", true,
                    members = ms)
            }
        }
    }

    fun classifyAuto(g: StoryGame): StoryOutcome {
        val byKey = g.items.groupBy { it.source to it.sourceGameId }
        val results = byKey.entries.sortedWith(compareBy({ order(it.key.first) }, { it.key.second })).map { analyseKey(it.value, g.name) }
        val strategy = g.igdb?.genres.orEmpty().any { gn -> gn.lowercase().let { "strategy" in it || "4x" in it } }
        // a strategy game's victory types (win by science, by conquest...) are not a story
        val victoryOnly = strategy && results.any { it.story != null } && results.all { it.story == null || it.victory }
        val stories = if (victoryOnly) emptyList() else results.mapNotNull { it.story }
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
        if (victoryOnly) return StoryOutcome.Unknown("a strategy game whose candidates are all victory types, not a story", cands)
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
