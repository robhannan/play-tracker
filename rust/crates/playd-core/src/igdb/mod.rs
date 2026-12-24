//! `igdb/`: IGDB (api.igdb.com/v4, Twitch client credentials), the source of game details (`Igdb.kt`), the stored details
//! ([`meta`]), the hand pin ([`pin`]), the run's pure parts ([`run`]), Discover ([`discover`]) and adding played games in
//! bulk ([`bulk_played`]). Queries are Apicalypse text sent as a POST body; the HTTP calls are R5's.

pub mod bulk_played;
pub mod client;
pub mod discover;
pub mod meta;
pub mod pin;
pub mod run;

use std::collections::{BTreeSet, HashMap};

use crate::art::sgdb::{matching, sgdb_id, utc_year};
use crate::json::{JsonObject, OrgJson, Value};
use crate::kt;
use crate::text::{kt_is_blank, kt_trim, lowercase};

/// `IgdbApi`: request addresses and query text.
pub mod api {
    use crate::kt;

    pub const TOKEN_URL: &str = "https://id.twitch.tv/oauth2/token";
    pub const BASE: &str = "https://api.igdb.com/v4";

    /// Game types the matching accepts: main game, standalone expansion, remake, remaster, expanded game, port.
    pub const ACCEPTED_TYPES: [i32; 6] = [0, 4, 8, 9, 10, 11];
    /// Game types a person's own search shows: the accepted ones and bundles (Super Mario All-Stars is one). Automatic
    /// matching keeps to [`ACCEPTED_TYPES`] so a title never lands on a compilation.
    pub const SEARCH_TYPES: [i32; 7] = [0, 3, 4, 8, 9, 10, 11];
    pub const SOURCE_STEAM: i32 = 1;
    pub const SOURCE_PSN: i32 = 36;
    /// The 360 store's uid prefix; the last 8 hex digits are the Xbox title id.
    pub const X360_PREFIX: &str = "66acd000-77fe-1000-9115-d802";

    pub const GAME_FIELDS: &str = "name,summary,cover.image_id,first_release_date,release_dates.date,release_dates.platform,genres.name,themes.name,game_modes.name,player_perspectives.name,\
involved_companies.company.name,involved_companies.developer,involved_companies.publisher,franchises.name,collections.name,\
aggregated_rating,aggregated_rating_count,rating,rating_count,url,websites.url,websites.type,videos.video_id,videos.name,similar_games.name,dlcs.name,dlcs.first_release_date,dlcs.cover.image_id,expansions.name,expansions.first_release_date,expansions.cover.image_id,game_type";

    /// `tokenBody`: the client-credentials form (the secret only ever goes here).
    pub fn token_body(client_id: &str, secret: &str) -> Vec<u8> {
        format!(
            "client_id={}&client_secret={}&grant_type=client_credentials",
            crate::http::url_encode(client_id),
            crate::http::url_encode(secret)
        )
        .into_bytes()
    }

    pub fn endpoint(name: &str) -> String {
        format!("{BASE}/{name}")
    }

    /// `quote`: an Apicalypse string literal: control characters dropped, backslashes and quotes escaped.
    pub fn quote(s: &str) -> String {
        let kept: String = s.chars().filter(|&c| !kt::is_iso_control(c)).collect();
        format!("\"{}\"", kept.replace('\\', "\\\\").replace('"', "\\\""))
    }

    /// `cleanTerm`: no trademark signs, one space between words, at most 100 characters.
    pub fn clean_term(name: &str) -> String {
        let spaced: String = name.chars().map(|c| if "™®©".contains(c) { ' ' } else { c }).collect();
        let t = kt::collapse_ascii_space(&spaced);
        kt::take_utf16(crate::text::kt_trim(&t), 100).to_string()
    }

    fn uid_query(sources: &str, uids: &[String]) -> String {
        let list: Vec<String> = uids.iter().map(|u| quote(u)).collect();
        format!(
            "fields uid,game.name; where external_game_source = {sources} & uid = ({}); limit 500;",
            list.join(",")
        )
    }

    pub fn steam(app_ids: &[String]) -> String {
        uid_query("1", app_ids)
    }

    pub fn android(packages: &[String]) -> String {
        uid_query("15", packages)
    }

    pub fn psn(concept_ids: &[i64]) -> String {
        uid_query("36", &concept_ids.iter().map(i64::to_string).collect::<Vec<_>>())
    }

    /// `x360Uid`: the store GUID with the title id in hex (its low 32 bits).
    pub fn x360_uid(title_id: i64) -> String {
        format!("{X360_PREFIX}{:08x}", title_id & 0xFFFF_FFFF)
    }

    pub fn xbox(title_ids: &[i64]) -> String {
        uid_query("(11,31)", &title_ids.iter().map(|&t| x360_uid(t)).collect::<Vec<_>>())
    }

    /// `search`: automatic matching's search, [`ACCEPTED_TYPES`] only; `covers` adds the cover id; `details` asks for
    /// Discover's fields.
    pub fn search(name: &str, covers: bool, details: bool) -> String {
        search_types(name, covers, details, &ACCEPTED_TYPES)
    }

    /// `personSearch`: [`search`] for a search the person types, which also shows bundles ([`SEARCH_TYPES`]).
    pub fn person_search(name: &str, covers: bool, details: bool) -> String {
        search_types(name, covers, details, &SEARCH_TYPES)
    }

    fn search_types(name: &str, covers: bool, details: bool, accepted: &[i32]) -> String {
        let fields = if details {
            super::discover::FIELDS.to_string()
        } else {
            format!(
                "name,{}first_release_date,platforms",
                if covers { "cover.image_id," } else { "" }
            )
        };
        let types: Vec<String> = accepted.iter().map(i32::to_string).collect();
        format!(
            "search {}; fields {fields},game_type,parent_game,version_parent; where game_type = ({}); limit 10;",
            quote(&clean_term(name)),
            types.join(",")
        )
    }

    pub fn slug(slug: &str) -> String {
        format!("fields name; where slug = {}; limit 1;", quote(slug))
    }

    fn ids_list(ids: &[i64]) -> String {
        ids.iter().map(i64::to_string).collect::<Vec<_>>().join(",")
    }

    pub fn games(ids: &[i64]) -> String {
        format!(
            "fields {GAME_FIELDS}; where id = ({}); limit {};",
            ids_list(ids),
            ids.len().max(1)
        )
    }

    pub fn time_to_beat(ids: &[i64]) -> String {
        format!(
            "fields game_id,hastily,normally,completely,count; where game_id = ({}); limit {};",
            ids_list(ids),
            ids.len().max(1)
        )
    }
}

/// `IgdbRef`: an IGDB game as a person gives it: the number, or the slug of an `igdb.com/games/<slug>` address.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub enum IgdbRef {
    Id(i64),
    Slug(String),
}

/// `IgdbId`. `IgdbId.JS` is the page script (R3's).
pub mod igdb_id {
    use super::{IgdbRef, kt, kt_trim, lowercase, sgdb_id};

    pub const MAX_DIGITS: usize = 10;

    pub fn from_long(v: i64) -> Option<i64> {
        (1..=9_999_999_999).contains(&v).then_some(v)
    }

    /// `[a-z0-9][a-z0-9-]{0,99}`.
    pub fn valid_slug(s: &str) -> bool {
        let b = s.as_bytes();
        !b.is_empty()
            && b.len() <= 100
            && (b[0].is_ascii_lowercase() || b[0].is_ascii_digit())
            && b.iter()
                .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == b'-')
    }

    /// `parse`: digits (1 to 10), or an `igdb.com/games/<slug>` address (the slug lower-cased).
    pub fn parse(text: &str) -> Option<IgdbRef> {
        let t = kt_trim(text);
        if (1..=MAX_DIGITS).contains(&t.len()) && t.bytes().all(|c| c.is_ascii_digit()) {
            return kt::to_long_or_null(t).and_then(from_long).map(IgdbRef::Id);
        }
        let rest = sgdb_id::strip_site(t, "igdb.com/games/")?;
        let b = rest.as_bytes();
        let n = b
            .iter()
            .take_while(|c| c.is_ascii_alphanumeric() || **c == b'-')
            .count();
        if n == 0 || !b[0].is_ascii_alphanumeric() || n > 100 {
            return None;
        }
        let tail = &rest[n..];
        if !(tail.is_empty() || (tail.starts_with(['/', '?', '#']) && sgdb_id::dot_star(tail))) {
            return None;
        }
        Some(IgdbRef::Slug(lowercase(&rest[..n])))
    }

    pub fn search_url(name: &str) -> String {
        format!(
            "https://www.igdb.com/search?type=1&q={}",
            kt::url_encode_path(&super::api::clean_term(name))
        )
    }
}

/// `IgdbExternal`: a row of `external_games`: `uid` on the store and the IGDB game it belongs to.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbExternal {
    pub uid: String,
    pub game_id: i64,
    pub name: Option<String>,
}

/// `IgdbCandidate`: one search hit with what the tie rules look at. `type_` is `game_type` (0 when absent).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbCandidate {
    pub id: i64,
    pub name: String,
    pub year: Option<i32>,
    /// In the answer's order, without repeats (Kotlin's `toSet()`).
    pub platforms: Vec<i32>,
    pub type_: i32,
    pub dated: bool,
    pub cover_id: Option<String>,
}

/// `IgdbTtb`: time to beat in seconds (main story, main + extras, everything) and how many players said.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct IgdbTtb {
    pub hastily: Option<i32>,
    pub normally: Option<i32>,
    pub completely: Option<i32>,
    pub count: Option<i32>,
}

/// `IgdbParse`: the answers. Each is `None` when the answer is not a JSON list (serde reads it; org.json is laxer).
pub mod parse {
    use super::*;

    fn array(body: &str) -> Option<Vec<Value>> {
        match serde_json::from_str::<Value>(body) {
            Ok(Value::Array(a)) => Some(a),
            _ => None,
        }
    }

    /// `long`: present, not null, and a number (`toLong`).
    pub(crate) fn long(o: &JsonObject, k: &str) -> Option<i64> {
        if o.has(k) && !o.is_null(k) {
            o.opt_number(k).map(|n| n.long_value())
        } else {
            None
        }
    }

    /// `external`: `external_games` rows (`fields uid,game.name`); `game` may also be a plain id.
    pub fn external(body: &str) -> Option<Vec<IgdbExternal>> {
        let a = array(body)?;
        Some(
            a.iter()
                .filter_map(|v| {
                    let o = v.as_object()?;
                    let uid = o.opt_str("uid")?.to_string();
                    let g = o.opt("game");
                    let id = match g {
                        Some(Value::Object(go)) => long(go, "id"),
                        Some(Value::Number(n)) => Some(crate::json::JNum::of(n).long_value()),
                        _ => None,
                    }?;
                    if id <= 0 {
                        return None;
                    }
                    let name = g
                        .and_then(Value::as_object)
                        .map(|go| go.opt_string("name"))
                        .filter(|n| !kt_is_blank(n));
                    Some(IgdbExternal { uid, game_id: id, name })
                })
                .collect(),
        )
    }

    /// `search`: search hits.
    pub fn search(body: &str) -> Option<Vec<IgdbCandidate>> {
        let a = array(body)?;
        Some(
            a.iter()
                .filter_map(|v| {
                    let o = v.as_object()?;
                    let id = long(o, "id").filter(|&i| i > 0)?;
                    let name = kt_trim(o.opt_str("name").unwrap_or("")).to_string();
                    if name.is_empty() {
                        return None;
                    }
                    let date = long(o, "first_release_date");
                    let platforms = o
                        .opt_array("platforms")
                        .map(|p| {
                            let mut out: Vec<i32> = Vec::new();
                            for x in (0..p.len()).map(|i| p.opt_int_or(i, -1)).filter(|&x| x >= 0) {
                                if !out.contains(&x) {
                                    out.push(x);
                                }
                            }
                            out
                        })
                        .unwrap_or_default();
                    let type_ = match o.opt("game_type") {
                        Some(Value::Number(n)) => crate::json::JNum::of(n).int_value(),
                        Some(Value::Object(t)) => t.opt_int_or("id", 0),
                        _ => 0,
                    };
                    Some(IgdbCandidate {
                        id,
                        name,
                        year: date.and_then(utc_year),
                        platforms,
                        type_,
                        dated: date.is_some(),
                        cover_id: super::meta::cover_id(o),
                    })
                })
                .collect(),
        )
    }

    /// `games`: the rows as they came (objects with an `id` above 0).
    pub fn games(body: &str) -> Option<Vec<JsonObject>> {
        let a = array(body)?;
        Some(
            a.into_iter()
                .filter_map(|v| match v {
                    Value::Object(o) if o.opt_long_or("id", 0) > 0 => Some(o),
                    _ => None,
                })
                .collect(),
        )
    }

    /// `timeToBeat`: `game_time_to_beats` by game id (a later row for the same id wins).
    pub fn time_to_beat(body: &str) -> Option<HashMap<i64, IgdbTtb>> {
        let a = array(body)?;
        let mut out = HashMap::new();
        for v in &a {
            let Some(o) = v.as_object() else { continue };
            let Some(id) = long(o, "game_id") else { continue };
            let sec = |k: &str| o.opt_number(k).map(|n| n.int_value()).filter(|&s| s > 0);
            out.insert(
                id,
                IgdbTtb {
                    hastily: sec("hastily"),
                    normally: sec("normally"),
                    completely: sec("completely"),
                    count: o.opt_number("count").map(|n| n.int_value()),
                },
            );
        }
        Some(out)
    }

    /// `slug`: the first row's id and name.
    pub fn slug(body: &str) -> Option<(i64, Option<String>)> {
        let a = array(body)?;
        let o = a.first()?.as_object()?;
        let id = long(o, "id").filter(|&i| i > 0)?;
        Some((id, o.opt_str("name").filter(|n| !kt_is_blank(n)).map(str::to_string)))
    }
}

/// `IgdbPlatforms`: our platform ids to IGDB's (`/v4/platforms`, looked up once and kept here).
pub mod platforms {
    use std::collections::BTreeSet;

    pub const ANDROID: i32 = 34;

    fn map(p: &str) -> &'static [i32] {
        match p {
            "ps5" => &[167],
            "ps4" => &[48],
            "switch2" => &[508],
            "switch" => &[130],
            "nintendo3ds" => &[37, 137],
            "xbox" => &[49, 169, 12],
            "ea" | "pc" | "steam" | "deck" => &[6],
            "mac" => &[14],
            "android" => &[ANDROID],
            _ => &[],
        }
    }

    /// `idsFor`.
    pub fn ids_for<'a>(platforms: impl IntoIterator<Item = &'a str>) -> BTreeSet<i32> {
        platforms.into_iter().flat_map(|p| map(p).iter().copied()).collect()
    }

    /// `NAMES`: short names of the platforms IGDB release dates are shown for, in the Kotlin map's order.
    pub const NAMES: [(i32, &str); 34] = [
        (3, "Linux"),
        (4, "N64"),
        (5, "Wii"),
        (6, "PC"),
        (7, "PS1"),
        (8, "PS2"),
        (9, "PS3"),
        (11, "Xbox"),
        (12, "Xbox 360"),
        (13, "DOS"),
        (14, "Mac"),
        (18, "NES"),
        (19, "SNES"),
        (20, "DS"),
        (21, "GameCube"),
        (22, "GBC"),
        (23, "Dreamcast"),
        (24, "GBA"),
        (29, "Mega Drive"),
        (33, "Game Boy"),
        (34, "Android"),
        (35, "Game Gear"),
        (37, "3DS"),
        (38, "PSP"),
        (39, "iOS"),
        (41, "Wii U"),
        (46, "Vita"),
        (48, "PS4"),
        (49, "Xbox One"),
        (130, "Switch"),
        (137, "New 3DS"),
        (167, "PS5"),
        (169, "Xbox Series X|S"),
        (508, "Switch 2"),
    ];

    /// `NAMES[id]`.
    pub fn name(id: i32) -> Option<&'static str> {
        NAMES.iter().find(|(i, _)| *i == id).map(|(_, n)| *n)
    }

    /// The ids of [`NAMES`].
    pub fn ids() -> impl Iterator<Item = i32> {
        NAMES.iter().map(|(i, _)| *i)
    }
}

/// `IgdbConfidence`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum IgdbConfidence {
    Exact,
    Near,
    Ambiguous,
    None,
}

impl IgdbConfidence {
    pub fn name(self) -> &'static str {
        match self {
            IgdbConfidence::Exact => "EXACT",
            IgdbConfidence::Near => "NEAR",
            IgdbConfidence::Ambiguous => "AMBIGUOUS",
            IgdbConfidence::None => "NONE",
        }
    }
}

/// `IgdbMatchResult`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbMatchResult {
    pub game: Option<IgdbCandidate>,
    pub confidence: IgdbConfidence,
}

/// `IgdbMatch`: matching with SteamGridDB's never-guess rules; only accepted game types count; several at the best level
/// are narrowed by year, platform overlap, main game, then dated.
pub mod igdb_match {
    use super::*;

    pub fn choose(
        name: &str,
        year: Option<i32>,
        platform_ids: &BTreeSet<i32>,
        candidates: &[IgdbCandidate],
    ) -> IgdbMatchResult {
        let mut c: Vec<&IgdbCandidate> = Vec::new();
        for x in candidates.iter().filter(|x| api::ACCEPTED_TYPES.contains(&x.type_)) {
            if !c.iter().any(|y| y.id == x.id) {
                c.push(x);
            }
        }
        let none = |conf| IgdbMatchResult {
            game: None,
            confidence: conf,
        };
        let n = matching::normalise(name);
        if n.is_empty() {
            return none(IgdbConfidence::None);
        }
        let level = |pred: &dyn Fn(&IgdbCandidate) -> bool, conf| -> Option<IgdbMatchResult> {
            let hits: Vec<&IgdbCandidate> = c.iter().copied().filter(|x| pred(x)).collect();
            if hits.is_empty() {
                return None;
            }
            let h = narrow(hits, year, platform_ids);
            Some(if h.len() == 1 {
                IgdbMatchResult {
                    game: Some(h[0].clone()),
                    confidence: conf,
                }
            } else {
                none(IgdbConfidence::Ambiguous)
            })
        };
        if let Some(r) = level(&|x| matching::normalise(&x.name) == n, IgdbConfidence::Exact) {
            return r;
        }
        let l = matching::loose(name);
        if !l.is_empty()
            && let Some(r) = level(&|x| matching::loose(&x.name) == l, IgdbConfidence::Near)
        {
            return r;
        }
        none(IgdbConfidence::None)
    }

    /// Several hits at one level, narrowed step by step, each step only when it leaves at least one.
    fn narrow<'a>(
        hits: Vec<&'a IgdbCandidate>,
        year: Option<i32>,
        platform_ids: &BTreeSet<i32>,
    ) -> Vec<&'a IgdbCandidate> {
        let mut h = hits;
        let mut step = |keep: &dyn Fn(&IgdbCandidate) -> bool| {
            if h.len() > 1 {
                let k: Vec<&IgdbCandidate> = h.iter().copied().filter(|x| keep(x)).collect();
                if !k.is_empty() {
                    h = k;
                }
            }
        };
        if let Some(y) = year {
            step(&|x| x.year == Some(y));
        }
        if !platform_ids.is_empty() {
            step(&|x| x.platforms.iter().any(|p| platform_ids.contains(p)));
        }
        step(&|x| x.type_ == 0);
        step(&|x| x.dated);
        h
    }

    /// `single`: the one IGDB game an external id points to, or `None` when none or several.
    pub fn single(rows: &[IgdbExternal]) -> Option<&IgdbExternal> {
        let mut seen: Vec<&IgdbExternal> = Vec::new();
        for r in rows {
            if !seen.iter().any(|s| s.game_id == r.game_id) {
                seen.push(r);
            }
        }
        if seen.len() == 1 { Some(seen[0]) } else { None }
    }
}
