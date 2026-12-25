//! `report/ReportData.kt`: what the pages are drawn from ([`ReportData`] and its rows), [`weeks`], [`fmt`] and
//! [`fixes`]. [`GameDetail`] holds the game page's data.
//!
//! Kotlin's `HashMap<Int, …>` fields are `BTreeMap`s here: for the dense game ids derive makes (1..n), the JVM's
//! `HashMap` iterates in ascending key order too, so the pages that walk them see the same order.

use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};

use crate::ach::dlc::DlcProgress;
use crate::ach::row::AchRow;
use crate::ach::story_results::StoryMemberRow;
use crate::ach::story_results::StoryState;
use crate::igdb::meta::IgdbBrief;
use crate::json::{JsonObject, OrgJson};
use crate::model::GameKey;
use crate::prefs::GamePrefs;
use crate::sources::xbox::XboxEdition;
use crate::zone::{Instant, LocalDate, Zone};

use super::art_view::{ArtRef, GameArt};
use super::played_choice::PlayedChoice;
use super::played_platforms;
use super::want_to_play::WantToPlay;

/// `KeyRef` (`report/Resolve.kt`): a game's id in a source, as the page and the alias payloads name it. The model's
/// [`GameKey`] is the same pair.
pub type KeyRef = GameKey;

/// `ReportKey`: one source key of a game, with how it got there (`exact`, `name`, `user`; 4.2).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReportKey {
    pub source: String,
    pub source_game_id: String,
    pub how: String,
}

impl ReportKey {
    pub fn new(source: &str, source_game_id: &str, how: &str) -> ReportKey {
        ReportKey {
            source: source.into(),
            source_game_id: source_game_id.into(),
            how: how.into(),
        }
    }

    pub fn key_ref(&self) -> KeyRef {
        GameKey::new(self.source.clone(), self.source_game_id.clone())
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HiddenGame {
    pub name: String,
    pub keys: Vec<KeyRef>,
}

/// `ReportGame`. `xbox_editions` keep the order they were found in (a `LinkedHashSet` in Kotlin).
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct ReportGame {
    pub id: i32,
    pub name: String,
    pub keys: Vec<ReportKey>,
    pub manual_perfect: bool,
    pub xbox_editions: Vec<XboxEdition>,
    pub platform_overrides: BTreeMap<String, Vec<i32>>,
}

impl ReportGame {
    pub fn new(id: i32, name: &str, keys: Vec<ReportKey>) -> ReportGame {
        ReportGame {
            id,
            name: name.into(),
            keys,
            ..ReportGame::default()
        }
    }

    /// `xboxPlatforms`: the editions' IGDB platform ids, sorted.
    pub fn xbox_platforms(&self) -> Vec<i32> {
        let set: BTreeSet<i32> = self.xbox_editions.iter().map(|e| e.platform_id()).collect();
        set.into_iter().collect()
    }

    pub fn automatic(&self, platform: &str) -> Vec<i32> {
        if platform == "xbox" {
            self.xbox_platforms()
        } else {
            Vec::new()
        }
    }

    pub fn editions(&self, platform: &str) -> Vec<i32> {
        match self.platform_overrides.get(platform) {
            Some(v) => v.clone(),
            None => self.automatic(platform),
        }
    }

    pub fn platform_name(&self, platform: &str, both: bool) -> String {
        let e = self.editions(platform);
        if e.is_empty() {
            fmt::platform(platform, both)
        } else {
            e.iter()
                .map(|&id| played_platforms::name(id))
                .collect::<Vec<_>>()
                .join(" + ")
        }
    }

    pub fn platform_colour(&self, platform: &str) -> String {
        match self.editions(platform).first() {
            Some(&id) => played_platforms::colour(id).to_string(),
            None => platform.to_string(),
        }
    }

    pub fn with_overrides(&self, prefs: Option<&GamePrefs>) -> ReportGame {
        match prefs {
            Some(p) if !p.platform_overrides.is_empty() => ReportGame {
                platform_overrides: p.platform_overrides.clone(),
                ..self.clone()
            },
            _ => self.clone(),
        }
    }
}

/// A `play_days` row. Only the last two weeks are needed by the page.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReportDay {
    pub game_id: i32,
    pub platform: String,
    pub date: String,
    pub minutes: i32,
    pub known: bool,
    pub basis: String,
}

/// One game's play on one platform on one heatmap day (`imported`: from a dated import).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HeatPlay {
    pub game_id: i32,
    pub minutes: i32,
    pub known: bool,
    pub imported: bool,
    pub platform: String,
}

/// Evidence that a game was played on a heatmap day without any time for it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HeatUnk {
    pub game_id: i32,
    pub achievements: i32,
    pub last_played: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReportSession {
    pub game_id: Option<i32>,
    pub platform: String,
    pub start: String,
    pub end: Option<String>,
    pub basis: String,
}

/// A game's time on one platform (see the Kotlin for each field).
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct ReportTotal {
    pub game_id: i32,
    pub platform: String,
    pub lifetime_minutes: Option<i32>,
    pub tracked_minutes: i32,
    pub first_played: Option<String>,
    pub last_played: Option<String>,
    pub tracked_since: Option<String>,
    pub lifetime_at_least: bool,
    pub tracked_days: i32,
    pub tracked_known: bool,
}

impl ReportTotal {
    /// Play time on this platform is unknown, which is not zero.
    pub fn unknown(&self) -> bool {
        self.lifetime_minutes.is_none() && !self.lifetime_at_least && self.tracked_minutes == 0 && !self.tracked_known
    }
}

/// A source's most recent run, and when it last succeeded. Times are UTC ISO strings.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReportSource {
    pub name: String,
    pub last_ok: Option<String>,
    pub last_run_at: Option<String>,
    pub last_run_ok: Option<bool>,
    pub error: Option<String>,
    pub last_count: Option<i32>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReportCandidate {
    pub game_name: String,
    pub key: KeyRef,
}

/// An interval of console time whose game isn't known (WP8).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReportItem {
    pub device: String,
    pub start: String,
    pub end: Option<String>,
    pub candidates: Vec<ReportCandidate>,
}

/// What one source key's latest `total` observation for one platform said.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReportFact {
    pub source: String,
    pub source_game_id: String,
    pub platform: String,
    pub title: Option<String>,
    pub observed_at: String,
    pub minutes: Option<i32>,
    pub last_played: Option<String>,
    pub first_played: Option<String>,
    pub category: Option<String>,
    pub play_count: Option<i32>,
    pub concept_id: Option<i64>,
    pub at_least: bool,
}

impl ReportFact {
    /// `lastPlayedDay`: the local day of a stored total's `last_played`, the only field the overview needs.
    pub fn last_played_day(payload: &str, zone: &Zone) -> Option<LocalDate> {
        if !payload.contains("\"last_played\"") {
            return None;
        }
        let j: JsonObject = serde_json::from_str(payload).ok()?;
        fmt::local_date(Some(&j.opt_string("last_played")), zone)
    }

    /// Reads the stored payload (4.2); `None` when it is not JSON.
    pub fn parse(
        source: &str,
        source_game_id: &str,
        platform: Option<&str>,
        title: Option<&str>,
        observed_at: &str,
        payload: &str,
    ) -> Option<ReportFact> {
        let j: JsonObject = serde_json::from_str(payload).ok()?;
        let str_ = |k: &str| -> Option<String> {
            if j.is_null(k) {
                return None;
            }
            Some(j.opt_string_or(k, "")).filter(|s| !s.is_empty())
        };
        let num = |k: &str| (!j.is_null(k) && j.has(k)).then(|| j.opt_int(k));
        Some(ReportFact {
            source: source.into(),
            source_game_id: source_game_id.into(),
            platform: platform.unwrap_or("").into(),
            title: title.map(Into::into),
            observed_at: observed_at.into(),
            minutes: num("minutes"),
            last_played: str_("last_played"),
            first_played: str_("first_played"),
            category: str_("category"),
            play_count: num("play_count"),
            concept_id: (!j.is_null("concept_id") && j.has("concept_id")).then(|| j.opt_long("concept_id")),
            at_least: j.opt_boolean_or("at_least", false),
        })
    }
}

/// `StoryBrief` (`StoryView.kt`): a game's stored story answer as the Games list needs it. `finished_at` is ISO UTC,
/// `YYYY-MM-DD`, or `None`.
#[derive(Clone, Debug, PartialEq)]
pub struct StoryBrief {
    pub state: StoryState,
    pub finished_at: Option<String>,
    pub manual: bool,
    pub campaigns: Vec<StoryMemberRow>,
    pub dlc: Vec<DlcProgress>,
}

impl StoryBrief {
    pub fn new(state: StoryState, finished_at: Option<String>, manual: bool) -> StoryBrief {
        StoryBrief {
            state,
            finished_at,
            manual,
            campaigns: Vec::new(),
            dlc: Vec::new(),
        }
    }
}

/// All rows for one game. Imported days are already included in lifetime totals.
#[derive(Clone, Debug, Default)]
pub struct GameDetail {
    pub now: Instant,
    pub game: ReportGame,
    pub totals: Vec<ReportTotal>,
    pub days: Vec<ReportDay>,
    pub sessions: Vec<ReportSession>,
    pub session_count: i32,
    pub facts: Vec<ReportFact>,
    pub art: Option<GameArt>,
    pub ach: Vec<AchRow>,
    pub imported_days: Vec<ReportDay>,
    pub igdb: Option<super::igdb_view::IgdbDetail>,
    pub story: Option<super::story_view::StoryDetail>,
    pub goals: Option<crate::goals::GoalSheet>,
    pub achievement_items: Vec<crate::ach::items::AchItem>,
    pub prefs: GamePrefs,
    pub wanted: Option<WantToPlay>,
    pub historical: Option<PlayedChoice>,
}

impl GameDetail {
    pub const MAX_SESSIONS: usize = 200;
    pub fn planned_only(&self) -> bool {
        self.wanted.is_some() && self.game.keys.is_empty()
    }
    pub fn info(&self) -> Option<&crate::igdb::meta::IgdbInfo> {
        self.igdb.as_ref()?.info.as_ref()
    }
}

/// Everything the report page shows (`ReportQueries.load`). See the Kotlin for each field.
#[derive(Clone, Debug, Default)]
pub struct ReportData {
    pub now: Instant,
    pub games: Vec<ReportGame>,
    pub days: Vec<ReportDay>,
    pub sessions: Vec<ReportSession>,
    pub totals: Vec<ReportTotal>,
    pub sources: Vec<ReportSource>,
    pub items: Vec<ReportItem>,
    pub art: BTreeMap<i32, GameArt>,
    pub ach: BTreeMap<i32, Vec<AchRow>>,
    /// Minutes per local day with play for the heatmap window; `None`: derive it from `days`.
    pub daily: Option<BTreeMap<LocalDate, i32>>,
    pub tracked_since: Option<String>,
    pub imported_daily: BTreeMap<LocalDate, i32>,
    pub igdb: BTreeMap<i32, IgdbBrief>,
    /// Per game and local day for the heatmap window, in the query's row order per day; `None`: derive it from `days`.
    pub day_games: Option<BTreeMap<LocalDate, Vec<HeatPlay>>>,
    pub unknown_days: BTreeMap<LocalDate, Vec<HeatUnk>>,
    pub story: BTreeMap<i32, StoryBrief>,
    pub reported_last: BTreeMap<i32, LocalDate>,
    pub hidden_games: Vec<HiddenGame>,
    pub seen_at: HashMap<(i32, String), Instant>,
    pub dropped_keys: HashMap<KeyRef, Instant>,
    pub game_prefs: BTreeMap<i32, GamePrefs>,
    pub wanted_games: Vec<WantToPlay>,
    pub saved_posters: HashMap<KeyRef, ArtRef>,
    pub want_releases: HashMap<i64, Option<i64>>,
    pub played_games: Vec<PlayedChoice>,
    pub played_igdb: HashMap<i64, IgdbBrief>,
    pub played_completions: HashMap<KeyRef, StoryBrief>,
    pub page_sgdb_linked: HashSet<KeyRef>,
    pub played_art: HashMap<KeyRef, GameArt>,
    pub played_prefs: HashMap<KeyRef, GamePrefs>,
    pub recent_manual_finishes: HashMap<KeyRef, String>,
    pub older_play_dates: BTreeMap<i32, LocalDate>,
}

impl Default for Instant {
    fn default() -> Instant {
        Instant::of_epoch_second(0)
    }
}

/// `Weeks`: weeks run Monday to Sunday on the local calendar.
pub mod weeks {
    use crate::zone::{Instant, LocalDate, Zone};

    pub fn today(now: Instant, zone: &Zone) -> LocalDate {
        now.date(zone)
    }

    pub fn monday(date: LocalDate) -> LocalDate {
        date.plus_days(-i64::from(super::fmt::day_of_week(date) - 1))
    }

    /// The date strings of the week beginning `monday`, Monday first.
    pub fn dates(monday: LocalDate) -> Vec<String> {
        (0..7).map(|i| monday.plus_days(i).to_string()).collect()
    }
}

/// `Fmt`: formatting shared by the page and the TV screen.
pub mod fmt {
    use super::ReportTotal;
    use crate::zone::{Instant, LocalDate, Zone};

    /// ISO day of the week: 1 is Monday, 7 Sunday.
    pub fn day_of_week(d: LocalDate) -> i32 {
        (d.epoch_day() + 3).rem_euclid(7) as i32 + 1
    }

    pub fn local_date(iso: Option<&str>, zone: &Zone) -> Option<LocalDate> {
        let iso = iso?;
        match Instant::parse(iso) {
            Some(i) => Some(i.date(zone)),
            None => iso.get(..10).and_then(LocalDate::parse),
        }
    }

    /// "1 h 25 m", "2 h", "40 m", "0 m".
    pub fn minutes(m: i32) -> String {
        let v = m.max(0);
        let (h, r) = (v / 60, v % 60);
        if h == 0 {
            format!("{r} m")
        } else if r == 0 {
            format!("{h} h")
        } else {
            format!("{h} h {r} m")
        }
    }

    /// The label for a platform id (display only).
    pub fn platform(p: &str, pc_both: bool) -> String {
        match p {
            "ps5" => "PS5",
            "ps4" => "PS4",
            "switch2" => "Switch 2",
            "switch" => "Switch",
            "nintendo3ds" => "3DS",
            "xbox" => "Xbox",
            "mac" => "Mac",
            "deck" => "Steam Deck",
            "android" => "Android",
            "ea" => "PC (EA)",
            "pc" if pc_both => "PC (Xbox)",
            "pc" => "PC",
            "steam" if pc_both => "PC (Steam)",
            "steam" => "PC",
            other => other,
        }
        .to_string()
    }

    /// True when `platforms` include both the Steam remainder and the Xbox PC platform.
    pub fn pc_both<'a>(platforms: impl IntoIterator<Item = &'a str>) -> bool {
        let (mut steam, mut pc) = (false, false);
        for p in platforms {
            steam |= p == "steam";
            pc |= p == "pc";
        }
        steam && pc
    }

    /// "3 of 4 completed" over a game's achievement rows, for a heading.
    pub fn ach_summary(rows: &[crate::ach::row::AchRow]) -> String {
        let done = rows.iter().filter(|r| r.completed()).count();
        if rows.len() == 1 {
            if done == 1 {
                "100%".into()
            } else {
                format!("{}%", rows[0].percent())
            }
        } else {
            format!("{done} of {} at 100%", rows.len())
        }
    }

    pub const UNKNOWN: &str = "Unknown";

    pub fn all_unknown(totals: &[ReportTotal]) -> bool {
        !totals.is_empty() && totals.iter().all(ReportTotal::unknown)
    }

    pub fn some_unknown(totals: &[ReportTotal]) -> bool {
        totals.iter().any(ReportTotal::unknown) && !all_unknown(totals)
    }

    pub fn unknown_why(platform: &str) -> String {
        if platform == "xbox" || platform == "pc" {
            "Xbox doesn't report play time for this game".into()
        } else {
            format!(
                "{} doesn't report play time for this game",
                self::platform(platform, false)
            )
        }
    }

    /// "31 h+" when `at_least`, else as [`minutes`].
    pub fn minutes_at_least(m: i32, at_least: bool) -> String {
        minutes(m) + if at_least { "+" } else { "" }
    }

    pub const LITTLE_WHILE: &str = "played a little while";

    /// A game's time over `totals`: lifetime plus tracked (see the Kotlin).
    pub fn total(totals: &[ReportTotal]) -> String {
        total_of(
            totals.iter().map(|t| t.lifetime_minutes.unwrap_or(0)).sum(),
            totals.iter().map(|t| t.tracked_minutes).sum(),
            totals.iter().any(|t| t.lifetime_at_least),
        )
    }

    pub fn total_of(lifetime: i32, tracked: i32, at_least: bool) -> String {
        if lifetime + tracked == 0 && at_least {
            LITTLE_WHILE.into()
        } else {
            minutes_at_least(lifetime + tracked, at_least)
        }
    }

    /// The same for one platform: `m` is its lifetime plus tracked minutes.
    pub fn total_one(t: &ReportTotal, m: i32) -> String {
        if m == 0 && t.lifetime_at_least {
            LITTLE_WHILE.into()
        } else {
            minutes_at_least(m, t.lifetime_at_least)
        }
    }

    /// The lifetime ("before tracking") part alone.
    pub fn lifetime(totals: &[ReportTotal]) -> String {
        let m: i32 = totals.iter().map(|t| t.lifetime_minutes.unwrap_or(0)).sum();
        let at_least = totals.iter().any(|t| t.lifetime_at_least);
        if m == 0 && at_least {
            LITTLE_WHILE.into()
        } else {
            minutes_at_least(m, at_least)
        }
    }

    /// Whose achievements a list holds: the phone's `android` key holds Google Play Games achievements.
    pub fn ach_source(s: &str) -> String {
        if s == "android" { source("gpg") } else { source(s) }
    }

    pub fn source(s: &str) -> String {
        match s {
            "psn" => "PlayStation",
            "steam" => "Steam",
            "ea" => "EA app",
            "xbox" => "Xbox",
            "nintendo" => "Nintendo",
            "mac" => "Mac agent",
            "tv" => "TV watcher",
            "android" => "Android phone",
            "gpg" => "Google Play Games",
            "derive" => "Derive (rebuild)",
            "art" => "Artwork",
            "sgdb" => "SteamGridDB artwork",
            "igdb" => "IGDB game details",
            "achievements" => "Achievements",
            "manual" => "Manual",
            "goals" => "Goals",
            "import:switch-play-activity" => "Switch Play Activity",
            "import:psn-gdpr" => "Sony data report",
            "import:3ds" => "3DS play history",
            _ => {
                return match s.strip_prefix("import:") {
                    Some(rest) => format!("Import {rest}"),
                    None => s.to_string(),
                };
            }
        }
        .to_string()
    }

    const DOW: [&str; 7] = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
    pub const MON: [&str; 12] = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ];

    /// "Mon 14 Dec".
    pub fn day_label(d: LocalDate) -> String {
        format!(
            "{} {} {}",
            DOW[(day_of_week(d) - 1) as usize],
            d.day,
            MON[d.month as usize - 1]
        )
    }

    /// "14 Dec 2026".
    pub fn date_label(d: LocalDate) -> String {
        format!("{} {} {}", d.day, MON[d.month as usize - 1], d.year)
    }

    /// The local hour and minute of `i` in `zone`.
    pub fn hour_minute(i: Instant, zone: &Zone) -> (i64, i64) {
        let local = i.second + i64::from(zone.offset_seconds(i.second));
        let s = local.rem_euclid(86_400);
        (s / 3600, s / 60 % 60)
    }

    /// "Tue 15 Dec 18:41" in `zone`.
    pub fn date_time(i: Instant, zone: &Zone) -> String {
        format!("{} {}", day_label(i.date(zone)), clock(i, zone))
    }

    /// How long ago `then` was at `now`, for "Updated …" (elapsed time, not calendar days).
    pub fn ago(then: Instant, now: Instant) -> String {
        let s = now.second - then.second;
        let (m, h) = (s / 60, s / 3600);
        let d = h / 24;
        if s < 60 {
            "just now".into()
        } else if m < 60 {
            if m == 1 {
                "1 minute ago".into()
            } else {
                format!("{m} minutes ago")
            }
        } else if h < 24 {
            if h == 1 {
                "1 hour ago".into()
            } else {
                format!("{h} hours ago")
            }
        } else if d == 1 {
            "yesterday".into()
        } else {
            format!("{d} days ago")
        }
    }

    pub fn clock(i: Instant, zone: &Zone) -> String {
        let (h, m) = hour_minute(i, zone);
        format!("{h:02}:{m:02}")
    }

    pub fn parse_date(s: &str) -> Option<LocalDate> {
        LocalDate::parse(s)
    }
}

/// `Fixes`: what to do about a failed run, shown next to the error.
pub mod fixes {
    use crate::sources::ea;

    /// `^([a-z]+\.[a-z0-9]+) not set`: the setting's key.
    fn not_set(e: &str) -> Option<&str> {
        let b = e.as_bytes();
        let letters = b.iter().take_while(|c| c.is_ascii_lowercase()).count();
        if letters == 0 || b.get(letters) != Some(&b'.') {
            return None;
        }
        let rest = &b[letters + 1..];
        // Greedy [a-z0-9]+ then " not set": backtracking can't help, since the class excludes the space.
        let tail = rest
            .iter()
            .take_while(|c| c.is_ascii_lowercase() || c.is_ascii_digit())
            .count();
        (tail > 0 && rest[tail..].starts_with(b" not set")).then(|| &e[..letters + 1 + tail])
    }

    fn http_5xx(e: &str) -> bool {
        e.match_indices("HTTP 5").any(|(i, _)| {
            let d = &e.as_bytes()[i + 6..];
            d.len() >= 2 && d[0].is_ascii_digit() && d[1].is_ascii_digit()
        })
    }

    pub fn for_error(source: &str, error: Option<&str>) -> Option<String> {
        let e = error?;
        let http_401_403 = |prefix: &str| e.contains(&format!("{prefix}401")) || e.contains(&format!("{prefix}403"));
        let s = if e == "PSN needs a new NPSSO" {
            "Sign in at playstation.com, get a new NPSSO, then save it in Settings, Accounts and keys.".to_string()
        } else if e == "Nintendo needs a new sign-in: run tools/auth-nintendo.ts start/finish"
            || e == "nintendo.session not set"
            || (source == "nintendo" && e.contains("HTTP 401"))
        {
            "Choose Start Nintendo sign-in in Settings, Accounts and keys.".into()
        } else if e.starts_with("Nintendo needs a newer Parental Controls app version") {
            "Nintendo changed the required app version. In NintendoSource.kt set APP_VERSION and APP_BUILD to the values in pynintendoparental's const.py (github.com/pantherale0/pynintendoparental), rebuild and install.".into()
        } else if e == ea::LOGIN || e == "ea.session not set" {
            "In the Playd phone app, open Settings and choose Sign in again under Accounts and keys (or run swift tools/auth-ea.swift on the Mac).".into()
        } else if e.starts_with("OpenXBL key rejected") || (source == "xbox" && http_401_403("HTTP ")) {
            "Sign in at xbl.io, create a new API key, then save it in Settings, Accounts and keys.".into()
        } else if e == "steamgriddb key rejected" {
            "Get a new key at steamgriddb.com/profile/preferences/api, then save it in Settings, Accounts and keys. Until then the platforms' images are used.".into()
        } else if let Some(key) = not_set(e) {
            format!("Save it in Settings, Accounts and keys ({key}).")
        } else if e.starts_with("steam id not set") {
            "Enter your SteamID64 in Settings, Accounts and keys.".into()
        } else if e.contains("game details private") {
            "Set the Steam profile's Game details to Public, then wait for the next run.".into()
        } else if source == "steam" && http_401_403("steam HTTP ") {
            "Steam rejected the key. Check it is current (steamcommunity.com/dev/apikey), then save it in Settings, Accounts and keys.".into()
        } else if e.contains("rate limited") || e.contains("network error") || e == "timed out" || http_5xx(e) {
            "Probably temporary; it retries on the next hourly run.".into()
        } else {
            return None;
        };
        Some(s)
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn not_set_reads_the_key() {
            assert_eq!(not_set("psn.npsso not set"), Some("psn.npsso"));
            assert_eq!(not_set("steam.apikey not set (x)"), Some("steam.apikey"));
            assert_eq!(not_set("Steam.apikey not set"), None);
            assert_eq!(not_set("psn. not set"), None);
            assert!(http_5xx("xbox HTTP 503"));
            assert!(!http_5xx("HTTP 5x"));
        }
    }
}
