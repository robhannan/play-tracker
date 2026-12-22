//! `igdb/Discover.kt`: Discover's catalogue cache (shelves fetched in separate bounded batches, a popularity history) and
//! the offline ranking by the person's own ratings. The user's ratings stay local: only game ids and public developer
//! names enter catalogue queries. `Discovery.choice` builds R3's `WantToPlay(info.name, true, id, cover, year)`.

use crate::report::want_to_play::WantToPlay;
use std::collections::BTreeSet;

use super::meta::{self, IgdbInfo, is_image_id};
use super::{api, igdb_id, parse};
use crate::json::{JsonObject, OrgJson, Value, org_json_string, utf16_len};
use crate::kt;
use crate::prefs::GamePrefs;
use crate::text::{cmp_utf16, kt_is_blank};
use crate::zone::LocalDate;

use crate::report::want_to_play::MAX_TITLE;
pub const RESERVE_BYTES: i64 = 90_000;
pub const FIELDS: &str = "name,cover.image_id,screenshots.image_id,first_release_date,platforms,release_dates.platform,release_dates.date,genres.name,themes.name,\
involved_companies.company.name,involved_companies.developer,franchises.name,collections.name,rating,rating_count,aggregated_rating,summary,url";

/// `Taste`: a game the person rated, with what it says about them.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Taste {
    pub info: IgdbInfo,
    pub prefs: GamePrefs,
}

impl Taste {
    pub fn weight(&self) -> i32 {
        if self.prefs.favourite {
            4
        } else {
            match self.prefs.rating {
                5 => 3,
                4 => 2,
                1..=2 => -2,
                _ => 0,
            }
        }
    }

    pub fn affinity(&self, game: &Discovery) -> i32 {
        let other = &game.info;
        let count = |a: &[String], b: &[String]| a.iter().filter(|x| b.contains(x)).count() as i32;
        (if self.info.similar.iter().any(|s| s.id == game.id) {
            12
        } else {
            0
        }) + (if self.info.series.iter().any(|s| other.series.contains(s)) {
            9
        } else {
            0
        }) + (if self.info.developers.iter().any(|d| other.developers.contains(d)) {
            6
        } else {
            0
        }) + count(&self.info.genres, &other.genres) * 2
            + count(&self.info.themes, &other.themes)
    }
}

/// `Discovery`: a catalogue game. `platforms` are the ones available to the person, `releases` all of its own.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Discovery {
    pub id: i64,
    pub info: IgdbInfo,
    pub cover: Option<String>,
    pub backdrop: Option<String>,
    pub platforms: Vec<i32>,
    pub releases: Vec<i32>,
}

impl Discovery {
    pub fn choice(&self) -> WantToPlay {
        WantToPlay {
            title: self.info.name.clone(),
            add: true,
            igdb_id: Some(self.id),
            cover_id: self.cover.clone(),
            year: self.release_year(),
        }
    }

    pub fn score(&self) -> Option<i32> {
        self.info.critic_score.or(self.info.user_score)
    }

    /// The release year `choice` gives `WantToPlay`.
    pub fn release_year(&self) -> Option<i32> {
        self.info.release_date().map(|d| d.year)
    }
}

/// `Suggestion`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Suggestion {
    pub game: Discovery,
    pub reason: Option<Taste>,
    pub points: i32,
}

fn obj<'a>(o: &'a mut JsonObject, k: &str) -> &'a mut JsonObject {
    if !matches!(o.get(k), Some(Value::Object(_))) {
        o.insert(k.into(), Value::Object(JsonObject::new()));
    }
    o.get_mut(k).and_then(Value::as_object_mut).expect("just made")
}

/// `refresh`: the shelves of `day` (UTC), each fetched once a day and kept when a later one fails; `cache.day` is set when
/// every part succeeded. `ask(endpoint, query)` is one IGDB request (`None` when it failed).
pub fn refresh(
    cache: &mut JsonObject,
    day: LocalDate,
    platforms: &BTreeSet<i32>,
    tastes: &[Taste],
    ask: &mut dyn FnMut(&str, &str) -> Option<String>,
) {
    let today = day.to_string();
    let start = day.epoch_day() * 86_400;
    if cache.opt_string("day") == today {
        return;
    }
    let mut common = "game_type = (0,4,8,9) & version_parent = null & cover != null".to_string();
    if !platforms.is_empty() {
        let p: Vec<String> = platforms.iter().map(i32::to_string).collect();
        common.push_str(&format!(" & platforms = ({})", p.join(",")));
    }
    obj(cache, "feeds");
    let mut complete = true;
    let has_today = obj(cache, "history").has(today.as_str());
    if !has_today {
        let chart = ask(
            "popularity_primitives",
            "fields game_id,value; where popularity_type = 1; sort value desc; limit 100;",
        )
        .and_then(|b| serde_json::from_str::<Value>(&b).ok())
        .and_then(|v| v.as_array().cloned());
        let mut ids: Vec<i64> = Vec::new();
        for v in chart.unwrap_or_default() {
            let Some(id) = v.as_object().and_then(|o| igdb_id::from_long(o.opt_long("game_id"))) else {
                continue;
            };
            if !ids.contains(&id) && ids.len() < 100 {
                ids.push(id);
            }
        }
        if ids.is_empty() {
            complete = false;
        } else {
            obj(cache, "history").insert(today.clone(), Value::Array(ids.into_iter().map(Value::from).collect()));
        }
    }
    let cutoff = day.plus_days(-31).to_string();
    obj(cache, "history").retain(|k, _| cmp_utf16(k, &cutoff) != std::cmp::Ordering::Less);
    let popular = ranks(cache, day);
    if !popular.is_empty() {
        let ids: Vec<String> = popular.iter().take(32).map(|(id, _)| id.to_string()).collect();
        complete &= fetch(
            cache,
            (&today, &common),
            "popular",
            &format!("id = ({})", ids.join(",")),
            32,
            "",
            ask,
        );
    }
    complete &= fetch(
        cache,
        (&today, &common),
        "recent",
        &format!(
            "first_release_date >= {} & first_release_date < {}",
            start - 29 * 86_400,
            start + 86_400
        ),
        18,
        "sort total_rating_count desc;",
        ask,
    );
    complete &= fetch(
        cache,
        (&today, &common),
        "soon",
        &format!(
            "first_release_date >= {} & first_release_date < {}",
            start + 86_400,
            start + 181 * 86_400
        ),
        18,
        "sort hypes desc;",
        ask,
    );
    let mut liked: Vec<&Taste> = tastes.iter().filter(|t| t.weight() > 0).collect();
    liked.sort_by_key(|t| std::cmp::Reverse(t.weight()));
    let mut related: Vec<(i64, usize)> = Vec::new();
    for s in liked.iter().flat_map(|t| &t.info.similar) {
        match related.iter_mut().find(|(id, _)| *id == s.id) {
            Some(e) => e.1 += 1,
            None => related.push((s.id, 1)),
        }
    }
    related.sort_by_key(|&(_, n)| std::cmp::Reverse(n));
    related.truncate(32);
    if !related.is_empty() {
        let ids: Vec<String> = related.iter().map(|(id, _)| id.to_string()).collect();
        complete &= fetch(
            cache,
            (&today, &common),
            "similar",
            &format!("id = ({})", ids.join(",")),
            32,
            "",
            ask,
        );
    }
    let mut studios: Vec<&String> = Vec::new();
    for d in liked.iter().flat_map(|t| &t.info.developers) {
        if !studios.contains(&d) {
            studios.push(d);
        }
    }
    studios.truncate(6);
    if !studios.is_empty() {
        let names: Vec<String> = studios.iter().map(|s| api::quote(s)).collect();
        complete &= fetch(
            cache,
            (&today, &common),
            "studio",
            &format!("involved_companies.company.name = ({})", names.join(",")),
            16,
            "sort rating_count desc;",
            ask,
        );
    }
    complete &= fetch(
        cache,
        (&today, &common),
        "gems",
        &format!("rating >= 80 & rating_count >= 10 & rating_count < 100 & first_release_date <= {start}"),
        14,
        "sort rating desc;",
        ask,
    );
    if complete {
        cache.insert("day".into(), today.into());
    }
}

/// One shelf: fetched unless it is already today's; false when the request failed. `(today, common)`: the day and the
/// platform filter every shelf shares.
fn fetch(
    cache: &mut JsonObject,
    (today, common): (&str, &str),
    key: &str,
    where_: &str,
    limit: usize,
    sort: &str,
    ask: &mut dyn FnMut(&str, &str) -> Option<String>,
) -> bool {
    let feeds = obj(cache, "feeds");
    if feeds.opt_object(key).map(|f| f.opt_string("day")).as_deref() == Some(today) {
        return true;
    }
    let query = format!("fields {FIELDS}; where {common} & {where_}; {sort} limit {limit};");
    let Some(rows) = ask("games", &query).and_then(|b| parse::games(&b)) else {
        return false;
    };
    let items: Vec<Value> = rows.iter().take(limit).map(|g| Value::Object(trim(g))).collect();
    let mut f = JsonObject::new();
    f.insert("day".into(), today.into());
    f.insert("items".into(), Value::Array(items));
    feeds.insert(key.into(), Value::Object(f));
    true
}

/// `ranks`: the popularity chart of `day`: id to place (1 first), in chart order; a repeated id keeps its first place in
/// the order and its last rank (Kotlin's `associate`).
pub fn ranks(cache: &JsonObject, day: LocalDate) -> Vec<(i64, i32)> {
    let Some(ids) = cache.opt_object("history").and_then(|h| h.opt_array(&day.to_string())) else {
        return Vec::new();
    };
    let mut out: Vec<(i64, i32)> = Vec::new();
    for i in 0..ids.len() {
        let id = ids.opt_long(i);
        let rank = i as i32 + 1;
        match out.iter_mut().find(|(x, _)| *x == id) {
            Some(e) => e.1 = rank,
            None => out.push((id, rank)),
        }
    }
    out
}

/// The JVM's `HashMap` iteration order of a few string keys (`JSONObject.keys()` on the server): by bucket in a table of
/// 16, ties by name. The six shelf names come out `studio`, `similar`, `gems`, `popular`, `recent`, `soon`; Android's
/// `JSONObject` keeps insertion order instead.
fn jvm_key_order(a: &str, b: &str) -> std::cmp::Ordering {
    fn bucket(s: &str) -> u32 {
        let h = s
            .encode_utf16()
            .fold(0_i32, |h, c| h.wrapping_mul(31).wrapping_add(i32::from(c))) as u32;
        (h ^ (h >> 16)) & 15
    }
    bucket(a).cmp(&bucket(b)).then_with(|| a.cmp(b))
}

/// `games`: every cached game, the newest shelves first, each once (the first copy kept), on the person's platforms.
pub fn games(cache: &JsonObject, platforms: &BTreeSet<i32>) -> Vec<Discovery> {
    let Some(feeds) = cache.opt_object("feeds") else {
        return Vec::new();
    };
    let mut keys: Vec<&String> = feeds.keys().collect();
    keys.sort_by(|a, b| jvm_key_order(a, b));
    let day = |k: &str| feeds.opt_object(k).map(|f| f.opt_string("day"));
    // sortedByDescending: stable, null days last
    keys.sort_by_key(|k| std::cmp::Reverse(day(k)));
    let mut out: Vec<Discovery> = Vec::new();
    for k in keys {
        let Some(items) = feeds.opt_object(k).and_then(|f| f.opt_array("items")) else {
            continue;
        };
        for row in items.iter().filter_map(Value::as_object) {
            if let Some(d) = game(row, platforms)
                && !out.iter().any(|x| x.id == d.id)
            {
                out.push(d);
            }
        }
    }
    out
}

/// `searchResults`: a search answer (Discover's fields) as cards, at most 10 rows read.
pub fn search_results(body: &str) -> Option<Vec<Discovery>> {
    let rows = parse::games(body)?;
    let mut out: Vec<Discovery> = Vec::new();
    for g in rows.iter().take(10) {
        if let Some(d) = game(&trim(g), &BTreeSet::new())
            && !out.iter().any(|x| x.id == d.id)
        {
            out.push(d);
        }
    }
    Some(out)
}

fn trim(g: &JsonObject) -> JsonObject {
    let mut m = meta::trim(g, None);
    let shot = g
        .opt_array("screenshots")
        .and_then(|a| a.first())
        .and_then(Value::as_object)
        .map(|s| s.opt_string("image_id"));
    m.insert("id".into(), g.opt_long("id").into());
    if let Some(c) = meta::cover_id(g) {
        m.insert("cover".into(), c.into());
    }
    if let Some(s) = shot.filter(|s| is_image_id(s)) {
        m.insert("shot".into(), s.into());
    }
    if let Some(p) = g.opt_array("platforms") {
        m.insert("platforms".into(), Value::Array(p.clone()));
    }
    m
}

fn game(row: &JsonObject, platforms: &BTreeSet<i32>) -> Option<Discovery> {
    let id = igdb_id::from_long(row.opt_long("id"))?;
    let info = meta::parse(Some(&org_json_string(&Value::Object(row.clone()))))?;
    if kt_is_blank(&info.name) || utf16_len(&info.name) > MAX_TITLE || info.name.chars().any(kt::is_iso_control) {
        return None;
    }
    let mut releases: Vec<i32> = Vec::new();
    if let Some(ids) = row.opt_array("platforms") {
        for i in 0..ids.len() {
            let p = ids.opt_int(i);
            if !releases.contains(&p) {
                releases.push(p);
            }
        }
    }
    let available: Vec<i32> = releases
        .iter()
        .copied()
        .filter(|p| platforms.is_empty() || platforms.contains(p))
        .collect();
    if !platforms.is_empty() && available.is_empty() {
        return None;
    }
    let release = info
        .releases
        .iter()
        .find(|(p, _)| available.contains(p))
        .map(|&(_, t)| t)
        .or(info.released);
    if release.is_some_and(|r| !(-2_208_988_800..=32_503_680_000).contains(&r)) {
        return None;
    }
    Some(Discovery {
        id,
        cover: Some(row.opt_string("cover")).filter(|c| is_image_id(c)),
        backdrop: Some(row.opt_string("shot")).filter(|c| is_image_id(c)),
        platforms: available,
        releases,
        info: IgdbInfo {
            released: release,
            ..info
        },
    })
}

/// `rank`: each game's points from every taste (weight times affinity) plus its score's distance from 70 / 5; the best
/// taste is the reason. Highest first (stable).
pub fn rank(games: &[Discovery], tastes: &[Taste]) -> Vec<Suggestion> {
    let mut out: Vec<Suggestion> = games
        .iter()
        .map(|game| {
            let mut best = 0;
            let mut reason: Option<&Taste> = None;
            let mut total = 0;
            for taste in tastes {
                let points = taste.weight() * taste.affinity(game);
                total += points;
                if points > best {
                    best = points;
                    reason = Some(taste);
                }
            }
            Suggestion {
                game: game.clone(),
                reason: reason.cloned(),
                points: total + (game.score().unwrap_or(70) - 70) / 5,
            }
        })
        .collect();
    out.sort_by_key(|s| std::cmp::Reverse(s.points));
    out
}
