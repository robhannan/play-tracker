//! `igdb/IgdbPin.kt`: the IGDB game a person says a game is. Stored like the artwork choices: an observation of kind `art`
//! (source `manual`, one per key, dedupe key `art:<uuid>`) with `use: "igdb"`, so a backup holds it.
//!
//! Payload: `{"key": {"source", "source_game_id"}, "use": "igdb", "igdb_id": 123}` or `"igdb_slug": "portal-2"`.

use std::collections::HashMap;

use super::{IgdbRef, igdb_id};
use crate::art::decision::key_json;
use crate::json::{JsonObject, OrgJson, utf16_len};
use crate::model::{GameKey, Kind, Observation};
use crate::text::cmp_utf16;
use crate::zone::Instant;

const MAX_PART: usize = 256;

/// `IgdbPin`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IgdbPin {
    pub key: GameKey,
    pub ref_: IgdbRef,
}

impl IgdbPin {
    pub fn payload(&self) -> JsonObject {
        let mut o = JsonObject::new();
        o.insert("key".into(), key_json(&self.key));
        o.insert("use".into(), "igdb".into());
        match &self.ref_ {
            IgdbRef::Id(id) => o.insert("igdb_id".into(), (*id).into()),
            IgdbRef::Slug(s) => o.insert("igdb_slug".into(), s.clone().into()),
        };
        o
    }
}

/// `StoredIgdbPin`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoredIgdbPin {
    pub id: i64,
    pub observed_at: String,
    pub pin: IgdbPin,
}

/// `IgdbPins.parse`.
pub fn parse(payload: &JsonObject) -> Option<IgdbPin> {
    if payload.opt_str("use") != Some("igdb") {
        return None;
    }
    let k = payload.opt_object("key")?;
    let part = |name: &str| {
        let v = k.opt_string(name);
        (!v.is_empty() && utf16_len(&v) <= MAX_PART).then_some(v)
    };
    let s = part("source")?;
    let g = part("source_game_id")?;
    let ref_ = if payload.has("igdb_id") {
        payload
            .opt_number("igdb_id")
            .and_then(|n| igdb_id::from_long(n.long_value()))
            .map(IgdbRef::Id)
    } else if payload.has("igdb_slug") {
        payload
            .opt_str("igdb_slug")
            .filter(|s| igdb_id::valid_slug(s))
            .map(|s| IgdbRef::Slug(s.to_string()))
    } else {
        None
    }?;
    Some(IgdbPin {
        key: GameKey::new(s, g),
        ref_,
    })
}

/// `toObservations`: one per key, a second apart from `start_at`, each dedupe key `art:<new_id()>`.
pub fn to_observations(
    keys: &[GameKey],
    ref_: &IgdbRef,
    start_at: Instant,
    mut new_id: impl FnMut() -> String,
) -> Vec<Observation> {
    keys.iter()
        .enumerate()
        .map(|(i, k)| Observation {
            source: "manual".into(),
            kind: Kind::Art,
            observed_at: Instant::of_epoch_second(start_at.second + i as i64).iso(),
            source_game_id: None,
            title: None,
            platform: None,
            payload: IgdbPin {
                key: k.clone(),
                ref_: ref_.clone(),
            }
            .payload(),
            dedupe_key: Some(format!("art:{}", new_id())),
        })
        .collect()
}

/// `pending`: the latest pin per key (by `observed_at`, then id), kept only when that row's id is above `applied_up_to`.
pub fn pending(all: &[StoredIgdbPin], applied_up_to: i64) -> Vec<IgdbPin> {
    let mut sorted: Vec<&StoredIgdbPin> = all.iter().collect();
    sorted.sort_by(|a, b| cmp_utf16(&a.observed_at, &b.observed_at).then(a.id.cmp(&b.id)));
    let mut order: Vec<&GameKey> = Vec::new();
    let mut latest: HashMap<&GameKey, &StoredIgdbPin> = HashMap::new();
    for a in sorted {
        if latest.insert(&a.pin.key, a).is_none() {
            order.push(&a.pin.key);
        }
    }
    order
        .into_iter()
        .map(|k| latest[k])
        .filter(|a| a.id > applied_up_to)
        .map(|a| a.pin.clone())
        .collect()
}
