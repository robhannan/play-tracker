//! `art/Sgdb.kt`: SteamGridDB (steamgriddb.com/api/v2), the primary artwork source. The app never downloads an image: it
//! stores the address of SteamGridDB's `thumb` and the page's browser loads it.
//!
//! Here: the request addresses ([`api`]), id parsing ([`sgdb_id`]), answer parsing ([`parse`]), name matching
//! ([`matching`]), image picks ([`pick`]), the planner and the run's limits. `SgdbRun.run` (the HTTP loop) is R5's.

use std::collections::HashMap;

use super::image_choice::ImageChoice;
use super::{ArtRef, ArtRole, ArtShape, ArtStatus, urls};
use crate::kt::{self, DAY, HOUR};
use crate::model::GameKey;
use crate::text::cmp_utf16;
use crate::zone::{Instant, LocalDate};

/// `SgdbApi`: the request addresses.
pub mod api {
    use super::ArtRole;
    use crate::kt;
    use crate::text::is_digit;

    pub const BASE: &str = "https://www.steamgriddb.com/api/v2";

    /// `GET /games/steam/{appid}` (only the digits of the app id).
    pub fn steam_game(app_id: &str) -> String {
        let digits: String = app_id.chars().filter(|&c| is_digit(c)).collect();
        format!("{BASE}/games/steam/{digits}")
    }

    /// `GET /search/autocomplete/{term}`.
    pub fn search(term: &str) -> String {
        format!("{BASE}/search/autocomplete/{}", kt::url_encode_path(&clean_term(term)))
    }

    pub fn grids(id: i64) -> String {
        format!("{BASE}/grids/game/{id}?dimensions=600x900,342x482,660x930&types=static&nsfw=false&humor=false&limit=8")
    }

    pub fn landscape(id: i64) -> String {
        format!("{BASE}/grids/game/{id}?dimensions=920x430,460x215&types=static&nsfw=false&humor=false&limit=8")
    }

    pub fn heroes(id: i64) -> String {
        format!("{BASE}/heroes/game/{id}?types=static&nsfw=false&humor=false&limit=8")
    }

    pub fn logos(id: i64) -> String {
        format!("{BASE}/logos/game/{id}?types=static&nsfw=false&humor=false&limit=8")
    }

    pub fn icons(id: i64) -> String {
        format!("{BASE}/icons/game/{id}?types=static&nsfw=false&humor=false&limit=8")
    }

    pub fn images(role: ArtRole, id: i64) -> String {
        match role {
            ArtRole::Poster => grids(id),
            ArtRole::Backdrop => heroes(id),
            ArtRole::Logo => logos(id),
            ArtRole::Icon => icons(id),
            ArtRole::Landscape => landscape(id),
        }
    }

    /// `cleanTerm`: no trademark signs, no characters that mean something in a path, one space between words, at most 100
    /// characters.
    pub fn clean_term(name: &str) -> String {
        let spaced: String = name
            .chars()
            .map(|c| if "™®©/\\?#%".contains(c) { ' ' } else { c })
            .collect();
        let t = kt::collapse_ascii_space(&spaced);
        kt::take_utf16(crate::text::kt_trim(&t), 100).to_string()
    }
}

/// `SgdbId`: a SteamGridDB game id as the user gives it: digits, or an address like
/// `https://www.steamgriddb.com/game/5532594` (optionally with a slug, query or fragment after the id). `SgdbId.JS` is the
/// page script (R3's).
pub mod sgdb_id {
    use crate::kt;
    use crate::text::kt_trim;

    pub const MAX_DIGITS: usize = 10;

    pub fn from_long(v: i64) -> Option<i64> {
        (1..=9_999_999_999).contains(&v).then_some(v)
    }

    fn all_digits(s: &str, max: usize) -> bool {
        (1..=max).contains(&s.len()) && s.bytes().all(|c| c.is_ascii_digit())
    }

    /// `.*` in a Java pattern: no line terminators.
    pub(crate) fn dot_star(s: &str) -> bool {
        !s.contains(['\n', '\r', '\u{85}', '\u{2028}', '\u{2029}'])
    }

    /// `(?i)(?:https?://)?(?:www\.)?<host>/<path>/`: the rest after the prefix, ignoring ASCII case.
    pub(crate) fn strip_site<'a>(t: &'a str, host_path: &str) -> Option<&'a str> {
        let strip_ci = |s: &'a str, p: &str| -> Option<&'a str> {
            (s.len() >= p.len() && s.is_char_boundary(p.len()) && s[..p.len()].eq_ignore_ascii_case(p))
                .then(|| &s[p.len()..])
        };
        let mut t = t;
        if let Some(r) = strip_ci(t, "https://").or_else(|| strip_ci(t, "http://")) {
            t = r;
        }
        // `(?:www\.)?` then the host: try with and without, as the regex would
        strip_ci(t, "www.")
            .and_then(|r| strip_ci(r, host_path))
            .or_else(|| strip_ci(t, host_path))
    }

    /// `SgdbId.parse`.
    pub fn parse(text: &str) -> Option<i64> {
        let t = kt_trim(text);
        let digits = if all_digits(t, MAX_DIGITS) {
            t
        } else {
            let rest = strip_site(t, "steamgriddb.com/game/")?;
            let n = rest.bytes().take_while(u8::is_ascii_digit).count();
            if !(1..=MAX_DIGITS).contains(&n) {
                return None;
            }
            let tail = &rest[n..];
            if !(tail.is_empty() || (tail.starts_with(['/', '?', '#']) && dot_star(tail))) {
                return None;
            }
            &rest[..n]
        };
        kt::to_long_or_null(digits).and_then(from_long)
    }

    pub fn search_url(name: &str) -> String {
        format!(
            "https://www.steamgriddb.com/search/grids?term={}",
            kt::url_encode_path(name)
        )
    }

    pub fn game_url(id: i64) -> String {
        format!("https://www.steamgriddb.com/game/{id}")
    }
}

/// `SgdbGame`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbGame {
    pub id: i64,
    pub name: String,
    pub year: Option<i32>,
    pub verified: bool,
}

/// `SgdbImage`: one grid, hero, logo or icon of the API. `thumb` is the small copy on the same CDN.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbImage {
    pub url: String,
    pub thumb: Option<String>,
    pub width: i32,
    pub height: i32,
    pub style: String,
    pub mime: String,
    pub epilepsy: bool,
    pub nsfw: bool,
    pub humor: bool,
}

/// The UTC year of an epoch second. `Instant.ofEpochSecond` throws beyond year ±1,000,000,000; such a value gives `None`.
pub fn utc_year(epoch: i64) -> Option<i32> {
    const MAX: i64 = 31_556_889_864_403_199;
    if !(-MAX..=MAX).contains(&epoch) {
        return None;
    }
    Some(LocalDate::of_epoch_day(epoch.div_euclid(86_400)).year)
}

/// `SgdbParse`: the API's answers.
pub mod parse {
    use super::{SgdbGame, SgdbImage, utc_year};
    use crate::json::{JsonObject, OrgJson, Value};
    use crate::text::kt_trim;

    fn game_of(o: &JsonObject) -> Option<SgdbGame> {
        let id = o.opt_long_or("id", 0);
        let name = kt_trim(o.opt_str("name").unwrap_or("")).to_string();
        if id <= 0 || name.is_empty() {
            return None;
        }
        let year = if o.has("release_date") && !o.is_null("release_date") {
            utc_year(o.opt_long("release_date"))
        } else {
            None
        };
        Some(SgdbGame {
            id,
            name,
            year,
            verified: o.opt_boolean_or("verified", false),
        })
    }

    /// The answer's object when `success` is true. serde reads it; org.json is laxer about malformed text.
    fn root(body: &str) -> Option<JsonObject> {
        match serde_json::from_str::<Value>(body) {
            Ok(Value::Object(o)) if o.opt_boolean_or("success", false) => Some(o),
            _ => None,
        }
    }

    /// `games/steam/{id}`: the game, or `None` when the answer is not a success.
    pub fn game(body: &str) -> Option<SgdbGame> {
        game_of(root(body)?.opt_object("data")?)
    }

    /// `search/autocomplete`: the candidates (`None` when the answer is not a success).
    pub fn search(body: &str) -> Option<Vec<SgdbGame>> {
        let r = root(body)?;
        let a = r.opt_array("data")?;
        Some(a.iter().filter_map(|v| v.as_object().and_then(game_of)).collect())
    }

    /// `grids|heroes|logos|icons/game/{id}`: the images (`None` when the answer is not a success).
    pub fn images(body: &str) -> Option<Vec<SgdbImage>> {
        let r = root(body)?;
        let a = r.opt_array("data")?;
        Some(
            a.iter()
                .filter_map(|v| {
                    let o = v.as_object()?;
                    Some(SgdbImage {
                        url: o.opt_str("url")?.to_string(),
                        thumb: o.opt_str("thumb").filter(|t| !t.is_empty()).map(str::to_string),
                        width: o.opt_int_or("width", 0),
                        height: o.opt_int_or("height", 0),
                        style: o.opt_string_or("style", ""),
                        mime: o.opt_string_or("mime", ""),
                        epilepsy: o.opt_boolean_or("epilepsy", false),
                        nsfw: o.opt_boolean_or("nsfw", false),
                        humor: o.opt_boolean_or("humor", false),
                    })
                })
                .collect(),
        )
    }
}

/// `Confidence`: how sure a name match is. Only `Exact` and `Near` are accepted.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Confidence {
    Exact,
    Near,
    Ambiguous,
    None,
}

impl Confidence {
    /// The constant name (`EXACT`); the stored `how` is its lower case.
    pub fn name(self) -> &'static str {
        match self {
            Confidence::Exact => "EXACT",
            Confidence::Near => "NEAR",
            Confidence::Ambiguous => "AMBIGUOUS",
            Confidence::None => "NONE",
        }
    }
}

/// `SgdbMatchResult`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbMatchResult {
    pub game: Option<SgdbGame>,
    pub confidence: Confidence,
}

/// `SgdbMatch`: matching one of our game names to SteamGridDB's search results; never guesses.
pub mod matching {
    use super::{Confidence, SgdbGame, SgdbMatchResult};
    use crate::kt::{collapse_ascii_space, java_boundary};
    use crate::text::{fold_nfkd, kt_trim, lowercase, replace_non_alnum};

    /// `normalise`: no trademark signs, accents and widths folded (NFKD), lower case, `&` as `and`, no apostrophes, runs
    /// of anything but letters and numbers to one space.
    pub fn normalise(s: &str) -> String {
        let t: String = s.chars().filter(|c| !"™®©".contains(*c)).collect();
        let t = lowercase(&fold_nfkd(&t));
        let t = t.replace('&', " and ");
        let t: String = t.chars().filter(|c| !"'’`".contains(*c)).collect();
        kt_trim(&replace_non_alnum(&t, " ")).to_string()
    }

    const EDITIONS: [&str; 18] = [
        "standard",
        "deluxe",
        "digital deluxe",
        "digital",
        "ultimate",
        "complete",
        "definitive",
        "game of the year",
        "goty",
        "gold",
        "premium",
        "special",
        "anniversary",
        "launch",
        "collectors",
        "enhanced",
        "directors cut",
        "remastered",
    ];

    const PLATFORMS: [&str; 15] = [
        "nintendo switch 2",
        "nintendo switch",
        "switch 2",
        "switch",
        "ps5",
        "ps4",
        "playstation 5",
        "playstation 4",
        "xbox series x s",
        "xbox series x",
        "xbox one",
        "xbox",
        "pc",
        "windows",
        "steam",
    ];

    fn starts_at(s: &[char], i: usize, lit: &str) -> Option<usize> {
        let mut j = i;
        for c in lit.chars() {
            if s.get(j) != Some(&c) {
                return None;
            }
            j += 1;
        }
        Some(j)
    }

    /// `\b(a|b|…) (x|y)\b` at `i`: the end of the first way through, in the pattern's order.
    fn word_pair(s: &[char], i: usize, firsts: &[&str], seconds: &[&str]) -> Option<usize> {
        if !java_boundary(s, i) {
            return None;
        }
        firsts.iter().find_map(|a| {
            let j = starts_at(s, i, a)?;
            let j = starts_at(s, j, " ")?;
            seconds
                .iter()
                .find_map(|b| starts_at(s, j, b).filter(|&k| java_boundary(s, k)))
        })
    }

    /// `regex.replace(t, " ")` for a pattern matched by `at`.
    fn replace_all(t: &str, at: impl Fn(&[char], usize) -> Option<usize>) -> String {
        let s: Vec<char> = t.chars().collect();
        let mut out = String::new();
        let mut i = 0;
        while i < s.len() {
            match at(&s, i) {
                Some(end) if end > i => {
                    out.push(' ');
                    i = end;
                }
                _ => {
                    out.push(s[i]);
                    i += 1;
                }
            }
        }
        out
    }

    /// `PLATFORM_TAIL.find(t)`: `\b((for|on) )?PLATFORM$`, the leftmost match's start (char index).
    fn platform_tail(s: &[char]) -> Option<usize> {
        (0..s.len()).find(|&i| {
            if !java_boundary(s, i) {
                return false;
            }
            let ends = |j: usize| PLATFORMS.iter().any(|p| starts_at(s, j, p) == Some(s.len()));
            ["for ", "on "].iter().any(|w| starts_at(s, i, w).is_some_and(ends)) || ends(i)
        })
    }

    /// `loose`: [`normalise`] without edition and platform words and without a leading "the".
    pub fn loose(s: &str) -> String {
        let t = normalise(s);
        let t = replace_all(&t, |s, i| word_pair(s, i, &EDITIONS, &["edition"]));
        let t = replace_all(&t, |s, i| word_pair(s, i, &PLATFORMS, &["edition", "version"]));
        let mut t = kt_trim(&collapse_ascii_space(&t)).to_string();
        let chars: Vec<char> = t.chars().collect();
        if let Some(start) = platform_tail(&chars).filter(|&p| p > 0) {
            t = kt_trim(&chars[..start].iter().collect::<String>()).to_string();
        }
        let t = t.strip_prefix("the ").unwrap_or(&t);
        kt_trim(t).to_string()
    }

    /// `choose`: the one result whose name equals ours after [`normalise`] (exact) or, failing that, after [`loose`]
    /// (near); a release `year` breaks a tie when only one result has it. Several are ambiguous and give no match.
    pub fn choose(name: &str, year: Option<i32>, candidates: &[SgdbGame]) -> SgdbMatchResult {
        let mut c: Vec<&SgdbGame> = Vec::new();
        for g in candidates {
            if !c.iter().any(|x| x.id == g.id) {
                c.push(g);
            }
        }
        let n = normalise(name);
        if n.is_empty() {
            return SgdbMatchResult {
                game: None,
                confidence: Confidence::None,
            };
        }
        let level = |pred: &dyn Fn(&SgdbGame) -> bool, conf: Confidence| -> Option<SgdbMatchResult> {
            let mut hits: Vec<&SgdbGame> = c.iter().copied().filter(|g| pred(g)).collect();
            if hits.is_empty() {
                return None;
            }
            if hits.len() > 1
                && let Some(y) = year
            {
                let same: Vec<&SgdbGame> = hits.iter().copied().filter(|g| g.year == Some(y)).collect();
                if !same.is_empty() {
                    hits = same;
                }
            }
            Some(if hits.len() == 1 {
                SgdbMatchResult {
                    game: Some(hits[0].clone()),
                    confidence: conf,
                }
            } else {
                SgdbMatchResult {
                    game: None,
                    confidence: Confidence::Ambiguous,
                }
            })
        };
        if let Some(r) = level(&|g| normalise(&g.name) == n, Confidence::Exact) {
            return r;
        }
        let l = loose(name);
        if !l.is_empty()
            && let Some(r) = level(&|g| loose(&g.name) == l, Confidence::Near)
        {
            return r;
        }
        SgdbMatchResult {
            game: None,
            confidence: Confidence::None,
        }
    }
}

/// `SgdbStored`: what is stored for one chosen image: the address (the thumb), its shape and the full image's size.
/// `full` is the full image's address, for posters only (`""` when it is not on an allowed host).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbStored {
    pub url: String,
    pub shape: ArtShape,
    pub width: i32,
    pub height: i32,
    pub full: Option<String>,
}

/// `SgdbPick`: choosing one image of a few; the API's order is kept, these rules filter and rank styles.
pub mod pick {
    use super::{ArtRef, ArtRole, ArtShape, ImageChoice, SgdbImage, SgdbStored, urls};

    fn address(i: &SgdbImage) -> &str {
        i.thumb.as_deref().unwrap_or(&i.url)
    }

    fn ok(i: &SgdbImage) -> bool {
        !i.epilepsy && !i.nsfw && !i.humor && i.width > 0 && i.height > 0 && urls::normalize(Some(address(i))).is_some()
    }

    fn stored(i: &SgdbImage, role: ArtRole) -> SgdbStored {
        SgdbStored {
            url: urls::normalize(Some(address(i))).expect("checked by ok"),
            shape: if role == ArtRole::Logo {
                ArtShape::Landscape
            } else {
                ArtShape::of(i.width, i.height)
            },
            width: i.width,
            height: i.height,
            full: (role == ArtRole::Poster).then(|| urls::normalize(Some(&i.url)).unwrap_or_default()),
        }
    }

    /// The first item with the lowest rank.
    fn first_by<'a>(
        items: impl IntoIterator<Item = &'a SgdbImage>,
        rank: impl Fn(&SgdbImage) -> i32,
    ) -> Option<&'a SgdbImage> {
        let mut best: Option<(i32, &SgdbImage)> = None;
        for i in items {
            let r = rank(i);
            if best.is_none_or(|(b, _)| r < b) {
                best = Some((r, i));
            }
        }
        best.map(|(_, i)| i)
    }

    /// `samePoster`: the poster stored as `thumb`, if it is still in `items`.
    pub fn same_poster(items: &[SgdbImage], thumb: &str) -> Option<SgdbStored> {
        items
            .iter()
            .find(|i| ok(i) && urls::normalize(Some(address(i))).as_deref() == Some(thumb))
            .map(|i| stored(i, ArtRole::Poster))
    }

    /// `poster`: portrait grids (about 2:3); the plain "alternate" art first, textless "no_logo" last.
    pub fn poster(items: &[SgdbImage]) -> Option<SgdbStored> {
        let fits = items.iter().filter(|i| {
            ok(i)
                && i.height.wrapping_mul(10) >= i.width.wrapping_mul(13)
                && i.height.wrapping_mul(10) <= i.width.wrapping_mul(17)
        });
        first_by(fits, |i| match i.style.as_str() {
            "alternate" => 0,
            "no_logo" => 2,
            _ => 1,
        })
        .map(|i| stored(i, ArtRole::Poster))
    }

    /// `options`: each item that the role's pick would take, as a choice; distinct addresses, at most 8.
    pub fn options(id: i64, role: ArtRole, items: &[SgdbImage]) -> Vec<ImageChoice> {
        let mut out: Vec<ImageChoice> = Vec::new();
        for item in items {
            let Some(s) = pick(role, std::slice::from_ref(item)) else {
                continue;
            };
            let r = ArtRef {
                src: s.url,
                width: s.width,
                height: s.height,
                large: s.full.filter(|f| !f.is_empty()),
            };
            let Some(c) = ImageChoice::for_image(id, role, r) else {
                continue;
            };
            let src = c.ref_.as_ref().map(|r| r.src.clone());
            if !out.iter().any(|o| o.ref_.as_ref().map(|r| r.src.clone()) == src) {
                out.push(c);
            }
        }
        out.truncate(8);
        out
    }

    /// `landscape`: 920x430 or 460x215 grids; a titled one first, then the larger size.
    pub fn landscape(items: &[SgdbImage]) -> Option<SgdbStored> {
        let fits = items
            .iter()
            .filter(|i| ok(i) && ((i.width == 920 && i.height == 430) || (i.width == 460 && i.height == 215)));
        first_by(fits, |i| {
            (if i.style == "no_logo" { 2 } else { 0 }) + (if i.width == 920 { 0 } else { 1 })
        })
        .map(|i| stored(i, ArtRole::Landscape))
    }

    /// `backdrop`: wide heroes (at least 2:1).
    pub fn backdrop(items: &[SgdbImage]) -> Option<SgdbStored> {
        items
            .iter()
            .find(|i| ok(i) && i.width >= i.height.wrapping_mul(2))
            .map(|i| stored(i, ArtRole::Backdrop))
    }

    /// `logo`: about 1.5:1 to 8:1 first, then any; official first, black last; never a JPEG.
    pub fn logo(items: &[SgdbImage]) -> Option<SgdbStored> {
        let good: Vec<&SgdbImage> = items.iter().filter(|i| ok(i) && i.mime != "image/jpeg").collect();
        let wide: Vec<&SgdbImage> = good
            .iter()
            .copied()
            .filter(|i| i.width.wrapping_mul(2) >= i.height.wrapping_mul(3) && i.width <= i.height.wrapping_mul(8))
            .collect();
        let from = if wide.is_empty() { good } else { wide };
        first_by(from, |i| match i.style.as_str() {
            "official" => 0,
            "black" => 3,
            "white" => 2,
            _ => 1,
        })
        .map(|i| stored(i, ArtRole::Logo))
    }

    /// `icon`: square PNG thumbs; an ICO with a PNG thumb counts as a 256 px square; official first, then PNG.
    pub fn icon(items: &[SgdbImage]) -> Option<SgdbStored> {
        let sq: Vec<SgdbImage> = items
            .iter()
            .filter_map(|i| {
                let png_thumb = crate::text::lowercase(address(i)).ends_with(".png");
                let sized = if i.width <= 0 && i.height <= 0 && png_thumb {
                    SgdbImage {
                        width: 256,
                        height: 256,
                        ..i.clone()
                    }
                } else {
                    i.clone()
                };
                (ok(&sized)
                    && png_thumb
                    && sized.width >= 24
                    && sized.height.wrapping_mul(10) >= sized.width.wrapping_mul(9)
                    && sized.height.wrapping_mul(10) <= sized.width.wrapping_mul(11))
                .then_some(sized)
            })
            .collect();
        first_by(&sq, |i| {
            (if i.style == "official" { 0 } else { 10 }) + (if i.mime == "image/png" { 0 } else { 1 })
        })
        .map(|i| stored(i, ArtRole::Icon))
    }

    pub fn pick(role: ArtRole, items: &[SgdbImage]) -> Option<SgdbStored> {
        match role {
            ArtRole::Poster => poster(items),
            ArtRole::Backdrop => backdrop(items),
            ArtRole::Logo => logo(items),
            ArtRole::Icon => icon(items),
            ArtRole::Landscape => landscape(items),
        }
    }
}

/// `SgdbMatchRow`: the stored match for a game's key (`sgdb_game`), as the planner sees it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbMatchRow {
    pub status: ArtStatus,
    pub sgdb_id: Option<i64>,
    pub name: Option<String>,
    pub tries: i32,
    pub next_try: Option<String>,
    pub how: Option<String>,
}

impl SgdbMatchRow {
    /// Set by the user on the game page: never matched again automatically.
    pub fn by_user(&self) -> bool {
        self.how.as_deref() == Some("user")
    }
}

/// `SgdbRoleRow`: the stored SteamGridDB image state for one role. `needs_full` marks an `ok` poster without a full-size
/// address yet.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbRoleRow {
    pub status: ArtStatus,
    pub tries: i32,
    pub next_try: Option<String>,
    pub url: Option<String>,
    pub needs_full: bool,
}

impl SgdbRoleRow {
    pub fn new(status: ArtStatus) -> SgdbRoleRow {
        SgdbRoleRow {
            status,
            tries: 0,
            next_try: None,
            url: None,
            needs_full: false,
        }
    }
}

/// `SgdbGameIn.Scope`: which roles a game wants.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Scope {
    Tracked,
    Saved,
    Historical,
}

impl Scope {
    pub fn images(self) -> &'static [ArtRole] {
        match self {
            Scope::Tracked => &ArtRole::ALL,
            Scope::Saved => &[ArtRole::Poster, ArtRole::Logo, ArtRole::Backdrop],
            Scope::Historical => &[ArtRole::Logo, ArtRole::Backdrop],
        }
    }
}

/// `SgdbGameIn`: one merged game as the SteamGridDB phase sees it. `key` is the key the rows are stored under;
/// `last_played` a local date `YYYY-MM-DD`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbGameIn {
    pub key: GameKey,
    pub name: String,
    pub steam_app_id: Option<String>,
    pub last_played: Option<String>,
    pub match_: Option<SgdbMatchRow>,
    pub roles: HashMap<ArtRole, SgdbRoleRow>,
    pub scope: Scope,
    pub release_year: Option<i32>,
}

/// `SgdbTask`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SgdbTask {
    Resolve(SgdbGameIn),
    /// `backfill`: the role is already `ok` and only its full-size address is missing.
    Fetch {
        game: SgdbGameIn,
        role: ArtRole,
        backfill: bool,
    },
}

impl SgdbTask {
    pub fn game(&self) -> &SgdbGameIn {
        match self {
            SgdbTask::Resolve(g) | SgdbTask::Fetch { game: g, .. } => g,
        }
    }
}

/// `SgdbPlanner`.
pub mod planner {
    use super::*;

    pub const RECENT_DAYS: i64 = 30;
    const ACTIVE_DAYS: i64 = 365;
    /// `NONE_RETRY`, in seconds.
    pub const NONE_RETRY: i64 = 30 * DAY;

    /// `backoff`, in seconds: 2 h, 4 h, 8 h … capped at a week.
    pub fn backoff(tries: i32) -> i64 {
        let shift = (tries - 1).clamp(0, 8);
        ((2_i64 << shift) * HOUR).min(7 * DAY)
    }

    pub(crate) fn days_since(last_played: Option<&str>, now: Instant) -> Option<i64> {
        let d = LocalDate::parse(last_played?)?;
        Some(now.second.div_euclid(86_400) - d.epoch_day())
    }

    /// `waitOver`: no time, an unreadable one, or one not after `now`.
    pub(crate) fn wait_over(next: Option<&str>, now: Instant) -> bool {
        match next.and_then(Instant::parse) {
            None => true,
            Some(t) => t <= now,
        }
    }

    fn tier(role: ArtRole, age: Option<i64>) -> i32 {
        let recent = age.is_some_and(|a| a <= RECENT_DAYS);
        (if recent { 0 } else { 4 })
            + match role {
                ArtRole::Poster | ArtRole::Landscape => 0,
                ArtRole::Logo => 1,
                ArtRole::Backdrop => 2,
                ArtRole::Icon => 3,
            }
    }

    #[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
    enum Priority {
        Pin,
        Matched,
        New,
        Icon,
        Landscape,
        Library,
        FullPoster,
    }

    struct Item {
        group: Priority,
        tier: i32,
        last: String,
        order: i32,
        task: SgdbTask,
    }

    /// `plan` (max 200 by default): see `Sgdb.kt`. Older and undated games fill missing logos, backdrops and icons with
    /// what is left; pins, matched games and new games keep their order; a resolve comes just before a game's first fetch.
    pub fn plan(games: &[SgdbGameIn], now: Instant, max: usize) -> Vec<SgdbTask> {
        let mut items: Vec<Item> = Vec::new();
        for g in games {
            let m = g.match_.as_ref();
            if m.is_some_and(|m| m.status == ArtStatus::Cleared) {
                continue;
            }
            let resolved = m.is_some_and(|m| m.status == ArtStatus::Ok && m.sgdb_id.is_some());
            if !resolved && m.is_some_and(|m| m.by_user() || !wait_over(m.next_try.as_deref(), now)) {
                continue;
            }
            let pinned = resolved && m.is_some_and(SgdbMatchRow::by_user);
            let group = if pinned {
                Priority::Pin
            } else if resolved {
                Priority::Matched
            } else {
                Priority::New
            };
            let age = if pinned || g.scope == Scope::Saved {
                Some(0)
            } else {
                days_since(g.last_played.as_deref(), now)
            };
            let older = age.is_none_or(|a| a > ACTIVE_DAYS);
            let last = g.last_played.clone().unwrap_or_default();
            let mut first: Option<(Priority, i32)> = None;
            for &role in g.scope.images() {
                let t = tier(role, age);
                let r = g.roles.get(&role);
                if resolved && r.is_some_and(|r| r.status == ArtStatus::Ok && r.needs_full) {
                    items.push(Item {
                        group: Priority::FullPoster,
                        tier: t,
                        last: last.clone(),
                        order: 1,
                        task: SgdbTask::Fetch {
                            game: g.clone(),
                            role,
                            backfill: true,
                        },
                    });
                    continue;
                }
                if r.is_some_and(|r| {
                    r.status == ArtStatus::Ok
                        || (r.status != ArtStatus::Cleared && !wait_over(r.next_try.as_deref(), now))
                }) {
                    continue;
                }
                let priority = if role == ArtRole::Landscape {
                    Priority::Landscape
                } else if older && role != ArtRole::Poster {
                    Priority::Library
                } else if role == ArtRole::Icon {
                    Priority::Icon
                } else {
                    group
                };
                items.push(Item {
                    group: priority,
                    tier: t,
                    last: last.clone(),
                    order: 1,
                    task: SgdbTask::Fetch {
                        game: g.clone(),
                        role,
                        backfill: false,
                    },
                });
                if !resolved && first.is_none_or(|f| (priority, t) < f) {
                    first = Some((priority, t));
                }
            }
            if let Some((p, t)) = first {
                items.push(Item {
                    group: p,
                    tier: t,
                    last: last.clone(),
                    order: 0,
                    task: SgdbTask::Resolve(g.clone()),
                });
            }
        }
        items.sort_by(|a, b| {
            let role = |i: &Item| match &i.task {
                SgdbTask::Fetch { role, .. } => role.ordinal() as i32,
                SgdbTask::Resolve(_) => -1,
            };
            let (ka, kb) = (&a.task.game().key, &b.task.game().key);
            a.group
                .cmp(&b.group)
                .then(a.tier.cmp(&b.tier))
                .then(cmp_utf16(&b.last, &a.last))
                .then(cmp_utf16(&ka.source, &kb.source))
                .then(cmp_utf16(&ka.source_game_id, &kb.source_game_id))
                .then(a.order.cmp(&b.order))
                .then(role(a).cmp(&role(b)))
        });
        items.into_iter().take(max).map(|i| i.task).collect()
    }
}

/// `SgdbLimits`: one run's caps on requests, response bytes and time. `clock` gives milliseconds.
pub struct SgdbLimits {
    pub max_requests: i32,
    pub max_bytes: i64,
    pub max_ms: i64,
    clock: Box<dyn Fn() -> i64>,
    started: i64,
    requests: i32,
    bytes: i64,
}

impl SgdbLimits {
    /// The defaults are 40 requests, 200,000 bytes and 20 s.
    pub fn new(max_requests: i32, max_bytes: i64, max_ms: i64, clock: Box<dyn Fn() -> i64>) -> SgdbLimits {
        let started = clock();
        SgdbLimits {
            max_requests,
            max_bytes,
            max_ms,
            clock,
            started,
            requests: 0,
            bytes: 0,
        }
    }

    pub fn requests(&self) -> i32 {
        self.requests
    }

    pub fn bytes(&self) -> i64 {
        self.bytes
    }

    pub fn allows(&self) -> bool {
        self.requests < self.max_requests && self.bytes < self.max_bytes && (self.clock)() - self.started < self.max_ms
    }

    pub fn spent(&mut self, response_bytes: i64) {
        self.requests += 1;
        self.bytes += response_bytes;
    }

    /// `bytesFor`: what is left under the run's cap (0.95 MB) when `rx_so_far` bytes were already received, at most
    /// `own` (200 KB).
    pub fn bytes_for(rx_so_far: i64, run_cap: i64, own: i64) -> i64 {
        own.min(0_i64.max(run_cap - rx_so_far.max(0)))
    }
}

/// `SgdbWrite`: what to store after a run.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SgdbWrite {
    Match {
        key: GameKey,
        status: ArtStatus,
        sgdb_id: Option<i64>,
        name: Option<String>,
        how: String,
        tries: i32,
        next_try: Option<String>,
        at: String,
    },
    Art {
        key: GameKey,
        role: ArtRole,
        status: ArtStatus,
        stored: Option<SgdbStored>,
        tries: i32,
        next_try: Option<String>,
        at: String,
    },
    /// Only the full-size address of an `ok` image (`""` when there is none to be had).
    Full {
        key: GameKey,
        role: ArtRole,
        full: String,
        at: String,
    },
}

impl SgdbWrite {
    pub fn key(&self) -> &GameKey {
        match self {
            SgdbWrite::Match { key, .. } | SgdbWrite::Art { key, .. } | SgdbWrite::Full { key, .. } => key,
        }
    }
}

/// `SgdbOutcome`: `error` is a safe message or `None`; `block_until` asks the job to stay away until then.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbOutcome {
    pub writes: Vec<SgdbWrite>,
    pub requests: i32,
    pub bytes: i64,
    pub error: Option<String>,
    pub block_until: Option<String>,
    pub notes: Vec<String>,
}

impl SgdbOutcome {
    pub fn images(&self) -> usize {
        self.writes
            .iter()
            .filter(|w| {
                matches!(
                    w,
                    SgdbWrite::Art {
                        status: ArtStatus::Ok,
                        ..
                    }
                )
            })
            .count()
    }

    pub fn matched(&self) -> usize {
        self.writes
            .iter()
            .filter(|w| {
                matches!(
                    w,
                    SgdbWrite::Match {
                        status: ArtStatus::Ok,
                        ..
                    }
                )
            })
            .count()
    }
}

/// `SgdbRun`'s constants (the loop is R5's).
pub mod run {
    use super::{HOUR, kt};

    pub const KEY_REJECTED: &str = "steamgriddb key rejected";
    pub const GAP_MS: i64 = 300;
    /// Seconds.
    pub const KEY_BLOCK: i64 = 12 * HOUR;
    pub const LIMIT_BLOCK_MIN: i64 = 15 * kt::MINUTE;
}
