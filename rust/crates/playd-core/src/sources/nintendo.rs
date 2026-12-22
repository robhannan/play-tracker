//! `NintendoParse.kt`: Nintendo Parental Controls daily summaries.
//!
//! `dailySummaries[].players[].playedGames[]` (`meta.applicationId`, `meta.title`, `playingTime`); the older shape's
//! `devicePlayers`, `playedApps` and flat `applicationId`/`title` are read too. Dates are local dates in the zone sent and used
//! as given; games are summed across players. Time of no listed game (`miscTime`) is ignored. The unit is minutes
//! ([`UNIT_SECONDS`] = 1, the user's decision 2026-12-15); a game-day under one minute is not emitted.
//!
//! State: `{"days": {"<platform>|<date>": {"<applicationId>": minutes}}}`; only growth is emitted, a fall keeps the higher
//! value; days older than [`KEEP_DAYS`] are dropped.

use std::collections::HashMap;

use super::art_hint::{ArtCand, ArtHint, ArtSet, ArtShape};
use super::{BadResponse, Diff, bad, non_empty, obj, parse_object};
use crate::http::kt_to_int;
use crate::json::{JsonObject, OrgJson, Value};
use crate::model::{Kind, Observation};
use crate::text::{cmp_utf16, kt_trim, uppercase};
use crate::zone::{Instant, LocalDate, Zone};

pub const SOURCE: &str = "nintendo";
/// API time units per minute (minutes; 60 if the API turns out to report seconds).
pub const UNIT_SECONDS: i64 = 1;
pub const KEEP_DAYS: i64 = 120;

/// `NintendoPlay`: one game's play on one date, summed over the console's players, in the API's unit.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NintendoPlay {
    pub application_id: String,
    pub title: Option<String>,
    pub date: String,
    pub seconds: i64,
    pub image_uri: Option<String>,
}

/// `NintendoDevicePlays`: one console's plays and the platform it maps to.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NintendoDevicePlays {
    pub platform: String,
    pub plays: Vec<NintendoPlay>,
}

/// `platformOf`: `switch2` for platformGeneration P01 and newer, `switch` otherwise. (Kotlin's `toIntOrNull` also reads
/// non-ASCII decimal digits; Nintendo sends `P00`/`P01`.)
pub fn platform_of(generation: Option<&str>) -> &'static str {
    let Some(g) = generation else { return "switch" };
    let g = uppercase(kt_trim(g));
    let g = g.strip_prefix('P').unwrap_or(&g);
    match kt_to_int(g) {
        Some(n) if n >= 1 => "switch2",
        _ => "switch",
    }
}

fn root(body: &str) -> Result<JsonObject, BadResponse> {
    parse_object(body).ok_or_else(|| bad("not JSON"))
}

/// `parseDevices`: `ownedDevices[].device.{id, platformGeneration}` as (id, platform); devices without an id are skipped.
pub fn parse_devices(body: &str) -> Result<Vec<(String, &'static str)>, BadResponse> {
    let root = root(body)?;
    let arr = root
        .opt_array("ownedDevices")
        .or_else(|| root.opt_array("items"))
        .ok_or_else(|| bad("no ownedDevices array"))?;
    let mut out = Vec::new();
    for v in arr {
        let Some(o) = v.as_object() else { continue };
        let d = o.opt_object("device").unwrap_or(o);
        let id = non_empty(d.opt_string_or("id", "")).unwrap_or_else(|| o.opt_string_or("deviceId", ""));
        if id.is_empty() {
            continue;
        }
        out.push((id, platform_of(Some(&d.opt_string_or("platformGeneration", "")))));
    }
    Ok(out)
}

/// `^\d{4}-\d{2}-\d{2}$` (ASCII digits) and a real date.
fn valid_date(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() == 10
        && b.iter().enumerate().all(|(i, c)| {
            if i == 4 || i == 7 {
                *c == b'-'
            } else {
                c.is_ascii_digit()
            }
        })
        && LocalDate::parse(s).is_some()
}

/// `parseDaily`: plays per (date, game), in first-seen order; the last title and image seen for a game win.
pub fn parse_daily(body: &str) -> Result<Vec<NintendoPlay>, BadResponse> {
    let root = root(body)?;
    let days = root
        .opt_array("dailySummaries")
        .or_else(|| root.opt_array("items"))
        .ok_or_else(|| bad("no dailySummaries array"))?;
    let mut order: Vec<(String, String)> = Vec::new();
    let mut sums: HashMap<(String, String), i64> = HashMap::new();
    let mut titles: HashMap<String, String> = HashMap::new();
    let mut images: HashMap<String, String> = HashMap::new();
    let empty = Vec::new();
    for day in days {
        let Some(day) = day.as_object() else { continue };
        let date = day.opt_string_or("date", "");
        if !valid_date(&date) {
            continue;
        }
        let players = day
            .opt_array("players")
            .or_else(|| day.opt_array("devicePlayers"))
            .unwrap_or(&empty);
        for player in players {
            let Some(player) = player.as_object() else { continue };
            let Some(games) = player
                .opt_array("playedGames")
                .or_else(|| player.opt_array("playedApps"))
            else {
                continue;
            };
            for game in games {
                let Some(game) = game.as_object() else { continue };
                let meta = game.opt_object("meta");
                let id = meta
                    .and_then(|m| non_empty(m.opt_string_or("applicationId", "")))
                    .unwrap_or_else(|| game.opt_string_or("applicationId", ""));
                if id.is_empty() {
                    continue;
                }
                let Some(t) = game.opt_number("playingTime").map(|n| n.long_value()) else {
                    continue;
                };
                if t <= 0 {
                    continue;
                }
                let key = (date.clone(), id.clone());
                match sums.get_mut(&key) {
                    Some(s) => *s = s.wrapping_add(t),
                    None => {
                        sums.insert(key.clone(), t);
                        order.push(key);
                    }
                }
                let title = meta
                    .and_then(|m| non_empty(m.opt_string_or("title", "")))
                    .unwrap_or_else(|| game.opt_string_or("title", ""));
                if !title.is_empty() {
                    titles.insert(id.clone(), title);
                }
                if let Some(uri) = meta.and_then(|m| non_empty(m.opt_string_or("imageUri", ""))) {
                    images.insert(id, uri);
                }
            }
        }
    }
    Ok(order
        .into_iter()
        .map(|(date, app)| NintendoPlay {
            seconds: sums[&(date.clone(), app.clone())],
            title: titles.get(&app).cloned(),
            image_uri: images.get(&app).cloned(),
            application_id: app,
            date,
        })
        .collect())
}

/// `substringAfter('|')` (the whole string when there is none) and `substringBefore('|')`.
fn after_bar(s: &str) -> &str {
    s.split_once('|').map_or(s, |(_, a)| a)
}

fn before_bar(s: &str) -> &str {
    s.split_once('|').map_or(s, |(b, _)| b)
}

/// `diff`: one `daily` observation per (game, date) whose minutes grew since `state` (first sight with at least a minute
/// emits), and the new state. Consoles of the same platform add up.
pub fn diff(devices: &[NintendoDevicePlays], state: Option<&JsonObject>, observed_at: Instant) -> Diff {
    let prev = state.and_then(|s| s.opt_object("days"));
    let cutoff = observed_at.date(&Zone::utc()).plus_days(-KEEP_DAYS).to_string();
    let mut next: JsonObject = prev
        .map(|p| {
            p.iter()
                .filter(|(k, _)| cmp_utf16(after_bar(k), &cutoff).is_ge())
                .map(|(k, v)| (k.clone(), v.clone()))
                .collect()
        })
        .unwrap_or_default();
    // platform|date -> app -> (seconds, title)
    let mut sums: HashMap<String, HashMap<String, (i64, Option<String>)>> = HashMap::new();
    for d in devices {
        for p in &d.plays {
            let m = sums.entry(format!("{}|{}", d.platform, p.date)).or_default();
            let old = m.get(&p.application_id).cloned();
            let secs = old.as_ref().map_or(0, |o| o.0).wrapping_add(p.seconds);
            let title = p.title.clone().or_else(|| old.and_then(|o| o.1));
            m.insert(p.application_id.clone(), (secs, title));
        }
    }
    let mut keys: Vec<&String> = sums.keys().collect();
    keys.sort_by(|a, b| cmp_utf16(a, b));
    let mut out = Vec::new();
    let at = observed_at.iso();
    for key in keys {
        let apps = &sums[key];
        let platform = before_bar(key);
        let date = after_bar(key);
        if next.opt_object(key).is_none() {
            next.insert(key.clone(), Value::Object(JsonObject::new()));
        }
        let Some(Value::Object(day)) = next.get_mut(key.as_str()) else {
            unreachable!("just inserted");
        };
        let mut ids: Vec<&String> = apps.keys().collect();
        ids.sort_by(|a, b| cmp_utf16(a, b));
        for app in ids {
            let (secs, title) = &apps[app];
            let minutes = (secs / UNIT_SECONDS).min(i64::from(i32::MAX)) as i32;
            if minutes < 1 || minutes <= day.opt_int_or(app, 0) {
                continue;
            }
            day.insert(app.clone(), minutes.into());
            out.push(Observation {
                source: SOURCE.into(),
                kind: Kind::Daily,
                observed_at: at.clone(),
                source_game_id: Some(app.clone()),
                title: title.clone(),
                platform: Some(platform.into()),
                payload: obj([("date", date.into()), ("minutes", minutes.into())]),
                dedupe_key: Some(format!("nintendo:{app}:{date}:{minutes}")),
            });
        }
    }
    (out, obj([("days", Value::Object(next))]))
}

/// `artHints`: a square poster hint per game seen playing that has a `meta.imageUri`.
pub fn art_hints(devices: &[NintendoDevicePlays]) -> Vec<ArtHint> {
    devices
        .iter()
        .flat_map(|d| &d.plays)
        .filter_map(|p| {
            p.image_uri.as_ref().map(|u| {
                ArtSet {
                    poster: Some(ArtCand::new(u.clone(), ArtShape::Square)),
                    ..ArtSet::default()
                }
                .hints(SOURCE, &p.application_id)
            })
        })
        .flatten()
        .collect()
}

/// `isUpdateRequired`: Nintendo wants a newer app version or build.
pub fn is_update_required(body: Option<&str>) -> bool {
    body.is_some_and(|b| b.contains("update_required"))
}
