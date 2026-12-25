//! `report/ContinuePlaying.kt`: the Continue Playing shelf's games (recently played, not dropped) and
//! the drop choice (`ContinueChoice`).

use std::collections::{BTreeMap, HashMap, HashSet};

use serde_json::Value;

use super::game_key;
use super::report_data::{KeyRef, ReportData, ReportGame, fmt};
use crate::json::{JsonObject, OrgJson};
use crate::model::{InvalidObservation, Kind, Observation};
use crate::text;
use crate::zone::{Instant, LocalDate, Zone};

/// `ContinueChoice`: drop a game from the shelf, or bring it back.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ContinueChoice {
    pub game: KeyRef,
    pub drop: bool,
}

impl ContinueChoice {
    /// `observation(at)`; `new_id` is a fresh UUID (the caller makes it).
    pub fn observation(&self, at: Instant, new_id: &str) -> Observation {
        let mut payload = JsonObject::new();
        payload.insert("game".into(), Value::from(game_key::href(&self.game)));
        payload.insert("drop".into(), Value::from(self.drop));
        Observation {
            source: "manual".into(),
            kind: Kind::Drop,
            observed_at: at.iso(),
            source_game_id: None,
            title: None,
            platform: None,
            payload,
            dedupe_key: Some(format!("drop:{new_id}")),
        }
    }

    pub fn parse_body(body: &str) -> Result<ContinueChoice, InvalidObservation> {
        let Ok(Value::Object(json)) = serde_json::from_str::<Value>(body) else {
            return Err(InvalidObservation("expected a JSON object".into()));
        };
        parse(&json).ok_or_else(|| InvalidObservation("expected a game link and a drop flag".into()))
    }
}

fn parse(json: &JsonObject) -> Option<ContinueChoice> {
    let game = game_key::parse_path(json.opt("game")?.as_str()?)?;
    let drop = json.opt("drop")?.as_bool()?;
    Some(ContinueChoice { game, drop })
}

/// `ContinueChoice.dropped`: the keys currently dropped from the shelf, each with the moment of its drop.
pub fn dropped(rows: &[Observation]) -> HashMap<KeyRef, Instant> {
    let mut sorted: Vec<&Observation> = rows.iter().collect();
    sorted.sort_by(|a, b| text::cmp_utf16(&a.observed_at, &b.observed_at));
    let mut result = HashMap::new();
    for row in sorted {
        if row.source != "manual" || row.kind != Kind::Drop {
            continue;
        }
        let Some(choice) = parse(&row.payload) else { continue };
        match Instant::parse(&row.observed_at) {
            Some(at) if choice.drop => {
                result.insert(choice.game, at);
            }
            _ => {
                result.remove(&choice.game);
            }
        }
    }
    result
}

/// `Entry`: a game, its last day played and, when known, the moment on that day.
#[derive(Clone, Debug)]
pub struct Entry<'a> {
    pub game: &'a ReportGame,
    pub last: Option<LocalDate>,
    pub moment: Option<Instant>,
}

pub fn ranked<'a>(data: &'a ReportData, zone: &Zone) -> Vec<Entry<'a>> {
    active(data, &recent(data, zone), zone)
}

/// The recent games that are not dropped. Playing a game after its drop brings it back: a later play day, or a later
/// moment on the drop's own day. A same-day play with no known moment (daily figures only) leaves it dropped.
pub fn active<'a>(data: &ReportData, recent: &[Entry<'a>], zone: &Zone) -> Vec<Entry<'a>> {
    recent
        .iter()
        .filter(|e| {
            let Some(drop) = e
                .game
                .keys
                .iter()
                .filter_map(|k| data.dropped_keys.get(&k.key_ref()))
                .max()
            else {
                return true;
            };
            e.moment.is_some_and(|m| m > *drop) || e.last.is_some_and(|d| d > drop.date(zone))
        })
        .cloned()
        .collect()
}

pub fn recent<'a>(data: &'a ReportData, zone: &Zone) -> Vec<Entry<'a>> {
    let mut dates: BTreeMap<i32, LocalDate> = data.reported_last.clone();
    let mut played: HashSet<i32> = HashSet::new();
    let mut sessions: HashMap<i32, Instant> = HashMap::new();
    let mut seen: HashMap<i32, Instant> = HashMap::new();
    fn record(dates: &mut BTreeMap<i32, LocalDate>, id: i32, date: LocalDate) {
        let e = dates.entry(id).or_insert(date);
        *e = (*e).max(date);
    }
    for day in &data.days {
        if let Some(d) = fmt::parse_date(&day.date) {
            record(&mut dates, day.game_id, d);
        }
    }
    for t in &data.totals {
        if t.lifetime_minutes.unwrap_or(0) > 0
            || t.tracked_minutes > 0
            || t.lifetime_at_least
            || t.first_played.is_some()
            || t.unknown()
        {
            played.insert(t.game_id);
        }
        if let Some(d) = t.last_played.as_deref().and_then(fmt::parse_date) {
            record(&mut dates, t.game_id, d);
        }
    }
    for s in &data.sessions {
        let Some(id) = s.game_id else { continue };
        // `end?.let(parse) ?: parse(start)`: an end that does not parse falls back to the start.
        let Some(at) = s
            .end
            .as_deref()
            .and_then(Instant::parse)
            .or_else(|| Instant::parse(&s.start))
        else {
            continue;
        };
        let e = sessions.entry(id).or_insert(at);
        *e = (*e).max(at);
        record(&mut dates, id, at.date(zone));
    }
    for ((id, _), at) in &data.seen_at {
        let e = seen.entry(*id).or_insert(*at);
        *e = (*e).max(*at);
    }
    let mut out: Vec<Entry<'a>> = data
        .games
        .iter()
        .filter_map(|game| {
            let id = game.id;
            let last = dates.get(&id).copied();
            let any_earned = data.ach.get(&id).is_some_and(|a| a.iter().any(|r| r.earned > 0));
            if last.is_none() && !played.contains(&id) && !any_earned {
                return None;
            }
            let moment = sessions
                .get(&id)
                .copied()
                .filter(|it| Some(it.date(zone)) == last)
                .or_else(|| seen.get(&id).copied().filter(|it| Some(it.date(zone)) == last));
            Some(Entry { game, last, moment })
        })
        .collect();
    out.sort_by(|a, b| {
        b.last
            .cmp(&a.last)
            .then_with(|| b.moment.cmp(&a.moment))
            .then_with(|| text::cmp_utf16(&text::lowercase(&a.game.name), &text::lowercase(&b.game.name)))
    });
    out
}
