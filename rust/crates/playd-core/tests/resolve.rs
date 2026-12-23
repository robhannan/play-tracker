//! `ResolveTest.kt` (WP16 R4c), the same names in snake case, plus `parse_art` and the visibility payload limit. The
//! receiver cases are in `rust/golden/api/run.py`.

use std::collections::{HashMap, HashSet};

use playd_core::derive::{self, KINDS};
use playd_core::igdb::IgdbRef;
use playd_core::json::{JsonObject, OrgJson, Value};
use playd_core::model::{InvalidObservation, Kind, Observation};
use playd_core::report::report_data::KeyRef;
use playd_core::report::resolve::{self, ResolveAction, ResolveLookups};
use playd_core::zone::{Instant, Zone};
use serde_json::json;

const K1: &str = r#"{"source":"psn","source_game_id":"A"}"#;
const K2: &str = r#"{"source":"steam","source_game_id":"1"}"#;

fn t0() -> Instant {
    Instant::parse("2026-12-16T12:00:00Z").unwrap()
}

fn zone() -> Zone {
    Zone::region("Europe/London").unwrap()
}

struct Fake {
    known: Box<dyn Fn(&KeyRef) -> bool>,
    hidden: HashSet<KeyRef>,
    name: Option<String>,
}

impl Fake {
    fn all() -> Fake {
        Fake {
            known: Box::new(|_| true),
            hidden: HashSet::new(),
            name: None,
        }
    }
}

impl ResolveLookups for Fake {
    type Error = InvalidObservation;
    fn is_known(&mut self, k: &KeyRef) -> Result<bool, InvalidObservation> {
        Ok((self.known)(k))
    }
    fn is_hidden(&mut self, k: &KeyRef) -> Result<bool, InvalidObservation> {
        Ok(self.hidden.contains(k))
    }
    fn game_name(&mut self, _: &KeyRef) -> Result<Option<String>, InvalidObservation> {
        Ok(self.name.clone())
    }
}

fn obs_with(actions: &[ResolveAction], fake: &mut Fake, at: Instant) -> Result<Vec<Observation>, InvalidObservation> {
    let mut n = 0;
    resolve::to_observations(actions, at, fake, &mut || {
        n += 1;
        format!("id{n}")
    })
}

fn obs(body: &str) -> Vec<Observation> {
    obs_with(&resolve::parse(body).unwrap(), &mut Fake::all(), t0()).unwrap()
}

fn obs_at(body: &str, at: &str) -> Vec<Observation> {
    obs_with(
        &resolve::parse(body).unwrap(),
        &mut Fake::all(),
        Instant::parse(at).unwrap(),
    )
    .unwrap()
}

fn bad(body: &str) -> String {
    match resolve::parse(body) {
        Ok(a) => panic!("accepted: {body} as {a:?}"),
        Err(e) => e.0,
    }
}

fn key(s: &str, g: &str) -> KeyRef {
    KeyRef::new(s, g)
}

#[test]
fn parses_each_action() {
    let one = |body: &str| {
        let mut a = resolve::parse(body).unwrap();
        assert_eq!(a.len(), 1);
        a.remove(0)
    };
    assert_eq!(
        one(&format!(r#"{{"action":"merge","a":{K1},"b":{K2}}}"#)),
        ResolveAction::Merge {
            a: key("psn", "A"),
            b: key("steam", "1")
        }
    );
    assert_eq!(
        one(&format!(r#"{{"action":"split","a":{K1}}}"#)),
        ResolveAction::Split {
            keys: vec![key("psn", "A")],
            together: true
        }
    );
    assert_eq!(
        one(&format!(r#"{{"action":"split","keys":[{K1},{K2}],"together":false}}"#)),
        ResolveAction::Split {
            keys: vec![key("psn", "A"), key("steam", "1")],
            together: false
        }
    );
    // Only a JSON false keeps the keys apart.
    assert_eq!(
        one(&format!(r#"{{"action":"split","a":{K1},"together":"false"}}"#)),
        ResolveAction::Split {
            keys: vec![key("psn", "A")],
            together: true
        }
    );
    assert_eq!(
        one(&format!(r#"[{{"action":"reset","keys":[{K1},{K1}]}}]"#)),
        ResolveAction::Reset {
            keys: vec![key("psn", "A")]
        }
    );
    assert_eq!(
        one(&format!(
            r#"{{"action":"assign","interval":{{"device":" PS5 ","start":"2026-12-15T19:00:00Z"}},"game":{K1}}}"#
        )),
        ResolveAction::Assign {
            device: "PS5".into(),
            start: "2026-12-15T19:00:00Z".into(),
            game: key("psn", "A")
        }
    );
    assert_eq!(
        one(&format!(r#" {{"action":"hide","keys":[{K1}]}} "#)),
        ResolveAction::Visibility {
            keys: vec![key("psn", "A")],
            hidden: true
        }
    );
    assert_eq!(
        resolve::parse(&format!(
            r#"[{{"action":"split","a":{K1}}},{{"action":"merge","a":{K1},"b":{K2}}}]"#
        ))
        .unwrap()
        .len(),
        2
    );
}

#[test]
fn rejects_bad_bodies() {
    assert_eq!(bad(""), "body is not JSON");
    assert_eq!(bad("not json"), "body is not JSON");
    assert_eq!(bad("[]"), "between 1 and 32 actions");
    assert_eq!(
        bad(r#"{"action":"explode"}"#),
        "action 0: action must be merge, split, primary, reset, hide, restore or assign"
    );
    assert_eq!(
        bad(&format!(r#"{{"action":"merge","a":{K1}}}"#)),
        "action 0: b must be a game key object"
    );
    assert_eq!(
        bad(&format!(r#"{{"action":"merge","a":{K1},"b":{K1}}}"#)),
        "action 0: a and b are the same game key"
    );
    assert_eq!(
        bad(&format!(r#"{{"action":"merge","a":{{"source":"psn"}},"b":{K2}}}"#)),
        "action 0: a needs source and source_game_id"
    );
    assert_eq!(
        bad(&format!(
            r#"{{"action":"merge","a":{{"source":"psn","source_game_id":5}},"b":{K2}}}"#
        )),
        "action 0: a needs source and source_game_id"
    );
    assert_eq!(bad(r#"{"action":"split"}"#), "action 0: keys is required");
    assert_eq!(
        bad(r#"{"action":"split","keys":[]}"#),
        "action 0: between 1 and 64 keys"
    );
    assert_eq!(
        bad(&format!(r#"{{"action":"split","keys":[{K1},1]}}"#)),
        "action 0: keys[1] must be a game key object"
    );
    assert_eq!(
        bad(&format!(
            r#"{{"action":"assign","interval":{{"device":"PS5","start":"yesterday"}},"game":{K1}}}"#
        )),
        "action 0: interval.start must be an ISO-8601 UTC time"
    );
    assert_eq!(
        bad(&format!(
            r#"{{"action":"assign","interval":{{"start":"2026-12-15T19:00:00Z"}},"game":{K1}}}"#
        )),
        "action 0: interval.device is required"
    );
    assert_eq!(
        bad(&format!(r#"{{"action":"assign","game":{K1}}}"#)),
        "action 0: interval must be an object"
    );
    let many = vec![format!(r#"{{"action":"split","a":{K1}}}"#); 33].join(",");
    assert_eq!(bad(&format!("[{many}]")), "between 1 and 32 actions");
    let long = "x".repeat(201);
    assert_eq!(
        bad(&format!(
            r#"[{K1},{{"action":"split","a":{{"source":"{long}","source_game_id":"1"}}}}]"#
        )),
        "action 0: action must be merge, split, primary, reset, hide, restore or assign"
    );
    assert_eq!(
        bad(&format!(
            r#"[{{"action":"split","a":{K1}}},{{"action":"split","a":{{"source":"{long}","source_game_id":"1"}}}}]"#
        )),
        "action 1: a needs source and source_game_id"
    );
    assert_eq!(bad("[1]"), "action 0: not an object");
}

#[test]
fn unknown_keys_are_rejected_not_silently_ignored() {
    let mut fake = Fake {
        known: Box::new(|k| k.source == "psn"),
        ..Fake::all()
    };
    let actions = resolve::parse(&format!(r#"{{"action":"merge","a":{K1},"b":{K2}}}"#)).unwrap();
    assert_eq!(obs_with(&actions, &mut fake, t0()).unwrap_err().0, "unknown game key");
}

#[test]
fn decisions_are_stored_as_alias_observations_with_unique_keys_and_rising_times() {
    let list = obs(&format!(r#"{{"action":"split","keys":[{K1},{K2}]}}"#));
    let actions: Vec<String> = list.iter().map(|o| o.payload.opt_string("action")).collect();
    assert_eq!(actions, ["split", "split", "merge"]);
    let times: Vec<&str> = list.iter().map(|o| o.observed_at.as_str()).collect();
    assert_eq!(
        times,
        ["2026-12-16T12:00:00Z", "2026-12-16T12:00:01Z", "2026-12-16T12:00:02Z"]
    );
    let keys: Vec<&str> = list.iter().map(|o| o.dedupe_key.as_deref().unwrap()).collect();
    assert_eq!(keys, ["resolve:id1", "resolve:id2", "resolve:id3"]);
    assert!(
        list.iter()
            .all(|o| o.kind == Kind::Alias && o.source == "manual" && o.source_game_id.is_none())
    );
    let single = obs(&format!(r#"{{"action":"split","keys":[{K1},{K2}],"together":false}}"#));
    assert_eq!(single.len(), 2);
}

#[test]
fn an_assign_is_stored_as_an_assign_observation() {
    let o = obs(&format!(
        r#"{{"action":"assign","interval":{{"device":"PS5","start":"2026-12-15T19:00:00.5Z"}},"game":{K1}}}"#
    ))
    .remove(0);
    assert_eq!(o.kind, Kind::Assign);
    assert_eq!(
        Value::Object(o.payload.clone()),
        json!({"interval": {"device": "PS5", "start": "2026-12-15T19:00:00.5Z"}, "game": {"source": "psn", "source_game_id": "A"}})
    );
    assert_eq!(Observation::from_json(&o.to_json()).unwrap().kind, Kind::Assign);
}

#[test]
fn hiding_names_the_game_and_restoring_needs_a_hidden_key() {
    let hide = resolve::parse(&format!(r#"{{"action":"hide","keys":[{K1},{K2}]}}"#)).unwrap();
    let mut fake = Fake {
        name: Some("Mothership".into()),
        ..Fake::all()
    };
    let o = obs_with(&hide, &mut fake, t0()).unwrap().remove(0);
    assert_eq!((o.kind, o.title.as_deref()), (Kind::Visibility, Some("Mothership")));
    assert_eq!(o.payload.opt_bool("hidden"), Some(true));
    let restore = resolve::parse(&format!(r#"{{"action":"restore","keys":[{K1},{K2}]}}"#)).unwrap();
    fake.hidden.insert(key("psn", "A"));
    assert_eq!(obs_with(&restore, &mut fake, t0()).unwrap_err().0, "game is not hidden");
    fake.hidden.insert(key("steam", "1"));
    let o = obs_with(&restore, &mut fake, t0()).unwrap().remove(0);
    assert_eq!((o.title, o.payload.opt_bool("hidden")), (None, Some(false)));
}

#[test]
fn a_visibility_payload_over_the_limit_is_refused_after_the_key_checks() {
    let keys: Vec<String> = (0..64)
        .map(|i| format!(r#"{{"source":"{}","source_game_id":"{i}"}}"#, "s".repeat(120)))
        .collect();
    let hide = resolve::parse(&format!(r#"{{"action":"hide","keys":[{}]}}"#, keys.join(","))).unwrap();
    assert_eq!(
        obs_with(&hide, &mut Fake::all(), t0()).unwrap_err().0,
        "too many game keys"
    );
    let mut unknown = Fake {
        known: Box::new(|_| false),
        ..Fake::all()
    };
    assert_eq!(obs_with(&hide, &mut unknown, t0()).unwrap_err().0, "unknown game key");
}

#[test]
fn parses_artwork_choices() {
    let art = |body: &str| resolve::parse_art(body);
    let quest = r#""keys":[{"source":"steam","source_game_id":"480"},{"source":"steam","source_game_id":"480"}]"#;
    let c = art(&format!(r#"{{"use":"platform",{quest}}}"#)).unwrap();
    assert_eq!((c.keys.len(), c.use_platform, c.sgdb_id), (1, true, None));
    let c = art(&format!(
        r#"{{"use":"sgdb","sgdbId":"steamgriddb.com/game/5532594",{quest}}}"#
    ))
    .unwrap();
    assert_eq!((c.use_platform, c.sgdb_id), (false, Some(5532594)));
    let c = art(&format!(r#"{{"use":"igdb","igdbId":7,{quest}}}"#)).unwrap();
    assert_eq!(c.igdb, Some(IgdbRef::Id(7)));
    let c = art(&format!(
        r#"{{"use":"igdb","igdbId":"https://www.igdb.com/games/Portal-2",{quest}}}"#
    ))
    .unwrap();
    assert_eq!(c.igdb, Some(IgdbRef::Slug("portal-2".into())));
    let c = art(&format!(
        r#"{{"use":"image","sgdbId":12,"role":"poster","image":"auto",{quest}}}"#
    ))
    .unwrap();
    assert!(c.image_choice.is_some());
    let msg = |body: String| art(&body).unwrap_err().0;
    assert_eq!(
        msg(format!(r#"{{"use":"nope",{quest}}}"#)),
        "use must be platform, sgdb, igdb or image"
    );
    assert_eq!(
        msg(format!(r#"{{"use":"platform","sgdbId":5,{quest}}}"#)),
        "sgdbId needs use sgdb"
    );
    assert_eq!(
        msg(format!(r#"{{"use":"sgdb","igdbId":5,{quest}}}"#)),
        "igdbId needs use igdb"
    );
    assert_eq!(
        msg(format!(r#"{{"use":"igdb","sgdbId":5,{quest}}}"#)),
        "sgdbId needs use sgdb"
    );
    for id in ["1.5", "0", "12345678901", "true", "null", "\"x\""] {
        assert_eq!(
            msg(format!(r#"{{"use":"igdb","igdbId":{id},{quest}}}"#)),
            "igdbId must be a positive whole number of at most 10 digits or an igdb.com/games/ address"
        );
        assert_eq!(
            msg(format!(r#"{{"use":"sgdb","sgdbId":{id},{quest}}}"#)),
            "sgdbId must be a positive whole number of at most 10 digits"
        );
    }
    assert_eq!(
        msg(r#"{"use":"image","sgdbId":12,"role":"poster","keys":[]}"#.into()),
        "Invalid artwork selection"
    );
    assert_eq!(
        msg(r#"{"use":"image","sgdbId":12,"role":"poster","image":"auto","keys":[]}"#.into()),
        "between 1 and 64 keys"
    );
    assert_eq!(msg(r#"{"use":"platform"}"#.into()), "keys is required");
    assert_eq!(msg("[]".into()), "body is not JSON");
}

// ---- through derive ----

fn total(src: &str, id: &str, title: &str, plat: &str, at: &str, minutes: i32, concept: Option<i64>) -> Observation {
    let mut p: JsonObject = json!({"minutes": minutes, "last_played": "2026-12-09T09:00:00Z", "first_played": null})
        .as_object()
        .unwrap()
        .clone();
    if let Some(c) = concept {
        p.insert("concept_id".into(), c.into());
    }
    Observation {
        source: src.into(),
        kind: Kind::Total,
        observed_at: at.into(),
        source_game_id: Some(id.into()),
        title: Some(title.into()),
        platform: Some(plat.into()),
        payload: p,
        dedupe_key: Some(format!("t{id}{at}{minutes}")),
    }
}

/// Steam "HELLDIVERS" plus a PSN concept cluster of two titleIds with the same name: the cluster merges with Steam by name.
fn cluster() -> Vec<Observation> {
    vec![
        total(
            "steam",
            "553850",
            "HELLDIVERS",
            "steam",
            "2026-12-10T10:00:00Z",
            100,
            None,
        ),
        total("psn", "CUSA1", "HELLDIVERS", "ps4", "2026-12-10T10:01:00Z", 50, Some(9)),
        total("psn", "PPSA1", "HELLDIVERS", "ps5", "2026-12-10T10:02:00Z", 70, Some(9)),
        total("steam", "999", "Other", "steam", "2026-12-10T10:03:00Z", 10, None),
    ]
}

fn run(o: &[Observation]) -> derive::DeriveResult {
    derive::run(o, &mut |_| {}, &zone())
}

fn how(o: &[Observation]) -> HashMap<String, (i32, String)> {
    run(o)
        .aliases
        .into_iter()
        .map(|a| (format!("{}/{}", a.source, a.source_game_id), (a.game_id, a.how)))
        .collect()
}

fn plus(a: &[Observation], b: &[Observation]) -> Vec<Observation> {
    a.iter().chain(b).cloned().collect()
}

const CLUSTER_KEYS: &str =
    r#""keys":[{"source":"psn","source_game_id":"CUSA1"},{"source":"psn","source_game_id":"PPSA1"}]"#;

#[test]
fn splitting_a_name_merged_cluster_detaches_it_as_one_game_and_survives_rebuilds() {
    let base = cluster();
    let merged = how(&base);
    assert_eq!(merged["steam/553850"].0, merged["psn/CUSA1"].0);
    assert_eq!(merged["psn/CUSA1"].0, merged["psn/PPSA1"].0);
    assert_eq!(merged["psn/CUSA1"].1, "name");
    let after = plus(&base, &obs(&format!(r#"{{"action":"split",{CLUSTER_KEYS}}}"#)));
    let h = how(&after);
    assert_ne!(h["steam/553850"].0, h["psn/CUSA1"].0);
    assert_eq!(h["psn/CUSA1"].0, h["psn/PPSA1"].0);
    assert_eq!(
        (h["psn/CUSA1"].1.as_str(), h["steam/553850"].1.as_str()),
        ("user", "exact")
    );
    assert_eq!(run(&after).games.len(), 3);
    let reversed: Vec<Observation> = after.iter().rev().cloned().collect();
    assert_eq!(run(&after), run(&reversed));
}

#[test]
fn reset_brings_the_automatic_merge_back() {
    let split = obs(&format!(r#"{{"action":"split",{CLUSTER_KEYS}}}"#));
    let reset = obs_at(
        &format!(r#"{{"action":"reset",{CLUSTER_KEYS}}}"#),
        "2026-12-17T10:00:00Z",
    );
    assert_eq!(how(&cluster()), how(&plus(&plus(&cluster(), &split), &reset)));
}

#[test]
fn a_hand_merge_joins_two_games_and_reset_undoes_it() {
    let base = cluster();
    let both = r#"{"source":"steam","source_game_id":"553850"},{"source":"steam","source_game_id":"999"}"#;
    let (a, b) = both.split_once("},").unwrap();
    let merge = obs(&format!(r#"{{"action":"merge","a":{a}}},"b":{b}}}"#));
    let h = how(&plus(&base, &merge));
    assert_eq!(h["steam/553850"].0, h["steam/999"].0);
    assert_eq!(h["steam/999"].1, "user");
    let undo = obs_at(
        &format!(r#"{{"action":"reset","keys":[{both}]}}"#),
        "2026-12-17T10:00:00Z",
    );
    assert_eq!(how(&base), how(&plus(&plus(&base, &merge), &undo)));
}

#[test]
fn an_assign_is_ignored_by_derive_for_now() {
    let a = obs(&format!(
        r#"{{"action":"assign","interval":{{"device":"PS5","start":"2026-12-15T19:00:00Z"}},"game":{K1}}}"#
    ));
    assert_eq!(run(&cluster()), run(&plus(&cluster(), &a)));
    assert!(!KINDS.contains(&Kind::Assign));
}

#[test]
fn making_a_key_primary_renames_the_merged_game() {
    let base = cluster();
    let merge = obs(
        r#"{"action":"merge","a":{"source":"steam","source_game_id":"553850"},"b":{"source":"steam","source_game_id":"999"}}"#,
    );
    let primary = obs_at(
        r#"{"action":"primary","a":{"source":"steam","source_game_id":"999"}}"#,
        "2026-12-17T10:00:00Z",
    );
    assert_eq!(primary[0].payload.opt_string("action"), "primary");
    let names = |o: &[Observation]| run(o).games.into_iter().map(|g| g.name).collect::<Vec<_>>();
    assert_eq!(names(&plus(&base, &merge)), ["HELLDIVERS"]);
    assert_eq!(names(&plus(&plus(&base, &merge), &primary)), ["Other"]);
    assert_eq!(how(&plus(&base, &merge)), how(&plus(&plus(&base, &merge), &primary)));
    assert_eq!(bad(r#"{"action":"primary"}"#), "action 0: a must be a game key object");
    let mut unknown = Fake {
        known: Box::new(|_| false),
        ..Fake::all()
    };
    let actions = resolve::parse(&format!(r#"{{"action":"primary","a":{K1}}}"#)).unwrap();
    assert!(obs_with(&actions, &mut unknown, t0()).is_err());
}
