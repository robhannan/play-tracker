//! `FakeSource.kt`: the debug-only source, exactly one observation per run. Uniqueness comes from a run counter kept in the
//! source state (written in the same transaction as the observation), so each run gets a fresh dedupe key (`fake:<n>`).

use super::{Diff, obj};
use crate::json::{JsonObject, OrgJson};
use crate::model::{Kind, Observation};
use crate::zone::Instant;

pub const NAME: &str = "fake";

/// `collect`.
pub fn collect(now: Instant, state: Option<&JsonObject>) -> Diff {
    let n = state.map_or(0, |s| s.opt_int_or("runs", 0)).wrapping_add(1);
    let at = now.iso();
    let obs = Observation {
        source: NAME.into(),
        kind: Kind::Daily,
        observed_at: at.clone(),
        source_game_id: Some("fake-1".into()),
        title: Some("Fake game".into()),
        platform: None,
        payload: obj([
            ("date", at.chars().take(10).collect::<String>().into()),
            ("minutes", 1.into()),
        ]),
        dedupe_key: Some(format!("fake:{n}")),
    };
    (vec![obs], obj([("runs", n.into())]))
}
