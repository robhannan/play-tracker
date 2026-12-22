//! `Story.kt`: story completion, stage 1. Which achievement means "finished the story", from the fetched items of a game's
//! keys and IGDB's modes and time to beat; an unclear game is unknown, never a guess. The rules in prose are "Story
//! completion (stage 1)" in docs/PLAN.md section 8.
//!
//! The patterns are Kotlin's (`java.util.regex`) run by [`super::jregex`], which gives JDK 17's meanings.

use super::dlc::earliest;
use super::items::AchItem;
use super::jregex::{self, Regex};
use super::story_override::{AchRef, StoryAction, StoryOverride};
use super::{eq_ignore_case, kt_len};
use crate::igdb::meta;
use crate::text::{cmp_utf16, kt_trim, lowercase};
use std::cmp::Ordering;
use std::collections::BTreeSet;
use std::sync::LazyLock;

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Confidence {
    High,
    Medium,
    Low,
}

impl Confidence {
    pub fn wire(self) -> &'static str {
        match self {
            Confidence::High => "high",
            Confidence::Medium => "medium",
            Confidence::Low => "low",
        }
    }

    pub fn lower(self) -> Confidence {
        if self == Confidence::High {
            Confidence::Medium
        } else {
            Confidence::Low
        }
    }

    /// The weaker of the two.
    pub fn at_most(self, o: Confidence) -> Confidence {
        self.max(o)
    }
}

/// The achievement chosen as "finished the story".
#[derive(Clone, Debug, PartialEq)]
pub struct StoryRef {
    pub source: String,
    pub source_game_id: String,
    pub ach_id: String,
    pub name: Option<String>,
}

/// One candidate and how strongly it reads as the end: tier 3 names the story or campaign, 2 the game, the credits, the
/// final chapter or boss, 1 the highest numbered chapter.
#[derive(Clone, Debug, PartialEq)]
pub struct StoryCandidate {
    pub item: AchItem,
    pub tier: i32,
    pub reasons: Vec<String>,
}

/// One achievement of an ending group with its own earned state.
#[derive(Clone, Debug, PartialEq)]
pub struct StoryMember {
    pub story_ref: StoryRef,
    pub earned: bool,
    pub earned_at: Option<String>,
    pub campaign: Option<String>,
    pub missing: bool,
}

/// `StoryOutcome.Story`: `story_ref` is `None` for collections and manual completions without an achievement.
#[derive(Clone, Debug, PartialEq)]
pub struct Found {
    pub story_ref: Option<StoryRef>,
    pub earned: bool,
    pub earned_at: Option<String>,
    pub confidence: Confidence,
    pub why: String,
    pub manual: bool,
    pub candidates: Vec<StoryCandidate>,
    /// The ending group: finished when any member is earned (all of them for `all_of`).
    pub members: Vec<StoryMember>,
    pub all_of: bool,
}

impl Found {
    fn new(
        story_ref: Option<StoryRef>,
        earned: bool,
        earned_at: Option<String>,
        confidence: Confidence,
        why: impl Into<String>,
        manual: bool,
    ) -> Found {
        Found {
            story_ref,
            earned,
            earned_at,
            confidence,
            why: why.into(),
            manual,
            candidates: Vec::new(),
            members: Vec::new(),
            all_of: false,
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub enum StoryOutcome {
    Story(Box<Found>),
    NoStory {
        why: String,
        manual: bool,
    },
    Unknown {
        why: String,
        candidates: Vec<StoryCandidate>,
    },
}

impl StoryOutcome {
    fn unknown(why: impl Into<String>) -> StoryOutcome {
        StoryOutcome::Unknown {
            why: why.into(),
            candidates: Vec::new(),
        }
    }
}

/// What IGDB says about the game; `has_details` false when the game has no IGDB match.
#[derive(Clone, Debug, PartialEq)]
pub struct StoryIgdb {
    pub modes: Vec<String>,
    pub genres: Vec<String>,
    pub ttb_normally: Option<i32>,
    pub has_details: bool,
}

impl StoryIgdb {
    /// `StoryIgdb.from`: the stored `igdb_meta` JSON; `None` when it has no game.
    pub fn from_json(json: Option<&str>) -> Option<StoryIgdb> {
        let i = meta::parse(json)?;
        Some(StoryIgdb {
            modes: i.modes,
            genres: i.genres,
            ttb_normally: i.ttb.and_then(|t| t.normally),
            has_details: true,
        })
    }
}

/// A game for the classifier: the items of all its keys, IGDB's view, the latest decision, and the endings picked by hand
/// on the game's other keys.
#[derive(Clone, Debug, Default)]
pub struct StoryGame {
    pub name: String,
    pub items: Vec<AchItem>,
    pub igdb: Option<StoryIgdb>,
    pub decision: Option<StoryOverride>,
    pub other_picks: Vec<AchRef>,
}

/// A group larger than this is not a set of endings (a roguelike's ten) and stays unknown.
pub const MAX_GROUP: usize = 6;

// ---- text rules ----

macro_rules! re {
    ($name:ident, $p:expr) => {
        static $name: LazyLock<Regex> = LazyLock::new(|| Regex::new(&$p));
    };
}

re!(
    DLC,
    r"\b(dlc|expansion|add-?on|season pass|downloadable|new campaign pack)\b"
);
re!(
    EARLY,
    concat!(
        r"\b(tutorial|prologue|training|introduction|intro|first (chapter|act|mission|level|episode)|(chapter|act|episode|mission)\s*(1|01|one|i)\b|",
        r"side[- ](story|quest|mission|content)|bonus (story|chapter|mission)|mini-?game|epilogue)"
    )
);
re!(
    NOT_END,
    r"\borigin stor(y|ies)\b|\bsecrets?\b|\bplaylists?\b|\bskulls?\b|\b(a|an|one|another)\s+(?:[a-z'-]+\s+){0,2}(story|campaign)\b"
);
re!(
    ALL_UNITS,
    r"\b(complete|completed|finish|finished|beat|clear|cleared)\s+all\s+(the\s+)?(main\s+|story\s+)?(chapters|acts|episodes)\b(?!\s+(on|in|with|without|at|under|of\s+(the\s+)?(dlc|expansion)))\s*\.?$"
);
re!(
    INNER,
    r"\b(chapter|act|part|mission|level|scene)\s+\S+\s+(of|in)\s+(the\s+)?(episode|act|part|season)\b"
);
re!(EXPLICIT_STORY_UNIT, r"\bstory\s+(mission|chapter|act|episode)\s");
re!(ALL_WORDS, r"\b(all|every|each|both|100\s?%|completionist)\b");
re!(
    ANY_DIFFICULTY,
    r"\b(any|all|every) (difficulty|difficulties|setting|level)\b"
);
re!(
    ANY_UNIT,
    r"\bany\b[a-z' -]{0,20}?\b(level|mission|chapter|stage|act|episode|quest|map)s?\b"
);
re!(META_ACH, r"\b(achievements?|trophies|trophy|platinum|gamerscore)\b");
re!(
    COUNTED,
    concat!(
        r"\b(complete|completed|finish|finished|beat|win|kill|killed|destroy|collect|earn|reach|score|play|get|use|defeat|capture)\s+(at least\s+|over\s+)?\d|",
        r"\boutnumbered\b|\b\d+-to-\d+\b|\bplay (a|an|one)\s+(complete|full|whole)\b|\bat least\b(?!\s+(easy|normal|medium|hard|heroic|veteran|nightmare|legendary|insanity|insane)\b)|\bat most\b|\bfewer than\b|\bless than\b|\bmore than\b|\bdifferent\b|\ba total of\b|",
        r"\b\d+\s+(kills?|killing|sprees?|deaths?|times|matches|games|maps|missions|levels|enemies|players|rounds|minutes|hours|days|stars|points)\b|",
        r"\b(missions|levels|chapters|stages|quests|maps|matches|rounds|games)\b|\b(multiplayer|multi-player|online|ranked|versus|pvp|deathmatch|lobby|match)\b"
    )
);
const LEVELS: &str = concat!(
    "easy|normal|casual|medium|hard|harder|hardest|veteran|legendary|heroic|insane|insanity|nightmare|expert|master|brutal|extreme|impossible|survivor|merciless|torment|",
    "apocalypse|ultimate|mythic|hardcore|tactician|honou?r|ironman|iron man|permadeath|crushing|grounded|realistic|deity|immortal|suicidal|ruthless|lunatic"
);
re!(
    DIFF_CONTEXT,
    format!(
        r#"\b(on|in|at|under)\s+(the\s+)?({LEVELS})\b|\b({LEVELS})\s+(difficulty|mode|setting|level)\b|\(({LEVELS})\)|["“]({LEVELS})["”]"#
    )
);
re!(
    DIFF_BARE,
    r"\b(hardest|nightmare|insane|insanity|legendary|veteran|merciless|impossible|apocalypse|hardcore|tactician|permadeath|iron ?man|1999 mode|survivor mode|honou?r mode|new game\s?(\+|plus)|ng\+)"
);
re!(
    CHALLENGE,
    concat!(
        r"\bwithout\b(?!\s+(changing|lowering|reducing)\b)|\bno[- ]deaths?\b|deathless|never die|speed ?run|",
        r"\bin (under|less than|fewer than|within)\b|\bwithin \d+|\bin \d+ (minutes|hours)|no damage|flawless|pacifist|one life|challenge mode|\bexactly\b|\bbullets?\b|\bfiring\b|",
        r"\bsitting\b|\bdeaths?\b|\bdying\b|\bwhile (using|in|playing|having|wearing|being|with|only)\b|\bonly (using|with)\b"
    )
);
re!(
    HARD_ONLY,
    r"\b(hard|harder|hardest|veteran|legendary|heroic|insane|insanity|nightmare|expert|brutal|extreme|impossible|merciless|apocalypse|mythic|hardcore|tactician|deity|crushing)\b"
);
re!(LOW_RUNG, r"\b(easy|normal|casual|medium|any)\b");
re!(
    VARIANT_RE,
    r"\b(with|as|using|playing as|in co-?op|solo|co-?op|cooperative)\b"
);
re!(VICTORY, r"\b(win|won|victory|conquer|conquest|dominat\w*)\b");

const VERB: &str = "complete|completed|finish|finished|beat|beaten|clear|cleared|conclude|conquer|win";
/// Up to four plain words between the verb and the noun; no action verbs.
const FILL: &str = r"(?:(?!kill|destroy|collect|find|capture|steal|earn|defeat)[a-z'™-]+\s+){0,4}?";

static T3: LazyLock<Vec<Regex>> = LazyLock::new(|| {
    vec![
        Regex::new(&format!(
            r"\b({VERB})\s+{FILL}(story|campaign|storyline|story\s?mode|main quest|main storyline)\b(?!\s+(missions?|chapters?|battles?|maps?|levels?|stages?|quests?|acts?|episodes?|parts?|objectives?|scenarios?|skirmish\w*))"
        )),
        Regex::new(r"\b(story|campaign|storyline)\s+(complete|completed|finished|cleared)\b"),
        Regex::new(r"(?<!\bat the\s)(?<!\bat the very\s)\bend of the (story|campaign|storyline)\b"),
    ]
});
static T2: LazyLock<Vec<Regex>> = LazyLock::new(|| {
    vec![
        Regex::new(&format!(
            r"\b({VERB})\s+(the\s+)?(whole\s+|entire\s+|full\s+|main\s+)?game\b(?!\s+(records?|sections?|logs?|books?|journals?|collections?|catalog(ue)?s?|encyclopedia|gallery|boards?|rooms?|centers?|centres?)\b)"
        )),
        Regex::new(r"(?<!\bat the\s)\bend of the game\b|\b(reach|reached|see|saw)\s+the\s+(very\s+)?end\b(?!\s*[-\w])"),
        Regex::new(r"\b(roll|see|watch|view|reach|sit through)\s+(the\s+)?(end\s+)?credits\b|\bcredits\s+roll\b"),
        Regex::new(&format!(
            r"\b({VERB})\s+{FILL}(final|last)\s+(chapter|mission|level|act|episode|stage)\b"
        )),
        Regex::new(&format!(
            r"\b(defeat|beat|kill|destroy|vanquish|slay|conquer)\s+{FILL}(final|last)\s+(boss|opponent|villain)\b"
        )),
        ALL_UNITS.clone(),
    ]
});
const T2_REASONS: [&str; 6] = [
    "finishes the game",
    "the end of the game",
    "the credits",
    "the final chapter or mission",
    "the final boss",
    "every chapter",
];
re!(
    NUMBERED,
    r"\b(chapter|act|episode|mission|sequence)\s+(\d{1,3}|[ivxl]{1,5}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)\b"
);
re!(
    SIDE_TRACK,
    r"present[- ]day|\bside\b|optional|bonus|extra|co-?op|multiplayer|online|survival|challenge|special|training|contract"
);
const WORD_NUMBERS: [&str; 20] = [
    "one",
    "two",
    "three",
    "four",
    "five",
    "six",
    "seven",
    "eight",
    "nine",
    "ten",
    "eleven",
    "twelve",
    "thirteen",
    "fourteen",
    "fifteen",
    "sixteen",
    "seventeen",
    "eighteen",
    "nineteen",
    "twenty",
];
const NO_STORY_MODES: [&str; 3] = ["multiplayer", "massively multiplayer online (mmo)", "battle royale"];
const STORY_FRIENDLY_MODES: [&str; 3] = ["single player", "co-operative", "split screen"];
const NO_STORY_GENRES: [&str; 4] = ["sport", "card & board game", "music", "quiz/trivia"];
re!(MARKS, "[™®©]");
re!(BRACKETED, r"\([^)]*\)");
re!(NON_WORD, r"[^\p{L}\p{N}]+");

fn quote_fix(s: &str) -> String {
    lowercase(s).replace('’', "'")
}

fn text(i: &AchItem) -> String {
    quote_fix(&format!("{}. {}", i.name, i.description.as_deref().unwrap_or("")))
}

fn roman(s: &str) -> Option<i32> {
    if s.is_empty() || !s.chars().all(|c| "ivxl".contains(c)) {
        return None;
    }
    let v = |c: char| match c {
        'i' => 1,
        'v' => 5,
        'x' => 10,
        _ => 50,
    };
    let cs: Vec<char> = s.chars().collect();
    let mut total = 0;
    for k in 0..cs.len() {
        let a = v(cs[k]);
        let b = cs.get(k + 1).map_or(0, |c| v(*c));
        total += if a < b { -a } else { a };
    }
    (1..=60).contains(&total).then_some(total)
}

fn number_of(s: &str) -> Option<i32> {
    super::to_int(s)
        .or_else(|| WORD_NUMBERS.iter().position(|w| *w == s).map(|p| p as i32 + 1))
        .or_else(|| roman(s))
}

/// `Story.isAdditional`: the manual ending picker shares the classifier's DLC exclusion; an extra group can still be picked.
pub fn is_additional(group: Option<&str>, name: &str, description: Option<&str>) -> bool {
    group.is_some() || DLC.is_match(&lowercase(&format!("{name}. {}", description.unwrap_or(""))))
}

fn is_dlc(i: &AchItem) -> bool {
    is_additional(i.group.as_deref(), &i.name, i.description.as_deref())
}

fn diff_specific(t: &str) -> bool {
    DIFF_BARE.is_match(t) || DIFF_CONTEXT.is_match(t) || (t.contains("difficulty") && !ANY_DIFFICULTY.is_match(t))
}

fn challenge(t: &str) -> bool {
    CHALLENGE.is_match(t)
}

fn constrained(t: &str) -> bool {
    diff_specific(t) || challenge(t)
}

fn tier_of(t: &str) -> (i32, &'static str) {
    if T3.iter().any(|r| r.is_match(t)) {
        return (3, "names the story or campaign");
    }
    match T2.iter().position(|r| r.is_match(t)) {
        Some(k) => (2, T2_REASONS[k]),
        None => (0, ""),
    }
}

// ---- candidates of one source key ----

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CandKind {
    Plain,
    Variant,
    Diff,
    Challenge,
}

#[derive(Clone, Debug)]
struct Cand<'a> {
    item: &'a AchItem,
    tier: i32,
    reason: &'static str,
    kind: CandKind,
}

struct KeyResult {
    story: Option<Found>,
    all: Vec<StoryCandidate>,
    note: String,
    victory: bool,
}

/// Lower case, no trademark signs or bracketed suffix, punctuation as spaces.
fn norm(s: &str) -> String {
    let a = MARKS.replace_all(&lowercase(s), "");
    let b = BRACKETED.replace_all(&a, " ");
    kt_trim(&NON_WORD.replace_all(&b, " ")).to_string()
}

/// "Complete Alan Wake 2": the description is just "finish <the game's own name>".
fn finishes_by_name(desc: &str, game_name: Option<&str>) -> bool {
    let Some(full) = game_name.map(norm) else { return false };
    let n = full.strip_prefix("the ").unwrap_or(&full);
    if kt_len(n) < 3 {
        return false;
    }
    let the = if full.starts_with("the ") { r"(the\s+)?" } else { "" };
    let d = norm(desc);
    Regex::new(&format!(
        r"^(complete|completed|finish|finished|beat|beaten|clear|cleared)\s+(the\s+game\s+)?{the}{}(\s+(on|in|at)\s+(any|[a-z]+)\s+(difficulty|mode|setting)(\s+level)?)?$",
        jregex::escape(n)
    ))
    .matches(&d)
}

fn phrase_candidates<'a>(items: &'a [&'a AchItem], game_name: Option<&str>) -> Vec<Cand<'a>> {
    let mut out = Vec::new();
    for &i in items {
        let t = text(i);
        if is_dlc(i) || EARLY.is_match(&t) || NOT_END.is_match(&t) {
            continue;
        }
        let no_any_diff = ANY_DIFFICULTY.replace_all(&t, " ");
        let desc0 = kt_trim(&quote_fix(i.description.as_deref().unwrap_or(""))).to_string();
        let all_units = ALL_UNITS.is_match(&desc0) || ALL_UNITS.is_match(kt_trim(&lowercase(&i.name)));
        if !all_units
            && (ALL_WORDS.is_match(&no_any_diff)
                || ANY_UNIT.is_match(&no_any_diff)
                || META_ACH.is_match(&t)
                || COUNTED.is_match(&no_any_diff))
        {
            continue;
        }
        if all_units && (META_ACH.is_match(&t) || ANY_UNIT.is_match(&no_any_diff)) {
            continue;
        }
        let (tier, why) = if finishes_by_name(i.description.as_deref().unwrap_or(""), game_name) {
            (2, "finishes the game (by its name)")
        } else {
            tier_of(&t)
        };
        if tier == 0 {
            continue;
        }
        let desc = quote_fix(i.description.as_deref().unwrap_or(""));
        let src = if tier_of(&desc).0 > 0 { desc } else { lowercase(&i.name) };
        let kind = if challenge(&t) {
            CandKind::Challenge
        } else if diff_specific(&t) {
            CandKind::Diff
        } else if VARIANT_RE.is_match(&src) {
            CandKind::Variant
        } else {
            CandKind::Plain
        };
        out.push(Cand {
            item: i,
            tier,
            reason: why,
            kind,
        });
    }
    out
}

fn first_rarity(items: &[&AchItem]) -> Option<f64> {
    items
        .iter()
        .filter(|i| {
            let t = text(i);
            EARLY.is_match(&t) && !is_dlc(i) && tier_of(&t).0 == 0
        })
        .filter_map(|i| i.rarity)
        .fold(None, |m: Option<f64>, r| Some(m.map_or(r, |m| m.max(r))))
}

fn hardest_rarity(items: &[&AchItem]) -> Option<f64> {
    items
        .iter()
        .filter(|i| {
            let t = text(i);
            HARD_ONLY.is_match(&t) && diff_specific(&t) && tier_of(&t).0 > 0
        })
        .filter_map(|i| i.rarity)
        .fold(None, |m: Option<f64>, r| Some(m.map_or(r, |m| m.min(r))))
}

/// The rarity contradicts: the story commoner than the first chapter, or rarer than the hardest difficulty's.
fn insane(r: Option<f64>, first: Option<f64>, hardest: Option<f64>) -> bool {
    r.is_some_and(|r| first.is_some_and(|f| r > f + 0.5) || hardest.is_some_and(|h| r < h - 0.5))
}

fn cand(c: &Cand) -> StoryCandidate {
    let mut reasons = vec![c.reason.to_string()];
    match c.kind {
        CandKind::Diff => reasons.push("difficulty-specific".into()),
        CandKind::Challenge => reasons.push("a challenge variant".into()),
        CandKind::Variant => reasons.push("a variant (with/as/co-op)".into()),
        CandKind::Plain => {}
    }
    StoryCandidate {
        item: c.item.clone(),
        tier: c.tier,
        reasons,
    }
}

fn story_ref(i: &AchItem) -> StoryRef {
    StoryRef {
        source: i.source.clone(),
        source_game_id: i.source_game_id.clone(),
        ach_id: i.ach_id.clone(),
        name: Some(i.name.clone()),
    }
}

fn by_date(a: &AchItem, b: &AchItem) -> Ordering {
    cmp_utf16(
        a.earned_at.as_deref().unwrap_or("9999"),
        b.earned_at.as_deref().unwrap_or("9999"),
    )
}

/// `minByOrNull`: the first of the least.
fn first_min_by<T: Copy>(v: impl IntoIterator<Item = T>, cmp: impl Fn(T, T) -> Ordering) -> Option<T> {
    v.into_iter().fold(None, |best, x| match best {
        Some(b) if cmp(x, b) != Ordering::Less => Some(b),
        _ => Some(x),
    })
}

/// `maxByOrNull`: the first of the greatest.
fn first_max_by<T: Copy>(v: impl IntoIterator<Item = T>, cmp: impl Fn(T, T) -> Ordering) -> Option<T> {
    v.into_iter().fold(None, |best, x| match best {
        Some(b) if cmp(x, b) != Ordering::Greater => Some(b),
        _ => Some(x),
    })
}

fn min_str<'a>(v: impl Iterator<Item = &'a str>) -> Option<String> {
    v.min_by(|a, b| cmp_utf16(a, b)).map(str::to_string)
}

fn max_str<'a>(v: impl Iterator<Item = &'a str>) -> Option<String> {
    v.max_by(|a, b| cmp_utf16(a, b)).map(str::to_string)
}

/// An ending group: `core` carries the confidence; the variant, difficulty and challenge forms in `all` join as implied
/// members. Over [`MAX_GROUP`] the implied ones go; still over, unknown.
fn group(core: &[&Cand], all: &[Cand], conf: Confidence, why: String, cands: Vec<StoryCandidate>) -> KeyResult {
    let in_core = |c: &Cand| core.iter().any(|k| std::ptr::eq(*k, c));
    let mut members: Vec<&Cand> = Vec::new();
    for c in core
        .iter()
        .copied()
        .chain(all.iter().filter(|c| c.kind != CandKind::Plain && !in_core(c)))
    {
        if !members.iter().any(|m| m.item.ach_id == c.item.ach_id) {
            members.push(c);
        }
    }
    if members.len() > MAX_GROUP {
        members = core.to_vec();
    }
    if members.len() > MAX_GROUP {
        return KeyResult {
            story: None,
            all: cands,
            note: format!("{} equally strong candidates (too many to be endings)", members.len()),
            victory: false,
        };
    }
    let earned: Vec<&Cand> = members.iter().copied().filter(|c| c.item.earned).collect();
    let earned_core: Vec<&Cand> = earned.iter().copied().filter(|c| in_core(c)).collect();
    let pool = if earned_core.is_empty() { &earned } else { &earned_core };
    let rep = first_min_by(pool.iter().copied(), |a, b| by_date(a.item, b.item)).unwrap_or(core[0]);
    let at = min_str(earned.iter().filter_map(|c| c.item.earned_at.as_deref()));
    let ms = members
        .iter()
        .map(|c| StoryMember {
            story_ref: story_ref(c.item),
            earned: c.item.earned,
            earned_at: if c.item.earned { c.item.earned_at.clone() } else { None },
            campaign: None,
            missing: false,
        })
        .collect();
    let victory = core.iter().all(|c| c.tier < 3 && VICTORY.is_match(&text(c.item)));
    let any = !earned.is_empty();
    let found = Found {
        candidates: cands.clone(),
        members: ms,
        ..Found::new(
            Some(story_ref(rep.item)),
            any,
            if any { at } else { None },
            conf,
            why,
            false,
        )
    };
    KeyResult {
        story: Some(found),
        all: cands,
        note: String::new(),
        victory,
    }
}

fn analyse_key(items: &[&AchItem], game_name: Option<&str>) -> KeyResult {
    let first = first_rarity(items);
    let hardest = hardest_rarity(items);
    let cs = phrase_candidates(items, game_name);
    let numbered = numbered_chapter(items);
    let mut all_cands: Vec<StoryCandidate> = cs.iter().map(cand).collect();
    if let Some(n) = &numbered {
        all_cands.push(StoryCandidate {
            item: n.item.clone(),
            tier: 1,
            reasons: vec![n.reason.clone()],
        });
    }
    all_cands.sort_by_key(|c| std::cmp::Reverse(c.tier));
    let bad = |c: &Cand| insane(c.item.rarity, first, hardest);
    let plain: Vec<&Cand> = cs.iter().filter(|c| c.kind == CandKind::Plain).collect();
    if !plain.is_empty() {
        let mut tiers: Vec<i32> = Vec::new();
        for c in &plain {
            if !tiers.contains(&c.tier) {
                tiers.push(c.tier);
            }
        }
        tiers.sort_by(|a, b| b.cmp(a));
        let top = tiers
            .iter()
            .copied()
            .find(|t| plain.iter().filter(|c| c.tier == *t).count() <= MAX_GROUP)
            .unwrap_or(tiers[0]);
        let mut pool: Vec<&Cand> = plain.iter().copied().filter(|c| c.tier == top).collect();
        let mut conf;
        let mut why: String;
        if pool.len() == 1 {
            conf = if top == 3 { Confidence::High } else { Confidence::Medium };
            why = pool[0].reason.to_string();
            if bad(pool[0]) {
                conf = conf.lower();
                why += "; rarity looks wrong for a story end";
            }
        } else {
            let known = pool.iter().all(|c| c.item.rarity.is_some());
            let sane: Vec<&Cand> = if known {
                pool.iter().copied().filter(|c| !bad(c)).collect()
            } else {
                Vec::new()
            };
            if known && !sane.is_empty() && sane.len() < pool.len() {
                why = format!(
                    "only {} whose rarity fits",
                    if sane.len() == 1 {
                        "the candidate"
                    } else {
                        "the candidates"
                    }
                );
                pool = sane.clone();
            } else {
                why = format!(
                    "{} equally strong candidates: any of them finishes the story",
                    pool.len()
                );
            }
            conf = if pool.len() <= 3 {
                Confidence::Medium
            } else {
                Confidence::Low
            };
            if known && sane.is_empty() {
                conf = Confidence::Low;
                why += "; rarity looks wrong for every one";
            }
        }
        return group(&pool, &cs, conf, why, all_cands);
    }
    let variants: Vec<&Cand> = cs.iter().filter(|c| c.kind == CandKind::Variant).collect();
    if variants.len() >= 2 {
        let top = variants.iter().map(|c| c.tier).max().unwrap_or(0);
        let at_top: Vec<&Cand> = variants.iter().copied().filter(|c| c.tier == top).collect();
        let pool = if at_top.len() >= 2 { at_top } else { variants };
        let why = format!(
            "{} variants of the same completion (with/as/co-op): any of them finishes the game",
            pool.len()
        );
        return group(&pool, &cs, Confidence::Medium, why, all_cands);
    }
    if let Some(n) = numbered {
        let mut conf = Confidence::Medium;
        let mut why = n.reason;
        if n.gappy {
            conf = Confidence::Low;
            why += "; the numbering has gaps";
        }
        if insane(n.item.rarity, first, hardest) {
            conf = conf.lower();
            why += "; rarity looks wrong for a story end";
        }
        let i = n.item;
        let found = Found {
            candidates: all_cands.clone(),
            ..Found::new(
                Some(story_ref(i)),
                i.earned,
                if i.earned { i.earned_at.clone() } else { None },
                conf,
                why,
                false,
            )
        };
        return KeyResult {
            story: Some(found),
            all: all_cands,
            note: String::new(),
            victory: false,
        };
    }
    let diffs: Vec<&Cand> = cs.iter().filter(|c| c.kind == CandKind::Diff).collect();
    if !diffs.is_empty() {
        let top = diffs.iter().map(|c| c.tier).max().unwrap_or(0);
        let pool: Vec<&Cand> = diffs.into_iter().filter(|c| c.tier == top).collect();
        let ladder = pool.len() >= 2 && pool.iter().any(|c| LOW_RUNG.is_match(&text(c.item)));
        let conf = if ladder { Confidence::Medium } else { Confidence::Low };
        let why = if ladder {
            format!("a difficulty ladder ({}) including a low rung", pool.len())
        } else {
            "only difficulty-specific achievements exist".into()
        };
        return group(&pool, &cs, conf, why, all_cands);
    }
    if !cs.is_empty() {
        let what = if cs.iter().all(|c| c.kind == CandKind::Challenge) {
            "only challenge variants (no deaths, one bullet, without buying...) read as the end"
        } else {
            "only a single variant (with/as/co-op) reads as the end"
        };
        return KeyResult {
            story: None,
            all: all_cands,
            note: what.into(),
            victory: false,
        };
    }
    KeyResult {
        story: None,
        all: all_cands,
        note: "no achievement reads as the story's end".into(),
        victory: false,
    }
}

struct Numbered<'a> {
    item: &'a AchItem,
    reason: String,
    gappy: bool,
}

/// The highest of a clear sequence of numbered chapters: at least 3 consecutive numbers, max >= 3, at most 20% missing, no
/// side track.
fn numbered_chapter<'a>(items: &[&'a AchItem]) -> Option<Numbered<'a>> {
    struct N<'a> {
        item: &'a AchItem,
        noun: String,
        n: i32,
        in_name: bool,
    }
    let mut ns: Vec<N> = Vec::new();
    for &i in items {
        if is_dlc(i) {
            continue;
        }
        let t = text(i);
        if constrained(&t) || ALL_WORDS.is_match(&t) || SIDE_TRACK.is_match(&t) || INNER.is_match(&t) {
            continue;
        }
        let in_name = NUMBERED.find(&lowercase(&i.name));
        let Some(m) = in_name.clone().or_else(|| NUMBERED.find(&t)) else {
            continue;
        };
        let Some(n) = number_of(m.group(2)) else { continue };
        if n > 40 {
            continue;
        }
        ns.push(N {
            item: i,
            noun: m.group(1).to_string(),
            n,
            in_name: in_name.is_some(),
        });
    }
    // groupBy noun (first-seen order), the group with the most distinct numbers (the first of equals)
    let mut groups: Vec<(String, Vec<&N>)> = Vec::new();
    for x in &ns {
        match groups.iter_mut().find(|(k, _)| *k == x.noun) {
            Some(g) => g.1.push(x),
            None => groups.push((x.noun.clone(), vec![x])),
        }
    }
    let distinct = |g: &Vec<&N>| g.iter().map(|x| x.n).collect::<BTreeSet<i32>>().len();
    let best = first_max_by(groups.iter().map(|(_, g)| g), |a, b| distinct(a).cmp(&distinct(b)))?;
    let nums: BTreeSet<i32> = best.iter().map(|x| x.n).collect();
    let max = *nums.iter().next_back()?;
    let explicit = nums.len() >= 4 && best.iter().all(|x| EXPLICIT_STORY_UNIT.is_match(&text(x.item)));
    let top: Vec<&N> = best.iter().copied().filter(|x| x.n == max).collect();
    if explicit {
        let pick = first_min_by(top.iter().copied().filter(|x| x.item.earned), |a, b| {
            by_date(a.item, b.item)
        })
        .unwrap_or(top[0]);
        return Some(Numbered {
            item: pick.item,
            reason: format!(
                "the highest of {} explicitly numbered story {}s ({} {max})",
                nums.len(),
                pick.noun,
                pick.noun
            ),
            gappy: false,
        });
    }
    if nums.len() < 3 || max < 3 || *nums.iter().next()? > 2 {
        return None;
    }
    if (nums.len() as f64) < 0.8 * f64::from(max) {
        return None;
    }
    let (mut run, mut longest) = (0, 0);
    for k in 1..=max {
        if nums.contains(&k) {
            run += 1;
            longest = longest.max(run);
        } else {
            run = 0;
        }
    }
    if longest < 3 {
        return None;
    }
    let named: Vec<&N> = top.iter().copied().filter(|x| x.in_name).collect();
    let c = if named.is_empty() { &top } else { &named };
    let pick = if c.iter().any(|x| x.item.earned) {
        first_min_by(c.iter().copied().filter(|x| x.item.earned), |a, b| {
            by_date(a.item, b.item)
        })
        .unwrap_or(c[0])
    } else {
        c[0]
    };
    Some(Numbered {
        item: pick.item,
        reason: format!(
            "the highest of {} numbered {}s ({} {max})",
            nums.len(),
            pick.noun,
            pick.noun
        ),
        gappy: (nums.len() as f64) < 0.9 * f64::from(max),
    })
}

/// `Story.hasCandidate`: the key's items hold a story candidate (whether Steam's rarity list is worth a request).
pub fn has_candidate(items: &[AchItem]) -> bool {
    let refs: Vec<&AchItem> = items.iter().collect();
    !phrase_candidates(&refs, None).is_empty() || numbered_chapter(&refs).is_some()
}

// ---- the game ----

fn multiplayer_only(g: Option<&StoryIgdb>) -> bool {
    let Some(g) = g.filter(|g| !g.modes.is_empty()) else {
        return false;
    };
    let m: Vec<String> = g.modes.iter().map(|s| lowercase(s)).collect();
    !m.iter().any(|x| STORY_FRIENDLY_MODES.contains(&x.as_str()))
        && m.iter().any(|x| NO_STORY_MODES.contains(&x.as_str()))
}

fn order(source: &str) -> i32 {
    match source {
        "steam" => 0,
        "psn" => 1,
        "xbox" => 2,
        "android" => 3,
        _ => 9,
    }
}

fn find<'a>(g: &'a StoryGame, r: &AchRef) -> Option<&'a AchItem> {
    g.items
        .iter()
        .find(|i| i.source == r.source && i.source_game_id == r.source_game_id && i.ach_id == r.ach_id)
}

fn same_name(i: &AchItem) -> String {
    lowercase(kt_trim(&i.name))
}

/// `distinctBy { Triple(source, sourceGameId, achId) }`.
fn distinct_items<'a>(v: impl IntoIterator<Item = &'a AchItem>) -> Vec<&'a AchItem> {
    let mut out: Vec<&AchItem> = Vec::new();
    for i in v {
        if !out
            .iter()
            .any(|o| o.source == i.source && o.source_game_id == i.source_game_id && o.ach_id == i.ach_id)
        {
            out.push(i);
        }
    }
    out
}

fn member(i: &AchItem) -> StoryMember {
    StoryMember {
        story_ref: story_ref(i),
        earned: i.earned,
        earned_at: if i.earned { i.earned_at.clone() } else { None },
        campaign: None,
        missing: false,
    }
}

fn story(f: Found) -> StoryOutcome {
    StoryOutcome::Story(Box::new(f))
}

/// `Story.classify`: the person's latest decision if there is one, else the rules.
pub fn classify(g: &StoryGame) -> StoryOutcome {
    let auto = || classify_auto(g);
    let auto_ref = || match classify_auto(g) {
        StoryOutcome::Story(f) => f.story_ref,
        _ => None,
    };
    let Some(o) = &g.decision else { return auto() };
    match o.action {
        StoryAction::Dlc | StoryAction::Reset | StoryAction::Perfect | StoryAction::ResetPerfect => auto(),
        StoryAction::NoStory => StoryOutcome::NoStory {
            why: "marked as having no story by hand".into(),
            manual: true,
        },
        StoryAction::Finished => story(Found::new(
            auto_ref(),
            true,
            o.date.clone(),
            Confidence::High,
            "marked finished by hand",
            true,
        )),
        StoryAction::NotFinished => story(Found::new(
            auto_ref(),
            false,
            None,
            Confidence::High,
            "marked not finished by hand",
            true,
        )),
        StoryAction::StoryAch => {
            let Some(r) = &o.ach else { return auto() };
            if !o.campaigns.is_empty() {
                let primaries: Vec<&AchRef> = std::iter::once(r).chain(o.also.iter()).collect();
                let members: Vec<StoryMember> = primaries
                    .into_iter()
                    .zip(o.campaigns.iter())
                    .map(|(primary, campaign)| {
                        let available: Vec<&AchItem> = std::iter::once(primary)
                            .chain(campaign.alternate.iter())
                            .filter_map(|r| find(g, r))
                            .collect();
                        let first = earliest(available.iter().copied().filter(|i| i.earned));
                        let evidence = first.or_else(|| available.first().copied());
                        let marker = evidence.map(story_ref).unwrap_or_else(|| StoryRef {
                            source: primary.source.clone(),
                            source_game_id: primary.source_game_id.clone(),
                            ach_id: primary.ach_id.clone(),
                            name: None,
                        });
                        StoryMember {
                            story_ref: marker,
                            earned: first.is_some(),
                            earned_at: if campaign.proof_only {
                                None
                            } else {
                                first.and_then(|f| f.earned_at.clone())
                            },
                            campaign: Some(campaign.name.clone()),
                            missing: evidence.is_none(),
                        }
                    })
                    .collect();
                let done = members.iter().all(|m| m.earned);
                let date = if done && members.iter().all(|m| m.earned_at.is_some()) {
                    max_str(members.iter().filter_map(|m| m.earned_at.as_deref()))
                } else {
                    None
                };
                return story(Found {
                    members,
                    all_of: true,
                    ..Found::new(None, done, date, Confidence::High, "collection", true)
                });
            }
            let Some(i) = find(g, r) else {
                return StoryOutcome::unknown("the achievement chosen by hand is not in the fetched data yet");
            };
            // The same ending picked on another key of a merged game: matched by name, never by id, and only for a plain pick.
            let names: Vec<String> = std::iter::once(i)
                .chain(o.also.iter().filter_map(|r| find(g, r)))
                .map(same_name)
                .collect();
            let editions: Vec<&AchItem> = if o.need_all {
                Vec::new()
            } else {
                g.other_picks
                    .iter()
                    .filter_map(|r| find(g, r))
                    .filter(|e| names.contains(&same_name(e)))
                    .filter(|e| e.source != i.source || e.source_game_id != i.source_game_id)
                    .collect()
            };
            if o.also.is_empty() && editions.is_empty() {
                return story(Found::new(
                    Some(story_ref(i)),
                    i.earned,
                    i.earned_at.clone(),
                    Confidence::High,
                    "chosen by hand",
                    true,
                ));
            }
            if o.also.is_empty() && !o.need_all {
                let all = distinct_items(std::iter::once(i).chain(editions.iter().copied()));
                let earned: Vec<&AchItem> = all.iter().copied().filter(|x| x.earned).collect();
                let rep = earliest(earned.iter().copied()).unwrap_or(i);
                let why = format!("chosen by hand (the same ending on {} merged keys)", all.len());
                let at = min_str(earned.iter().filter_map(|x| x.earned_at.as_deref()));
                return story(Found::new(
                    Some(story_ref(rep)),
                    !earned.is_empty(),
                    at,
                    Confidence::High,
                    why,
                    true,
                ));
            }
            let all = distinct_items(
                std::iter::once(i)
                    .chain(o.also.iter().filter_map(|r| find(g, r)))
                    .chain(editions.iter().copied()),
            );
            let earned: Vec<&AchItem> = all.iter().copied().filter(|x| x.earned).collect();
            let ms: Vec<StoryMember> = all.iter().map(|x| member(x)).collect();
            if o.need_all {
                let n = 1 + o.also.len();
                let done = earned.len() == all.len() && all.len() == n;
                let rep = if done {
                    first_max_by(earned.iter().copied(), |a, b| {
                        cmp_utf16(
                            a.earned_at.as_deref().unwrap_or(""),
                            b.earned_at.as_deref().unwrap_or(""),
                        )
                    })
                    .unwrap_or(i)
                } else {
                    all.iter().copied().find(|x| !x.earned).unwrap_or(i)
                };
                let at = if done && earned.iter().all(|x| x.earned_at.is_some()) {
                    max_str(earned.iter().filter_map(|x| x.earned_at.as_deref()))
                } else {
                    None
                };
                let why = format!("chosen by hand (all of {n}, {} earned)", earned.len());
                return story(Found {
                    members: ms,
                    all_of: true,
                    ..Found::new(Some(story_ref(rep)), done, at, Confidence::High, why, true)
                });
            }
            let rep = earliest(earned.iter().copied()).unwrap_or(i);
            let at = min_str(earned.iter().filter_map(|x| x.earned_at.as_deref()));
            let why = format!("chosen by hand (any of {})", all.len());
            story(Found {
                members: ms,
                ..Found::new(
                    Some(story_ref(rep)),
                    !earned.is_empty(),
                    at,
                    Confidence::High,
                    why,
                    true,
                )
            })
        }
    }
}

/// `Story.classifyAuto`: the rules alone.
pub fn classify_auto(g: &StoryGame) -> StoryOutcome {
    // groupBy (source, id), then sorted by the source's rank and the id
    let mut by_key: Vec<((&str, &str), Vec<&AchItem>)> = Vec::new();
    for i in &g.items {
        let k = (i.source.as_str(), i.source_game_id.as_str());
        match by_key.iter_mut().find(|(x, _)| *x == k) {
            Some(e) => e.1.push(i),
            None => by_key.push((k, vec![i])),
        }
    }
    by_key.sort_by(|((s1, id1), _), ((s2, id2), _)| order(s1).cmp(&order(s2)).then_with(|| cmp_utf16(id1, id2)));
    let results: Vec<KeyResult> = by_key
        .iter()
        .map(|(_, items)| analyse_key(items, Some(&g.name)))
        .collect();
    let genres = g.igdb.as_ref().map(|i| i.genres.as_slice()).unwrap_or(&[]);
    let strategy = genres.iter().any(|gn| {
        let l = lowercase(gn);
        l.contains("strategy") || l.contains("4x")
    });
    let victory_only =
        strategy && results.iter().any(|r| r.story.is_some()) && results.iter().all(|r| r.story.is_none() || r.victory);
    let stories: Vec<&Found> = if victory_only {
        Vec::new()
    } else {
        results.iter().filter_map(|r| r.story.as_ref()).collect()
    };
    let mut cands: Vec<StoryCandidate> = results.iter().flat_map(|r| r.all.iter().cloned()).collect();
    cands.sort_by_key(|c| std::cmp::Reverse(c.tier));
    cands.truncate(3);
    if multiplayer_only(g.igdb.as_ref()) {
        let modes = g.igdb.as_ref().map(|i| i.modes.join(", ")).unwrap_or_default();
        return if stories.is_empty() {
            StoryOutcome::NoStory {
                why: format!("IGDB lists only multiplayer modes ({modes})"),
                manual: false,
            }
        } else {
            let candidates = stories
                .iter()
                .filter_map(|st| {
                    let r = st.story_ref.as_ref()?;
                    let it = g.items.iter().find(|i| i.ach_id == r.ach_id && i.source == r.source)?;
                    Some(StoryCandidate {
                        item: it.clone(),
                        tier: 3,
                        reasons: vec![st.why.clone()],
                    })
                })
                .collect();
            StoryOutcome::Unknown {
                why: "IGDB says multiplayer only but an achievement reads as a story end".into(),
                candidates,
            }
        };
    }
    if !stories.is_empty() {
        let earned: Vec<&Found> = stories.iter().copied().filter(|s| s.earned).collect();
        let pick = if earned.is_empty() {
            first_min_by(stories.iter().copied(), |a, b| a.confidence.cmp(&b.confidence))
        } else {
            first_min_by(earned.iter().copied(), |a, b| {
                cmp_utf16(
                    a.earned_at.as_deref().unwrap_or("9999"),
                    b.earned_at.as_deref().unwrap_or("9999"),
                )
            })
        };
        if let Some(p) = pick {
            return story(p.clone());
        }
    }
    if g.items.is_empty() {
        return StoryOutcome::unknown("no achievement data fetched yet");
    }
    if victory_only {
        return StoryOutcome::Unknown {
            why: "a strategy game whose candidates are all victory types, not a story".into(),
            candidates: cands,
        };
    }
    if let Some(ig) = g.igdb.as_ref().filter(|_| results.iter().all(|r| r.all.is_empty())) {
        if let Some(gn) = ig
            .genres
            .iter()
            .find(|gn| NO_STORY_GENRES.contains(&lowercase(gn).as_str()))
        {
            return StoryOutcome::NoStory {
                why: format!("IGDB genre {gn}"),
                manual: false,
            };
        }
        let single_player = ig.modes.iter().any(|m| eq_ignore_case(m, "Single player"));
        if ig.has_details && ig.ttb_normally.is_none() && (ig.modes.is_empty() || !single_player) {
            return StoryOutcome::NoStory {
                why: "IGDB has no main-story time to beat and no single-player mode".into(),
                manual: false,
            };
        }
    }
    let mut notes: Vec<&str> = Vec::new();
    for r in &results {
        if !r.note.is_empty() && !notes.contains(&r.note.as_str()) {
            notes.push(&r.note);
        }
    }
    let why = if notes.is_empty() {
        "no achievement reads as the story's end".to_string()
    } else {
        notes.join("; ")
    };
    StoryOutcome::Unknown { why, candidates: cands }
}
