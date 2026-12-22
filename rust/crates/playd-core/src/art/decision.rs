//! `art/ArtDecision.kt`: what the user chose for one game key on the report's artwork controls (`POST /v1/art`): the
//! platforms' images, or SteamGridDB's, optionally a specific SteamGridDB game (the hand pin). Stored as an observation of
//! kind `art` (source `manual`, one per key); derive never reads it. `playd_db::art::replay_art` brings the tables in line.
//!
//! Payload: `{"key": {"source", "source_game_id"}, "use": "platform" | "sgdb", "sgdb_id"?: 123}`.

use std::collections::HashMap;

use crate::json::{JsonObject, OrgJson, Value, utf16_len};
use crate::model::{GameKey, Kind, Observation};
use crate::text::cmp_utf16;
use crate::zone::Instant;

const MAX_PART: usize = 256;

/// `ArtDecision`.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct ArtDecision {
    pub key: GameKey,
    pub use_platform: bool,
    pub sgdb_id: Option<i64>,
}

/// `KeyRef.toJson()`.
pub fn key_json(k: &GameKey) -> Value {
    let mut o = JsonObject::new();
    o.insert("source".into(), k.source.clone().into());
    o.insert("source_game_id".into(), k.source_game_id.clone().into());
    Value::Object(o)
}

impl ArtDecision {
    pub fn payload(&self) -> JsonObject {
        let mut o = JsonObject::new();
        o.insert("key".into(), key_json(&self.key));
        o.insert("use".into(), if self.use_platform { "platform" } else { "sgdb" }.into());
        if let Some(id) = self.sgdb_id {
            o.insert("sgdb_id".into(), id.into());
        }
        o
    }
}

/// `StoredArt`: a stored `art` observation: its row id, time and decision.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoredArt {
    pub id: i64,
    pub observed_at: String,
    pub decision: ArtDecision,
}

/// `SgdbUserRow`: a `sgdb_game` row as the version 11 migration finds it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SgdbUserRow {
    pub source: String,
    pub source_game_id: String,
    pub sgdb_id: Option<i64>,
    pub how: Option<String>,
    pub status: String,
}

/// `ArtDecisions.parse`.
pub fn parse(payload: &JsonObject) -> Option<ArtDecision> {
    let k = payload.opt_object("key")?;
    let part = |name: &str| {
        let v = k.opt_string(name);
        (!v.is_empty() && utf16_len(&v) <= MAX_PART).then_some(v)
    };
    let s = part("source")?;
    let g = part("source_game_id")?;
    let use_ = payload.opt_str("use")?;
    if use_ != "platform" && use_ != "sgdb" {
        return None;
    }
    let id = if payload.has("sgdb_id") {
        Some(payload.opt_number("sgdb_id")?.long_value()).filter(|&i| i > 0)
    } else {
        None
    };
    if payload.has("sgdb_id") && id.is_none() {
        return None;
    }
    if id.is_some() && use_ != "sgdb" {
        return None;
    }
    Some(ArtDecision {
        key: GameKey::new(s, g),
        use_platform: use_ == "platform",
        sgdb_id: id,
    })
}

fn observation(d: &ArtDecision, at: Instant, dedupe: String) -> Observation {
    Observation {
        source: "manual".into(),
        kind: Kind::Art,
        observed_at: at.iso(),
        source_game_id: None,
        title: None,
        platform: None,
        payload: d.payload(),
        dedupe_key: Some(dedupe),
    }
}

/// `toObservations`: one observation per key of the choice (`Resolve.ArtChoice`: `keys`, `usePlatform`, `sgdbId`), a
/// second apart from `start_at`, each with its own dedupe key `art:<new_id(i)>` (a fresh UUID each in Kotlin).
pub fn to_observations(
    keys: &[GameKey],
    use_platform: bool,
    sgdb_id: Option<i64>,
    start_at: Instant,
    mut new_id: impl FnMut() -> String,
) -> Vec<Observation> {
    keys.iter()
        .enumerate()
        .map(|(i, k)| {
            let d = ArtDecision {
                key: k.clone(),
                use_platform,
                sgdb_id,
            };
            let at = Instant::of_epoch_second(start_at.second + i as i64);
            observation(&d, at, format!("art:{}", new_id()))
        })
        .collect()
}

/// `pending`: the latest decision per key (by `observed_at`, then id), kept only when that row's id is above
/// `applied_up_to`; in the order the keys first appear in that replay.
pub fn pending(all: &[StoredArt], applied_up_to: i64) -> Vec<ArtDecision> {
    let mut sorted: Vec<&StoredArt> = all.iter().collect();
    sorted.sort_by(|a, b| cmp_utf16(&a.observed_at, &b.observed_at).then(a.id.cmp(&b.id)));
    let mut order: Vec<&GameKey> = Vec::new();
    let mut latest: HashMap<&GameKey, &StoredArt> = HashMap::new();
    for a in sorted {
        if latest.insert(&a.decision.key, a).is_none() {
            order.push(&a.decision.key);
        }
    }
    order
        .into_iter()
        .map(|k| latest[k])
        .filter(|a| a.id > applied_up_to)
        .map(|a| a.decision.clone())
        .collect()
}

/// `fromExistingRows` (version 11): one observation for each existing user choice, with a stable dedupe key.
pub fn from_existing_rows(rows: &[SgdbUserRow], at: Instant) -> Vec<Observation> {
    rows.iter()
        .filter_map(|r| {
            let key = GameKey::new(r.source.clone(), r.source_game_id.clone());
            let d = if r.status == "cleared" {
                ArtDecision {
                    key,
                    use_platform: true,
                    sgdb_id: None,
                }
            } else if r.how.as_deref() == Some("user") && r.sgdb_id.is_some_and(|i| i > 0) {
                ArtDecision {
                    key,
                    use_platform: false,
                    sgdb_id: r.sgdb_id,
                }
            } else {
                return None;
            };
            Some(observation(
                &d,
                at,
                format!("art:v11:{}|{}", r.source, r.source_game_id),
            ))
        })
        .collect()
}
