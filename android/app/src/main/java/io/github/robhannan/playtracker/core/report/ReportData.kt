package io.github.robhannan.playtracker.core.report

import io.github.robhannan.playtracker.core.derive.Totals
import io.github.robhannan.playtracker.core.sources.XboxEdition
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** One source key of a game, with how it got there (`exact`, `name`, `user`; see 4.2). */
data class ReportKey(val source: String, val sourceGameId: String, val how: String) {
    val ref: KeyRef get() = KeyRef(source, sourceGameId)
}

data class HiddenGame(val name: String, val keys: List<KeyRef>)

data class ReportGame(
    val id: Int, val name: String, val keys: List<ReportKey>, val manualPerfect: Boolean = false,
    val xboxEditions: Set<XboxEdition> = emptySet(),
    val platformOverrides: Map<String, Set<Int>> = emptyMap(),
) {
    val xboxPlatforms = xboxEditions.mapTo(sortedSetOf()) { it.platformId }
    fun automatic(platform: String): Set<Int> = if (platform == "xbox") xboxPlatforms else emptySet()
    fun editions(platform: String) = platformOverrides[platform] ?: automatic(platform)
    fun platformName(platform: String, both: Boolean) = editions(platform).takeIf { it.isNotEmpty() }?.joinToString(" + ", transform = PlayedPlatforms::name) ?: Fmt.platform(platform, both)
    fun platformColour(platform: String) = editions(platform).firstOrNull()?.let(PlayedPlatforms::colour) ?: platform
    fun withOverrides(prefs: io.github.robhannan.playtracker.core.prefs.GamePrefs?) =
        if (prefs == null || prefs.platformOverrides.isEmpty()) this else copy(platformOverrides = prefs.platformOverrides)
}

/** A `play_days` row. Only the last two weeks are needed by the page. */
data class ReportDay(val gameId: Int, val platform: String, val date: String, val minutes: Int, val known: Boolean, val basis: String = "")

/** One game's play on one platform on one heatmap day: [minutes] with [known] false when only "played" is known; [imported]: from a dated import (Sony's data report), not tracked. */
data class HeatPlay(val gameId: Int, val minutes: Int, val known: Boolean, val imported: Boolean = false, val platform: String = "")

/**
 * Evidence that one game was played on one heatmap day without any time for it: [achievements] earned that day (achievements or trophies, `ach_items`) and/or
 * [lastPlayed] (the day of a platform's reported last-played time for the game). The heatmap hatches a day with no play at all but such evidence.
 */
data class HeatUnk(val gameId: Int, val achievements: Int = 0, val lastPlayed: Boolean = false)

data class ReportSession(val gameId: Int?, val platform: String, val start: String, val end: String?, val basis: String)

/**
 * A game's time on one platform: [lifetimeMinutes] is the first total seen (play from before tracking began; null if none or
 * unknown), [trackedMinutes] the sum of its play days since tracking began. [lastPlayed] is the latest play day, a local date.
 * [lifetimeAtLeast]: the lifetime figure is a lower bound (an import such as the Switch's Play Activity "played for N hours or more");
 * with a null [lifetimeMinutes] it means "played a little while": played, how long unknown.
 */
data class ReportTotal(
    val gameId: Int, val platform: String, val lifetimeMinutes: Int?, val trackedMinutes: Int,
    val firstPlayed: String?, val lastPlayed: String?, val trackedSince: String?, val lifetimeAtLeast: Boolean = false,
    /** How many play days (dates with tracked play) this platform has; only the games list's "Days played" sort uses it. */
    val trackedDays: Int = 0,
    /** True when at least one of this platform's play days has known minutes (`minutes_known`); a day that only says "played" does not count. */
    val trackedKnown: Boolean = false,
) {
    /**
     * Play time on this platform is **unknown**, which is not zero: no lifetime figure (a null minutes, such as most Xbox 360 era titles that have no
     * MinutesPlayed), not even a lower bound, and no tracked play day with known minutes. A lifetime of 0 is a known zero and is not unknown.
     */
    val unknown: Boolean get() = lifetimeMinutes == null && !lifetimeAtLeast && trackedMinutes == 0 && !trackedKnown
}

/** A source's most recent run, and when it last succeeded. Times are UTC ISO strings. */
data class ReportSource(
    val name: String, val lastOk: String?, val lastRunAt: String?, val lastRunOk: Boolean?, val error: String?, val lastCount: Int?,
)

data class ReportCandidate(val gameName: String, val key: KeyRef)

/** An interval of console time whose game isn't known (WP8); the user names it with an `assign`. */
data class ReportItem(val device: String, val start: String, val end: String?, val candidates: List<ReportCandidate>)

/**
 * What one source key's latest `total` observation for one platform said (nothing is fetched for this; it is already stored).
 * [minutes] is null when the source gave none (some Xbox titles). [category], [playCount] and [conceptId] only come from PSN.
 */
data class ReportFact(
    val source: String, val sourceGameId: String, val platform: String, val title: String?, val observedAt: String,
    val minutes: Int?, val lastPlayed: String?, val firstPlayed: String?, val category: String?, val playCount: Int?, val conceptId: Long?,
    val atLeast: Boolean = false,
) {
    companion object {
        /** The overview only needs this one field from each latest total. */
        fun lastPlayedDay(payload: String, zone: ZoneId = Totals.LONDON): LocalDate? {
            if (!payload.contains("\"last_played\"")) return null
            val iso = try { org.json.JSONObject(payload).optString("last_played") } catch (_: org.json.JSONException) { return null }
            return Fmt.localDate(iso, zone)
        }

        /** Reads the stored payload (4.2); null when it is not JSON. Only the fields listed above are kept. */
        fun parse(source: String, sourceGameId: String, platform: String?, title: String?, observedAt: String, payload: String): ReportFact? {
            val j = try { org.json.JSONObject(payload) } catch (e: org.json.JSONException) { return null }
            fun str(k: String): String? = if (j.isNull(k)) null else j.optString(k, "").ifEmpty { null }
            return ReportFact(
                source, sourceGameId, platform ?: "", title, observedAt,
                if (j.isNull("minutes") || !j.has("minutes")) null else j.optInt("minutes"),
                str("last_played"), str("first_played"), str("category"),
                if (j.isNull("play_count") || !j.has("play_count")) null else j.optInt("play_count"),
                if (j.isNull("concept_id") || !j.has("concept_id")) null else j.optLong("concept_id"),
                j.optBoolean("at_least", false),
            )
        }
    }
}

/**
 * One game's detail page (`GET /game/<key>`): only this game's rows. [days] are all its tracked play days (any date), [sessions] its
 * newest sessions (at most [MAX_SESSIONS], out of [sessionCount]), [facts] the latest stored total of each of its keys per platform.
 */
class GameDetail(
    val now: Instant,
    game: ReportGame,
    val totals: List<ReportTotal>,
    val days: List<ReportDay>,
    val sessions: List<ReportSession>,
    val sessionCount: Int,
    val facts: List<ReportFact>,
    /** This game's cached artwork (poster, backdrop, logo), or null. */
    val art: GameArt? = null,
    /** This game's achievement rows (status ok), one per source key that has any (Steam, PlayStation, Xbox). */
    val ach: List<io.github.robhannan.playtracker.core.ach.AchRow> = emptyList(),
    /** Dated days from an import (basis `import`, e.g. Sony's data report): approximate, part of the time before tracking, so never in [days] or "tracked". */
    val importedDays: List<ReportDay> = emptyList(),
    /** IGDB details of this game (the match in use, its stored details, library links), or null. */
    val igdb: IgdbDetail? = null,
    /** The stored story answer and the achievements to pick an ending from (stage 2 of story completion); null before anything is computed. */
    val story: StoryDetail? = null,
    /** The game's custom goals and their progress (core/goals), or null when it has none. */
    val goals: io.github.robhannan.playtracker.core.goals.GoalSheet? = null,
    val achievementItems: List<io.github.robhannan.playtracker.core.ach.AchItem> = emptyList(),
    /** The person's rating, favourite and bookmark of this game (core/prefs). */
    val prefs: io.github.robhannan.playtracker.core.prefs.GamePrefs = io.github.robhannan.playtracker.core.prefs.GamePrefs(),

    val wanted: WantToPlay? = null,
    val historical: PlayedChoice? = null,
) {
    val game = game.withOverrides(prefs)
    val plannedOnly: Boolean get() = wanted != null && game.keys.isEmpty()

    companion object { const val MAX_SESSIONS = 200 }
}

class ReportData(
    val now: Instant,
    val games: List<ReportGame>,
    val days: List<ReportDay>,
    val sessions: List<ReportSession>,
    val totals: List<ReportTotal>,
    val sources: List<ReportSource>,
    val items: List<ReportItem>,
    /** Cached artwork by game id (empty when none has been downloaded); the pages fall back to the monogram tile without it. */
    val art: Map<Int, GameArt> = emptyMap(),
    /** Achievement rows by game id (only games that have some); the report's cards show a small progress mark from them. */
    val ach: Map<Int, List<io.github.robhannan.playtracker.core.ach.AchRow>> = emptyMap(),
    /** Minutes per local day with play (key present = an active day) for the last [Heatmap.WINDOW_DAYS] days; null: derive it from [days]. */
    val daily: Map<java.time.LocalDate, Int>? = null,
    /** The day tracking began (an ISO date), when earlier than the first play day; days before the earliest known day show as no data. */
    val trackedSince: String? = null,
    /** Minutes per local day of dated import play (basis `import`: Sony's data report) for the heatmap window; approximate, never in [daily] or the weeks. */
    val importedDaily: Map<java.time.LocalDate, Int> = emptyMap(),
    /** Genres and first release date by game id (only games with stored IGDB details): the Games list's genre filter and release-date sort. */
    val igdb: Map<Int, io.github.robhannan.playtracker.core.igdb.IgdbBrief> = emptyMap(),
    /** Per game and local day for the heatmap window (tracked and imported play): the breakdown in a day's text. Null: derive it from [days]. */
    val dayGames: Map<java.time.LocalDate, List<HeatPlay>>? = null,
    /** Per local day (Europe/London) the games played that day with unknown time: earned achievements (`ach_items`) or a reported last-played time; the heatmap hatches such days that have no play. */
    val unknownDays: Map<java.time.LocalDate, List<HeatUnk>> = emptyMap(),
    /** The stored story answer by game id (`story_result`): the finished chip on a card, the Story filter and the sort by finish date. A game without one has none of these. */
    val story: Map<Int, StoryBrief> = emptyMap(),
    /** Latest local play date reported by the platforms per game, independent of tracked minutes. */
    val reportedLast: Map<Int, LocalDate> = emptyMap(),
    val hiddenGames: List<HiddenGame> = emptyList(),
    /**
     * By (game id, platform): when a source without sessions last reported new play (the `observed_at` of its latest `daily` or `total` observation, so
     * Nintendo's daily minutes or a platform total that grew), for the last two weeks. Only the header's last-played tie-break uses it ([Hero.lastPlayed]).
     */
    val seenAt: Map<Pair<Int, String>, Instant> = emptyMap(),
    val droppedKeys: Set<KeyRef> = emptySet(),
    val gamePrefs: Map<Int, io.github.robhannan.playtracker.core.prefs.GamePrefs> = emptyMap(),
    val wantedGames: List<WantToPlay> = emptyList(),
    val savedPosters: Map<KeyRef, ArtRef> = emptyMap(),
    /** First release by IGDB id for Start Playing picks with stored details; see [WantToPlay.upcoming]. */
    val wantReleases: Map<Long, Long?> = emptyMap(),
    val playedGames: List<PlayedChoice> = emptyList(),
    /** Genres and first release date by IGDB id for [playedGames] with stored details: their cards' genre filter and release-date sort. */
    val playedIgdb: Map<Long, io.github.robhannan.playtracker.core.igdb.IgdbBrief> = emptyMap(),
    val playedCompletions: Map<KeyRef, StoryBrief> = emptyMap(),
    /** Keys of [playedGames] (and Start Playing picks) linked to SteamGridDB; a played game's card without one is marked as missing it. */
    val pageSgdbLinked: Set<KeyRef> = emptySet(),
    /** SteamGridDB art (with the user's image choices) of played-only games, by their page key, for the Library carousel. */
    val playedArt: Map<KeyRef, GameArt> = emptyMap(),
    val playedPrefs: Map<KeyRef, io.github.robhannan.playtracker.core.prefs.GamePrefs> = emptyMap(),
    val recentManualFinishes: Map<KeyRef, String> = emptyMap(),
    /** Latest play per game on this month and day before the heatmap window. */
    val olderPlayDates: Map<Int, LocalDate> = emptyMap(),
)

/** Weeks run Monday to Sunday on the local calendar (Europe/London). */
object Weeks {
    fun today(now: Instant, zone: ZoneId = Totals.LONDON): LocalDate = now.atZone(zone).toLocalDate()
    fun monday(date: LocalDate): LocalDate = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    /** The date strings of the week beginning [monday], Monday first. */
    fun dates(monday: LocalDate): List<String> = (0L..6L).map { monday.plusDays(it).toString() }
}

/** Formatting shared by the page and the TV screen. */
object Fmt {
    fun localDate(iso: String?, zone: ZoneId): LocalDate? {
        if (iso == null) return null
        val i = Html.parseInstant(iso)
        return if (i != null) i.atZone(zone).toLocalDate() else if (iso.length >= 10) Fmt.parseDate(iso.substring(0, 10)) else null
    }

    /** "1 h 25 m", "2 h", "40 m", "0 m". */
    fun minutes(m: Int): String {
        val v = if (m < 0) 0 else m
        val h = v / 60
        val r = v % 60
        return when {
            h == 0 -> "$r m"
            r == 0 -> "$h h"
            else -> "$h h $r m"
        }
    }

    /**
     * The label for a platform id (display only; the stored ids never change). 'steam' is Steam play not on the Deck or Mac, which is PC play, and
     * 'pc' is Xbox/Game Pass PC play. A game with only one of them shows plain "PC"; a game with both ([pcBoth], see [pcBoth]) labels each with its
     * source, "PC (Steam)" and "PC (Xbox)", so the two stay distinguishable.
     */
    fun platform(p: String, pcBoth: Boolean = false): String = when (p) {
        "ps5" -> "PS5"; "ps4" -> "PS4"; "switch2" -> "Switch 2"; "switch" -> "Switch"; "xbox" -> "Xbox"; "mac" -> "Mac"; "deck" -> "Steam Deck"; "android" -> "Android"
        "ea" -> "PC (EA)"
        "pc" -> if (pcBoth) "PC (Xbox)" else "PC"
        "steam" -> if (pcBoth) "PC (Steam)" else "PC"
        else -> p
    }

    /** True when [platforms] (all of one game's platforms, lifetime and tracked) include both the Steam remainder and the Xbox PC platform. */
    fun pcBoth(platforms: Collection<String>): Boolean = "steam" in platforms && "pc" in platforms

    /** "3 of 4 completed" over a game's achievement rows, for a heading. */
    fun achSummary(rows: List<io.github.robhannan.playtracker.core.ach.AchRow>): String {
        val done = rows.count { it.completed }
        return if (rows.size == 1) (if (done == 1) "100%" else "${rows[0].percent}%") else "$done of ${rows.size} at 100%"
    }

    /** Shown for a game or platform whose play time is unknown (never "0 m"). */
    const val UNKNOWN = "Unknown"

    /** Every platform of the game has unknown time (and there is at least one). */
    fun allUnknown(totals: List<ReportTotal>): Boolean = totals.isNotEmpty() && totals.all { it.unknown }

    /** Some but not all platforms have unknown time: the known sum is then a lower bound, marked "+ ?". */
    fun someUnknown(totals: List<ReportTotal>): Boolean = totals.any { it.unknown } && !allUnknown(totals)

    /** Why a platform has no time, for the detail page. */
    fun unknownWhy(platform: String): String =
        if (platform == "xbox" || platform == "pc") "Xbox doesn't report play time for this game" else "${platform(platform)} doesn't report play time for this game"

    /** "31 h+" when [atLeast] (a lower bound), else as [minutes]. */
    fun minutes(m: Int, atLeast: Boolean): String = minutes(m) + if (atLeast) "+" else ""

    const val LITTLE_WHILE = "played a little while"

    /**
     * A game's time over [totals] (any number of platforms): lifetime plus tracked, with a "+" when any lifetime figure is a lower bound,
     * and "played a little while" when the only thing known is a lifetime of unknown length and nothing tracked. Known minutes are summed;
     * unknown ones add nothing.
     */
    fun total(totals: List<ReportTotal>): String = total(totals.sumOf { it.lifetimeMinutes ?: 0 }, totals.sumOf { it.trackedMinutes }, totals.any { it.lifetimeAtLeast })

    fun total(lifetime: Int, tracked: Int, atLeast: Boolean): String =
        if (lifetime + tracked == 0 && atLeast) LITTLE_WHILE else minutes(lifetime + tracked, atLeast)

    /** The same for one platform: [m] is its lifetime plus tracked minutes. */
    fun total(t: ReportTotal, m: Int): String = if (m == 0 && t.lifetimeAtLeast) LITTLE_WHILE else minutes(m, t.lifetimeAtLeast)

    /** The lifetime ("before tracking") part alone. */
    fun lifetime(totals: List<ReportTotal>): String {
        val m = totals.sumOf { it.lifetimeMinutes ?: 0 }
        val atLeast = totals.any { it.lifetimeAtLeast }
        return if (m == 0 && atLeast) LITTLE_WHILE else minutes(m, atLeast)
    }

    /** Whose achievements a list holds: the phone's `android` key holds Google Play Games achievements (WP14 part B), every other source its own. */
    fun achSource(s: String): String = if (s == "android") source("gpg") else source(s)

    fun source(s: String): String = when (s) {
        "psn" -> "PlayStation"; "steam" -> "Steam"; "ea" -> "EA app"; "xbox" -> "Xbox"; "nintendo" -> "Nintendo"; "mac" -> "Mac agent"; "tv" -> "TV watcher"; "android" -> "Android phone"; "gpg" -> "Google Play Games"
        "derive" -> "Derive (rebuild)"; "art" -> "Artwork"; "sgdb" -> "SteamGridDB artwork"; "igdb" -> "IGDB game details"; "achievements" -> "Achievements"; "manual" -> "Manual"; "goals" -> "Goals"
        "import:switch-play-activity" -> "Switch Play Activity"; "import:psn-gdpr" -> "Sony data report"
        else -> if (s.startsWith("import:")) "Import " + s.removePrefix("import:") else s
    }

    private val DOW = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    private val MON = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** "Mon 14 Dec". */
    fun dayLabel(d: LocalDate): String = "${DOW[d.dayOfWeek.value - 1]} ${d.dayOfMonth} ${MON[d.monthValue - 1]}"

    /** "14 Dec 2026". */
    fun dateLabel(d: LocalDate): String = "${d.dayOfMonth} ${MON[d.monthValue - 1]} ${d.year}"

    /** "Tue 15 Dec 18:41" in [zone]. */
    fun dateTime(i: Instant, zone: ZoneId): String {
        val z = i.atZone(zone)
        return "${dayLabel(z.toLocalDate())} ${two(z.hour)}:${two(z.minute)}"
    }

    /**
     * How long ago [then] was at [now], for "Updated ...": "just now" (under a minute, or a clock that is slightly ahead), "1 minute ago", "5 minutes ago",
     * "1 hour ago", "2 hours ago", "yesterday" (24 to 47 hours), "3 days ago". Elapsed time, not calendar days. The page's script has the same rules.
     */
    fun ago(then: Instant, now: Instant): String {
        val s = now.epochSecond - then.epochSecond
        val m = s / 60
        val h = m / 60
        val d = h / 24
        return when {
            s < 60 -> "just now"
            m < 60 -> if (m == 1L) "1 minute ago" else "$m minutes ago"
            h < 24 -> if (h == 1L) "1 hour ago" else "$h hours ago"
            d == 1L -> "yesterday"
            else -> "$d days ago"
        }
    }

    fun clock(i: Instant, zone: ZoneId): String { val z = i.atZone(zone); return "${two(z.hour)}:${two(z.minute)}" }

    private fun two(n: Int) = if (n < 10) "0$n" else "$n"

    fun parseDate(s: String): LocalDate? = try { LocalDate.parse(s) } catch (e: java.time.format.DateTimeParseException) { null }
}

/** What to do about a failed run, shown next to the error. Null when there's nothing specific to say. */
object Fixes {
    fun forError(source: String, error: String?): String? {
        val e = error ?: return null
        val notSet = Regex("""^([a-z]+\.[a-z0-9]+) not set""").find(e)
        return when {
            e == "PSN needs a new NPSSO" ->
                "Sign in at playstation.com, get a new NPSSO, then save it in Settings, Accounts and keys (or run tools/push-secret psn.npsso)."
            e == "Nintendo needs a new sign-in: run tools/auth-nintendo.ts start/finish" || e == "nintendo.session not set" || (source == "nintendo" && e.contains("HTTP 401")) ->
                "Choose Start Nintendo sign-in in Settings, Accounts and keys (or run tools/auth-nintendo.ts start, sign in, then finish)."
            e.startsWith("Nintendo needs a newer Parental Controls app version") ->
                "Nintendo changed the required app version. In NintendoSource.kt set APP_VERSION and APP_BUILD to the values in pynintendoparental's const.py (github.com/pantherale0/pynintendoparental), rebuild and install."
            e == io.github.robhannan.playtracker.core.sources.EaSource.LOGIN || e == "ea.session not set" ->
                "In the Playd phone app, open Settings and choose Sign in again under Accounts and keys (or run swift tools/auth-ea.swift on the Mac)."
            e.startsWith("OpenXBL key rejected") || (source == "xbox" && Regex("""HTTP 40[13]""").containsMatchIn(e)) ->
                "Sign in at xbl.io, create a new API key, then save it in Settings, Accounts and keys (or run tools/push-secret xbox.openxbl)."
            e == "steamgriddb key rejected" -> "Get a new key at steamgriddb.com/profile/preferences/api, then save it in Settings, Accounts and keys (or run tools/push-secret steamgriddb.apikey). Until then the platforms' images are used."
            notSet != null -> "Save it in Settings, Accounts and keys, or run tools/push-secret ${notSet.groupValues[1]} and paste the value when asked."
            e.startsWith("steam id not set") -> "Enter your SteamID64 in Settings, Accounts and keys."
            e.contains("game details private") -> "Set the Steam profile's Game details to Public, then wait for the next run."
            source == "steam" && Regex("""steam HTTP 40[13]""").containsMatchIn(e) ->
                "Steam rejected the key. Check it is current (steamcommunity.com/dev/apikey), then save it in Settings, Accounts and keys (or run tools/push-secret steam.apikey)."
            e.contains("rate limited") || e.contains("network error") || e == "timed out" || Regex("""HTTP 5\d\d""").containsMatchIn(e) ->
                "Probably temporary; it retries on the next hourly run."
            else -> null
        }
    }
}
