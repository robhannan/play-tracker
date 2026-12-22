//! `igdb/IgdbMeta.kt`: trimming IGDB's answer for one game to what the page uses (short keys, capped lists and text, about
//! 1 to 2 KB), and reading it back. URLs are kept only when they are http(s) addresses.

use super::{IgdbTtb, platforms};
use crate::json::{JsonObject, OrgJson, Value, utf16_len};
use crate::kt;
use crate::text::{is_kt_whitespace, kt_is_blank, kt_trim, kt_trim_end};
use crate::zone::LocalDate;

/// `IgdbRelated`: a similar game, DLC or expansion. `released` (epoch seconds) and `cover` (an image id) for add-ons only.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbRelated {
    pub id: i64,
    pub name: String,
    pub released: Option<i64>,
    pub cover: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbTrailer {
    pub video_id: String,
    pub name: String,
}

/// `IgdbInfo`: what the page shows of one IGDB game, read back from `igdb_meta`. Every part may be missing.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbInfo {
    pub name: String,
    pub summary: Option<String>,
    /// First release date, UTC epoch seconds.
    pub released: Option<i64>,
    /// Release date per IGDB platform id (the earliest each), by date.
    pub releases: Vec<(i32, i64)>,
    pub genres: Vec<String>,
    pub themes: Vec<String>,
    pub modes: Vec<String>,
    pub perspectives: Vec<String>,
    pub developers: Vec<String>,
    pub publishers: Vec<String>,
    pub series: Vec<String>,
    pub critic_score: Option<i32>,
    pub critic_count: Option<i32>,
    pub user_score: Option<i32>,
    pub user_count: Option<i32>,
    pub igdb_url: Option<String>,
    pub official_url: Option<String>,
    pub steam_url: Option<String>,
    pub wiki_url: Option<String>,
    pub trailers: Vec<IgdbTrailer>,
    pub similar: Vec<IgdbRelated>,
    pub addons: Vec<IgdbRelated>,
    pub ttb: Option<IgdbTtb>,
}

impl IgdbInfo {
    /// `hasContent`: anything to show besides a name.
    pub fn has_content(&self) -> bool {
        self.summary.is_some()
            || self.released.is_some()
            || !self.genres.is_empty()
            || !self.themes.is_empty()
            || !self.modes.is_empty()
            || !self.perspectives.is_empty()
            || !self.developers.is_empty()
            || !self.publishers.is_empty()
            || !self.series.is_empty()
            || self.critic_score.is_some()
            || self.user_score.is_some()
            || self.ttb.is_some()
            || self.igdb_url.is_some()
            || self.official_url.is_some()
            || self.steam_url.is_some()
            || self.wiki_url.is_some()
            || !self.trailers.is_empty()
            || !self.similar.is_empty()
            || !self.addons.is_empty()
    }

    /// `releaseDate`: the UTC date of `released`.
    pub fn release_date(&self) -> Option<LocalDate> {
        self.released.map(utc_date)
    }
}

/// `IgdbBrief`: the two columns of `igdb_meta` the Games list reads: genre names and the first release date.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbBrief {
    pub genres: Vec<String>,
    pub released: Option<String>,
}

pub const VERSION: i64 = 3;
pub const MAX_SUMMARY: usize = 1200;
const MAX_NAME: usize = 90;
const MAX_URL: usize = 300;

fn utc_date(epoch: i64) -> LocalDate {
    LocalDate::of_epoch_day(epoch.div_euclid(86_400))
}

/// `imageId`: `[A-Za-z0-9_-]{1,64}`.
pub fn is_image_id(s: &str) -> bool {
    (1..=64).contains(&s.len()) && s.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_' || c == b'-')
}

/// `coverId`: the game's `cover.image_id`, when it looks like one.
pub fn cover_id(game: &JsonObject) -> Option<String> {
    game.opt_object("cover")?
        .opt_str("image_id")
        .filter(|s| is_image_id(s))
        .map(str::to_string)
}

/// `clip`: at most `n` UTF-16 units, an ellipsis replacing the end.
fn clip(s: &str, n: usize) -> String {
    if utf16_len(s) <= n {
        s.to_string()
    } else {
        format!("{}…", kt_trim_end(kt::take_utf16(s, n - 1)))
    }
}

fn names(o: &JsonObject, key: &str, max: usize, sub: Option<&str>) -> Vec<String> {
    let Some(a) = o.opt_array(key) else { return Vec::new() };
    let mut out: Vec<String> = Vec::new();
    for item in a {
        let n = item.as_object().and_then(|it| match sub {
            None => Some(it.opt_string("name")),
            Some(s) => it.opt_object(s).map(|x| x.opt_string("name")),
        });
        if let Some(n) = n {
            let t = kt_trim(&n);
            if !t.is_empty() {
                let c = clip(t, MAX_NAME);
                if !out.contains(&c) {
                    out.push(c);
                }
            }
        }
        if out.len() >= max {
            break;
        }
    }
    out
}

fn related(o: &JsonObject, key: &str) -> Vec<IgdbRelated> {
    let Some(a) = o.opt_array(key) else { return Vec::new() };
    a.iter()
        .filter_map(|v| {
            let r = v.as_object()?;
            let id = r.opt_long_or("id", 0);
            let n = kt_trim(&r.opt_string("name")).to_string();
            let released = r
                .opt_number("first_release_date")
                .map(|x| x.long_value())
                .filter(|&x| x > 0);
            (id > 0 && !n.is_empty()).then(|| IgdbRelated {
                id,
                name: clip(&n, MAX_NAME),
                released,
                cover: cover_id(r),
            })
        })
        .collect()
}

fn url(s: &str) -> Option<String> {
    let t = kt_trim(s);
    (utf16_len(t) <= MAX_URL
        && (t.starts_with("https://") || t.starts_with("http://"))
        && !t
            .chars()
            .any(|c| is_kt_whitespace(c) || c == '"' || c == '<' || c == '>'))
    .then(|| t.to_string())
}

/// `Math.round(x).toInt()` for 0 to 100: half up.
fn round_half_up(x: f64) -> i32 {
    let f = x.floor();
    (if x - f >= 0.5 { f + 1.0 } else { f }) as i32
}

fn score(o: &JsonObject, k: &str) -> Option<i32> {
    let d = o.opt_number(k)?.double_value();
    (0.0..=100.0).contains(&d).then(|| round_half_up(d))
}

fn count(o: &JsonObject, k: &str) -> Option<i32> {
    o.opt_number(k).map(|n| n.int_value()).filter(|&c| c > 0)
}

/// `[A-Za-z0-9_-]{5,20}`.
fn is_video_id(s: &str) -> bool {
    (5..=20).contains(&s.len()) && s.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_' || c == b'-')
}

fn strs(v: Vec<String>) -> Value {
    Value::Array(v.into_iter().map(Value::from).collect())
}

/// `trim`: `g` is one element of the `games` answer, `ttb` the game's time to beat if there is one.
pub fn trim(g: &JsonObject, ttb: Option<&IgdbTtb>) -> JsonObject {
    let mut o = JsonObject::new();
    o.insert("v".into(), VERSION.into());
    if let Some(n) = g.opt_str("name").map(kt_trim).filter(|n| !n.is_empty()) {
        o.insert("n".into(), clip(n, MAX_NAME).into());
    }
    if let Some(s) = g.opt_str("summary") {
        let s = kt::collapse_ascii_space(s);
        let s = kt_trim(&s);
        if !s.is_empty() {
            o.insert("s".into(), clip(s, MAX_SUMMARY).into());
        }
    }
    if let Some(r) = g.opt_number("first_release_date") {
        o.insert("r".into(), r.long_value().into());
    }
    // The earliest release date per platform, at most 12 platforms, in date order.
    let mut per: Vec<(i32, i64)> = Vec::new();
    if let Some(a) = g.opt_array("release_dates") {
        for v in a {
            let Some(d) = v.as_object() else { continue };
            let p = d.opt_int_or("platform", -1);
            let Some(t) = d.opt_number("date").map(|x| x.long_value()) else {
                continue;
            };
            if p < 0 || platforms::name(p).is_none() {
                continue;
            }
            match per.iter_mut().find(|(q, _)| *q == p) {
                Some(e) if t < e.1 => e.1 = t,
                Some(_) => {}
                None => per.push((p, t)),
            }
        }
    }
    if !per.is_empty() {
        per.sort_by_key(|&(_, t)| t);
        let rd: Vec<Value> = per
            .iter()
            .take(12)
            .map(|&(p, t)| Value::Array(vec![p.into(), t.into()]))
            .collect();
        o.insert("rd".into(), Value::Array(rd));
    }
    let list = |o: &mut JsonObject, k: &str, v: Vec<String>| {
        if !v.is_empty() {
            o.insert(k.into(), strs(v));
        }
    };
    list(&mut o, "g", names(g, "genres", 6, None));
    list(&mut o, "t", names(g, "themes", 6, None));
    list(&mut o, "m", names(g, "game_modes", 6, None));
    list(&mut o, "pp", names(g, "player_perspectives", 4, None));
    let (mut dev, mut publ): (Vec<String>, Vec<String>) = (Vec::new(), Vec::new());
    if let Some(a) = g.opt_array("involved_companies") {
        for v in a {
            let Some(c) = v.as_object() else { continue };
            let n = c
                .opt_object("company")
                .map(|x| x.opt_string("name"))
                .unwrap_or_default();
            let n = kt_trim(&n);
            if n.is_empty() {
                continue;
            }
            let n = clip(n, MAX_NAME);
            if c.opt_boolean_or("developer", false) && dev.len() < 4 && !dev.contains(&n) {
                dev.push(n.clone());
            }
            if c.opt_boolean_or("publisher", false) && publ.len() < 4 && !publ.contains(&n) {
                publ.push(n);
            }
        }
    }
    list(&mut o, "dev", dev);
    list(&mut o, "pub", publ);
    let mut fr: Vec<String> = Vec::new();
    for n in names(g, "franchises", 3, None)
        .into_iter()
        .chain(names(g, "collections", 3, None))
    {
        if !fr.contains(&n) {
            fr.push(n);
        }
    }
    fr.truncate(3);
    list(&mut o, "fr", fr);
    let put_int = |o: &mut JsonObject, k: &str, v: Option<i32>| {
        if let Some(v) = v {
            o.insert(k.into(), v.into());
        }
    };
    put_int(&mut o, "ar", score(g, "aggregated_rating"));
    put_int(&mut o, "arc", count(g, "aggregated_rating_count"));
    put_int(&mut o, "ur", score(g, "rating"));
    put_int(&mut o, "urc", count(g, "rating_count"));
    if let Some(u) = url(&g.opt_string("url")).filter(|u| u.starts_with("https://www.igdb.com/")) {
        o.insert("u".into(), u.into());
    }
    // Websites by type (`/v4/website_types`): 1 official, 13 Steam, 3 Wikipedia.
    if let Some(a) = g.opt_array("websites") {
        let mut seen: Vec<i32> = Vec::new();
        for v in a {
            let Some(w) = v.as_object() else { continue };
            let key = match w.opt_int_or("type", -1) {
                1 => "wo",
                13 => "ws",
                3 => "ww",
                _ => continue,
            };
            let t = w.opt_int("type");
            if seen.contains(&t) {
                continue;
            }
            seen.push(t);
            if let Some(u) = url(&w.opt_string("url")) {
                o.insert(key.into(), u.into());
            }
        }
    }
    if let Some(a) = g.opt_array("videos") {
        let mut vs: Vec<Value> = Vec::new();
        for v in a {
            let Some(v) = v.as_object() else { continue };
            let id = v.opt_string("video_id");
            if !is_video_id(&id) || vs.len() >= 3 {
                continue;
            }
            let name = v.opt_string("name");
            let name = if kt_is_blank(&name) {
                "Trailer".to_string()
            } else {
                name
            };
            vs.push(Value::Array(vec![id.into(), clip(&name, 60).into()]));
        }
        if !vs.is_empty() {
            o.insert("yt".into(), Value::Array(vs));
        }
    }
    // Each is [id, name, released?, cover?]; a cover with no date keeps the date's place with a 0
    let pair = |r: &IgdbRelated| {
        let mut p: Vec<Value> = vec![r.id.into(), r.name.clone().into()];
        if r.released.is_some() || r.cover.is_some() {
            p.push(r.released.unwrap_or(0).into());
        }
        if let Some(c) = &r.cover {
            p.push(c.clone().into());
        }
        Value::Array(p)
    };
    let sim: Vec<IgdbRelated> = related(g, "similar_games").into_iter().take(8).collect();
    if !sim.is_empty() {
        o.insert("sim".into(), Value::Array(sim.iter().map(pair).collect()));
    }
    let mut dlc: Vec<IgdbRelated> = Vec::new();
    for r in related(g, "expansions").into_iter().chain(related(g, "dlcs")) {
        if !dlc.iter().any(|d| d.id == r.id) {
            dlc.push(r);
        }
    }
    dlc.truncate(20);
    if !dlc.is_empty() {
        o.insert("dlc".into(), Value::Array(dlc.iter().map(pair).collect()));
    }
    if let Some(t) = ttb
        && (t.hastily.is_some() || t.normally.is_some() || t.completely.is_some())
    {
        let mut x = JsonObject::new();
        for (k, v) in [("h", t.hastily), ("n", t.normally), ("c", t.completely), ("k", t.count)] {
            if let Some(v) = v {
                x.insert(k.into(), v.into());
            }
        }
        o.insert("ttb".into(), Value::Object(x));
    }
    o
}

fn strings(o: &JsonObject, k: &str) -> Vec<String> {
    o.opt_array(k)
        .map(|a| {
            (0..a.len())
                .map(|i| a.opt_string(i))
                .filter(|s| !s.is_empty())
                .collect()
        })
        .unwrap_or_default()
}

fn related_of(o: &JsonObject, k: &str) -> Vec<IgdbRelated> {
    let Some(a) = o.opt_array(k) else { return Vec::new() };
    a.iter()
        .filter_map(|v| {
            let p = v.as_array()?;
            let r = IgdbRelated {
                id: p.opt_long_or(0, 0),
                name: p.opt_string(1),
                released: Some(p.opt_long_or(2, 0)).filter(|&x| x > 0),
                cover: Some(p.opt_string(3)).filter(|s| is_image_id(s)),
            };
            (r.id > 0 && !r.name.is_empty()).then_some(r)
        })
        .collect()
}

/// `parse`: a stored JSON; `None` when it is not JSON or has no name (`{}`, IGDB had no such game).
pub fn parse(json: Option<&str>) -> Option<IgdbInfo> {
    let o = match serde_json::from_str::<Value>(json?) {
        Ok(Value::Object(o)) => o,
        _ => return None,
    };
    let name = o.opt_string("n");
    if name.is_empty() {
        return None;
    }
    let ttb = o.opt_object("ttb").map(|t| {
        let v = |k: &str| {
            if t.has(k) {
                Some(t.opt_int(k)).filter(|&x| x > 0)
            } else {
                None
            }
        };
        IgdbTtb {
            hastily: v("h"),
            normally: v("n"),
            completely: v("c"),
            count: v("k"),
        }
    });
    let i = |k: &str| if o.has(k) { Some(o.opt_int(k)) } else { None };
    let s = |k: &str| Some(o.opt_string(k)).filter(|x| !x.is_empty());
    let releases = o
        .opt_array("rd")
        .map(|a| {
            a.iter()
                .filter_map(|v| {
                    let p = v.as_array()?;
                    let r = (p.opt_int_or(0, -1), p.opt_long_or(1, 0));
                    (r.0 >= 0 && r.1 != 0).then_some(r)
                })
                .collect()
        })
        .unwrap_or_default();
    let trailers = o
        .opt_array("yt")
        .map(|a| {
            a.iter()
                .filter_map(|v| {
                    let p = v.as_array()?;
                    let t = IgdbTrailer {
                        video_id: p.opt_string(0),
                        name: p.opt_string(1),
                    };
                    (!t.video_id.is_empty()).then_some(t)
                })
                .collect()
        })
        .unwrap_or_default();
    Some(IgdbInfo {
        summary: s("s"),
        released: if o.has("r") { Some(o.opt_long("r")) } else { None },
        releases,
        genres: strings(&o, "g"),
        themes: strings(&o, "t"),
        modes: strings(&o, "m"),
        perspectives: strings(&o, "pp"),
        developers: strings(&o, "dev"),
        publishers: strings(&o, "pub"),
        series: strings(&o, "fr"),
        critic_score: i("ar"),
        critic_count: i("arc"),
        user_score: i("ur"),
        user_count: i("urc"),
        igdb_url: s("u"),
        official_url: s("wo"),
        steam_url: s("ws"),
        wiki_url: s("ww"),
        trailers,
        similar: related_of(&o, "sim"),
        addons: related_of(&o, "dlc"),
        ttb,
        name,
    })
}

/// `genresColumn`: the genre names joined with `|`; `None` when there are none.
pub fn genres_column(info: &JsonObject) -> Option<String> {
    let g = strings(info, "g");
    (!g.is_empty()).then(|| g.join("|"))
}

/// `releasedColumn`: the first release date as `YYYY-MM-DD` (UTC).
pub fn released_column(info: &JsonObject) -> Option<String> {
    info.has("r").then(|| utc_date(info.opt_long("r")).to_string())
}

pub fn brief(genres: Option<&str>, released: Option<&str>) -> IgdbBrief {
    IgdbBrief {
        genres: genres
            .map(|g| g.split('|').filter(|s| !s.is_empty()).map(str::to_string).collect())
            .unwrap_or_default(),
        released: released.filter(|r| utf16_len(r) == 10).map(str::to_string),
    }
}
