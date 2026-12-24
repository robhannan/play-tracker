//! `igdb/BulkPlayed.kt`: adding many played games at once. Browse a platform's best-known games, or paste a list of
//! titles matched with the library's never-guess rules; each tick becomes an ordinary `played` observation (R4).

use std::collections::{BTreeSet, HashMap};

use super::{IgdbCandidate, IgdbConfidence, api, igdb_id, igdb_match, parse};
use crate::json::{JNum, JsonObject, OrgJson, Value, utf16_len};
use crate::kt;
use crate::model::InvalidObservation;
use crate::report::played_platforms::ids as played_ids;
use crate::text::{kt_trim, lowercase, pat::is_java_space};

pub const PAGE: i32 = 40;
pub const MAX_OFFSET: i32 = 960;
pub const MAX_LINES: usize = 200;
/// Lines per match request (with a platform a line costs two subqueries; IGDB's multiquery takes ten).
pub const CHUNK: usize = 5;
pub const MAX_SAVE: usize = 200;
const MAX_TITLE: usize = 100;
const FIELDS: &str = "name,cover.image_id,first_release_date,platforms,game_type";
/// Pasted lines are matched automatically, so they keep to `api::ACCEPTED_TYPES`; browsing also shows bundles.
const TYPES: &str = "0,4,8,9,10,11";
const BROWSE_TYPES: &str = "0,3,4,8,9,10,11";

fn invalid(m: impl Into<String>) -> InvalidObservation {
    InvalidObservation(m.into())
}

/// `Line`: one pasted line: the title and, when the line names them, a platform and a release year.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Line {
    pub title: String,
    pub platform: Option<i32>,
    pub year: Option<i32>,
}

/// `LineMatch`: up to four candidates, and the one the matching rules accept.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LineMatch {
    pub line: Line,
    pub candidates: Vec<IgdbCandidate>,
    pub pick: Option<i64>,
}

/// `ALIASES` (spaces, dots, underscores, slashes and dashes dropped before lookup).
const ALIASES: &[(i32, &[&str])] = &[
    (7, &["ps1", "psx", "psone", "playstation", "playstation1"]),
    (8, &["ps2", "playstation2"]),
    (9, &["ps3", "playstation3"]),
    (38, &["psp", "playstationportable"]),
    (46, &["vita", "psvita", "playstationvita"]),
    (48, &["ps4", "playstation4"]),
    (167, &["ps5", "playstation5"]),
    (4, &["n64", "nintendo64"]),
    (21, &["gamecube", "gc", "ngc", "gcn", "nintendogamecube"]),
    (5, &["wii", "nintendowii"]),
    (41, &["wiiu"]),
    (18, &["nes", "famicom"]),
    (19, &["snes", "superfamicom", "supernintendo", "supernes"]),
    (33, &["gameboy", "gb", "dmg"]),
    (22, &["gbc", "gameboycolor", "gameboycolour"]),
    (24, &["gba", "gameboyadvance", "gbasp"]),
    (20, &["ds", "nds", "nintendods", "dsi"]),
    (37, &["3ds", "nintendo3ds", "2ds"]),
    (137, &["new3ds", "n3ds"]),
    (130, &["switch", "nintendoswitch", "ns"]),
    (508, &["switch2", "nintendoswitch2"]),
    (11, &["xbox", "ogxbox", "originalxbox", "xboxoriginal"]),
    (12, &["xbox360", "360", "x360"]),
    (49, &["xboxone", "xb1", "xone"]),
    (
        169,
        &["xboxseries", "xboxseriesx", "xboxseriess", "xboxseriesxs", "xsx"],
    ),
    (23, &["dreamcast", "dc"]),
    (29, &["megadrive", "genesis", "segagenesis", "segamegadrive", "md"]),
    (35, &["gamegear", "gg"]),
    (6, &["pc", "windows", "win"]),
    (13, &["dos", "msdos"]),
    (14, &["mac", "macos", "osx"]),
    (3, &["linux"]),
    (39, &["ios", "iphone", "ipad"]),
    (34, &["android"]),
];

/// `platform`: a platform token (`PS 2`, `N-64`, `Game Boy Advance`) to its IGDB id.
pub fn platform(token: &str) -> Option<i32> {
    let t: String = lowercase(token)
        .chars()
        .filter(|&c| !(is_java_space(c) || matches!(c, '.' | '_' | '/' | '-')))
        .collect();
    ALIASES
        .iter()
        .find(|(_, names)| names.contains(&t.as_str()))
        .map(|(id, _)| *id)
        .filter(|id| played_ids().contains(id))
}

/// `YEAR.matches`: `19[5-9]\d|20[0-4]\d`.
fn is_year(t: &str) -> bool {
    let b = t.as_bytes();
    b.len() == 4
        && b.iter().all(u8::is_ascii_digit)
        && ((b[0] == b'1' && b[1] == b'9' && b[2] >= b'5') || (b[0] == b'2' && b[1] == b'0' && b[2] <= b'4'))
}

/// `Facts`: platform and year tokens fill those fields (first one wins).
#[derive(Default)]
struct Facts {
    platform: Option<i32>,
    year: Option<i32>,
}

impl Facts {
    /// `all`: true when every token of the group is a year or a platform (then they are taken), so "(US)" stays.
    fn all(&mut self, group: &str) -> bool {
        let parts: Vec<&str> = group
            .split([',', '/', ';', '|'])
            .map(kt_trim)
            .filter(|p| !p.is_empty())
            .collect();
        if parts.is_empty() || !parts.iter().all(|p| is_year(p) || platform(p).is_some()) {
            return false;
        }
        for t in parts {
            if is_year(t) {
                if self.year.is_none() {
                    self.year = t.parse().ok();
                }
            } else if self.platform.is_none() {
                self.platform = platform(t);
            }
        }
        true
    }
}

/// `BULLET.replace(raw, "")`: `^\s*(?:[-*•·>]|\d{1,3}[.)])\s+` (ASCII `\s` and `\d`).
fn strip_bullet(raw: &str) -> &str {
    let c: Vec<(usize, char)> = raw.char_indices().collect();
    let mut i = 0;
    while i < c.len() && is_java_space(c[i].1) {
        i += 1;
    }
    let after = if i < c.len() && "-*•·>".contains(c[i].1) {
        i + 1
    } else {
        let d = c[i..].iter().take_while(|(_, ch)| ch.is_ascii_digit()).count();
        if !(1..=3).contains(&d) || !matches!(c.get(i + d).map(|x| x.1), Some('.' | ')')) {
            return raw;
        }
        i + d + 1
    };
    let ws = c[after.min(c.len())..]
        .iter()
        .take_while(|(_, ch)| is_java_space(*ch))
        .count();
    if ws == 0 {
        return raw;
    }
    let end = after + ws;
    if end >= c.len() { "" } else { &raw[c[end].0..] }
}

/// `TRAILING_GROUP.find(s)`: `\s*[(\[]([^()\[\]]{1,40})[)\]]\s*$`: the content and where the match starts (char indices).
fn trailing_group(s: &[char]) -> Option<(String, usize)> {
    let mut e = s.len();
    while e > 0 && is_java_space(s[e - 1]) {
        e -= 1;
    }
    if e == 0 || !matches!(s[e - 1], ')' | ']') {
        return None;
    }
    let close = e - 1;
    let open = s[..close].iter().rposition(|c| "()[]".contains(*c))?;
    if !matches!(s[open], '(' | '[') || !(1..=40).contains(&(close - open - 1)) {
        return None;
    }
    let mut start = open;
    while start > 0 && is_java_space(s[start - 1]) {
        start -= 1;
    }
    Some((s[open + 1..close].iter().collect(), start))
}

/// `TRAILING_DASH.find(s)`: `\s+[-–—]\s+([^-–—]{1,24})$`.
fn trailing_dash(s: &[char]) -> Option<(String, usize)> {
    let dash = s.iter().rposition(|c| matches!(c, '-' | '–' | '—'))?;
    let mut w = 0;
    while dash + 1 + w < s.len() && is_java_space(s[dash + 1 + w]) {
        w += 1;
    }
    let rest = s.len() - (dash + 1 + w);
    // `\s+` gives back one space when nothing else is left for the group
    let group_start = match rest {
        1..=24 if w >= 1 => dash + 1 + w,
        0 if w >= 2 => dash + w,
        _ => return None,
    };
    if dash == 0 || !is_java_space(s[dash - 1]) {
        return None;
    }
    let mut start = dash - 1;
    while start > 0 && is_java_space(s[start - 1]) {
        start -= 1;
    }
    Some((s[group_start..].iter().collect(), start))
}

/// `parse`: pasted text, one game a line (`Ico`, `Ico; PS2`, `Ico | PS2 | 2001`, `Ico<TAB>PS2`, `Ico (PS2, 2001)`,
/// `Ico - PS2`). Bullets, numbering, blank lines and repeats are dropped; a line without a platform gets `default`.
pub fn parse_lines(text: &str, default: Option<i32>) -> Result<Vec<Line>, InvalidObservation> {
    let mut out: Vec<Line> = Vec::new();
    let mut keys: Vec<String> = Vec::new();
    for raw in kt::lines(text) {
        let filtered: String = strip_bullet(raw)
            .chars()
            .filter(|&c| !kt::is_iso_control(c) || c == '\t')
            .collect();
        let mut s = kt_trim(&filtered).to_string();
        if s.is_empty() {
            continue;
        }
        let mut facts = Facts::default();
        let parts: Vec<String> = s.split(['\t', ';', '|']).map(str::to_string).collect();
        if parts.len() > 1 {
            s = parts[0].clone();
            for p in &parts[1..] {
                facts.all(p);
            }
        }
        loop {
            let chars: Vec<char> = s.chars().collect();
            let Some((group, start)) = trailing_group(&chars).or_else(|| trailing_dash(&chars)) else {
                break;
            };
            if !facts.all(&group) {
                break;
            }
            s = chars[..start].iter().collect();
        }
        let title = kt::take_utf16(&api::clean_term(&s), MAX_TITLE).to_string();
        if title.is_empty() {
            continue;
        }
        let line = Line {
            title,
            platform: facts.platform.or(default),
            year: facts.year,
        };
        let key = format!(
            "{}|{}",
            lowercase(&line.title),
            line.platform.map_or("null".to_string(), |p| p.to_string())
        );
        if !keys.contains(&key) {
            keys.push(key);
            out.push(line);
        }
        if out.len() > MAX_LINES {
            return Err(invalid(format!("Paste at most {MAX_LINES} games at a time")));
        }
    }
    Ok(out)
}

/// `browseQuery`: a platform's best-known games, most rated first; `filter` searches within the platform instead.
pub fn browse_query(platform: i32, offset: i32, filter: &str) -> Result<String, InvalidObservation> {
    if !played_ids().contains(&platform) || platform <= 0 {
        return Err(invalid("Unknown platform"));
    }
    if !(0..=MAX_OFFSET).contains(&offset) || offset % PAGE != 0 {
        return Err(invalid("Invalid page"));
    }
    let where_ = format!(
        "where platforms = ({platform}) & game_type = ({BROWSE_TYPES}) & version_parent = null & cover != null"
    );
    let term = api::clean_term(filter);
    Ok(if term.is_empty() {
        format!(
            "fields {FIELDS}; {where_} & total_rating_count != null; sort total_rating_count desc; limit {PAGE}; offset {offset};"
        )
    } else {
        format!(
            "search {}; fields {FIELDS}; {where_}; limit {PAGE}; offset {offset};",
            api::quote(&term)
        )
    })
}

fn usable(g: &IgdbCandidate) -> bool {
    api::ACCEPTED_TYPES.contains(&g.type_) && plain(g)
}

fn browsable(g: &IgdbCandidate) -> bool {
    api::SEARCH_TYPES.contains(&g.type_) && plain(g)
}

fn plain(g: &IgdbCandidate) -> bool {
    utf16_len(&g.name) <= 200 && !g.name.chars().any(kt::is_iso_control)
}

fn distinct(hits: impl IntoIterator<Item = IgdbCandidate>) -> Vec<IgdbCandidate> {
    let mut out: Vec<IgdbCandidate> = Vec::new();
    for h in hits {
        if !out.iter().any(|x| x.id == h.id) {
            out.push(h);
        }
    }
    out
}

/// `browseResults`.
pub fn browse_results(body: &str) -> Option<Vec<IgdbCandidate>> {
    Some(distinct(parse::search(body)?.into_iter().filter(browsable)))
}

/// `matchQuery`: one multiquery for up to [`CHUNK`] lines: a search within the line's platform (when it has one) and an
/// open search, ten results each.
pub fn match_query(lines: &[Line]) -> Result<String, InvalidObservation> {
    if lines.is_empty() || lines.len() > CHUNK {
        return Err(invalid(format!("Send 1 to {CHUNK} lines at a time")));
    }
    let mut out = String::new();
    for (i, line) in lines.iter().enumerate() {
        let search = format!(
            "search {}; fields {FIELDS},version_parent; where game_type = ({TYPES})",
            api::quote(&line.title)
        );
        if let Some(p) = line.platform.filter(|&p| p > 0) {
            out.push_str(&format!(
                "query games \"p{i}\" {{ {search} & platforms = ({p}); limit 10; }};\n"
            ));
        }
        out.push_str(&format!("query games \"a{i}\" {{ {search}; limit 10; }};\n"));
    }
    Ok(out)
}

/// `matchResults`: IGDB's multiquery answer (`[{"name":"a0","result":[…]}]`) back to the lines; `None` when it is not
/// a list.
pub fn match_results(body: &str, lines: &[Line]) -> Option<Vec<LineMatch>> {
    let arr = match serde_json::from_str::<Value>(body) {
        Ok(Value::Array(a)) => a,
        _ => return None,
    };
    let mut named: HashMap<String, Vec<IgdbCandidate>> = HashMap::new();
    for v in &arr {
        let Some(o) = v.as_object() else { continue };
        let Some(rows) = o.opt_array("result") else { continue };
        let text = serde_json::to_string(rows).expect("a JSON value");
        named.insert(o.opt_string("name"), parse::search(&text).unwrap_or_default());
    }
    Some(
        lines
            .iter()
            .enumerate()
            .map(|(i, line)| {
                let get = |k: String| named.get(&k).cloned().unwrap_or_default();
                let hits = distinct(
                    get(format!("p{i}"))
                        .into_iter()
                        .chain(get(format!("a{i}")))
                        .filter(usable),
                );
                let platforms: BTreeSet<i32> = line.platform.into_iter().collect();
                let result = igdb_match::choose(&line.title, line.year, &platforms, &hits);
                let pick = result
                    .game
                    .filter(|_| matches!(result.confidence, IgdbConfidence::Exact | IgdbConfidence::Near))
                    .map(|g| g.id);
                let mut ordered = hits;
                ordered.sort_by_key(|c| {
                    (
                        Some(c.id) != pick,
                        line.platform.is_some_and(|p| !c.platforms.contains(&p)),
                    )
                });
                ordered.truncate(4);
                LineMatch {
                    line: line.clone(),
                    candidates: ordered,
                    pick,
                }
            })
            .collect(),
    )
}

/// `Save`: one ticked game.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Save {
    pub id: i64,
    pub platforms: Vec<i32>,
    pub completed: bool,
}

/// `report.PlayedChoice.platforms` (R3 owns the rest of `PlayedChoice`): `platforms` must be a list of at most as many ids
/// as there are, each an `Integer` (no decimal point or exponent, within 32 bits) among the played platforms; repeats are
/// dropped, the first place kept.
pub fn played_platforms(request: &JsonObject) -> Result<Vec<i32>, InvalidObservation> {
    let allowed = played_ids();
    let ids = request
        .opt_array("platforms")
        .ok_or_else(|| invalid("Expected a list of platforms"))?;
    if ids.len() > allowed.len() {
        return Err(invalid("Too many platforms"));
    }
    let mut out: Vec<i32> = Vec::new();
    for v in ids {
        let id = match v {
            Value::Number(n) => match JNum::of(n) {
                JNum::Integer(i) => Some(i),
                _ => None,
            },
            _ => None,
        };
        match id {
            Some(i) if allowed.contains(&i) => {
                if !out.contains(&i) {
                    out.push(i);
                }
            }
            _ => return Err(invalid("Unknown platform")),
        }
    }
    Ok(out)
}

/// `saves`: a save request, `{"save":[{"id":7,"platforms":[8],"completed":true}]}`. A repeated id keeps its last entry,
/// moved to the end.
pub fn saves(request: &JsonObject) -> Result<Vec<Save>, InvalidObservation> {
    let list = request
        .opt_array("save")
        .ok_or_else(|| invalid("Expected a list of games"))?;
    if list.is_empty() || list.len() > MAX_SAVE {
        return Err(invalid(format!("Save 1 to {MAX_SAVE} games at a time")));
    }
    let mut out: Vec<Save> = Vec::new();
    for v in list {
        let o = v.as_object().ok_or_else(|| invalid("Invalid game"))?;
        let id = o
            .opt_number("id")
            .and_then(|n| igdb_id::from_long(n.long_value()))
            .or_else(|| kt::to_long_or_null(&o.opt_string("id")).and_then(igdb_id::from_long))
            .ok_or_else(|| invalid("Invalid game id"))?;
        let platforms = if o.has("platforms") {
            played_platforms(o)?
        } else {
            Vec::new()
        };
        let completed = match o.opt("completed") {
            None | Some(Value::Bool(false)) => false,
            Some(Value::Bool(true)) => true,
            Some(_) => return Err(invalid("Invalid completed flag")),
        };
        out.retain(|s| s.id != id);
        out.push(Save {
            id,
            platforms,
            completed,
        });
    }
    Ok(out)
}
