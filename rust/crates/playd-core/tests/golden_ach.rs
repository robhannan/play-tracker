//! `rust/golden/parsers/ach` (WP16 R2c): every case file, by the README's rules. A case this test does not know fails, so a
//! new fixture is noticed.

use playd_core::ach::items::{self, AchItem, SchemaIcon};
use playd_core::ach::{items_psn, steam, xbox_dates};
use playd_core::zone::Instant;
use playd_golden::{assert_json, read_fixture, read_json};
use serde_json::{Map, Value, json};

/// An `AchItem` written the way the generator reflects it.
fn item(i: &AchItem) -> Value {
    json!({
        "achId": i.ach_id, "description": i.description, "earned": i.earned, "earnedAt": i.earned_at, "fetchedAt": i.fetched_at,
        "group": i.group, "hidden": i.hidden, "icon": i.icon, "iconLocked": i.icon_locked, "name": i.name, "rarity": i.rarity,
        "source": i.source, "sourceGameId": i.source_game_id,
    })
}

fn items(v: &[AchItem]) -> Value {
    Value::Array(v.iter().map(item).collect())
}

fn psn_page(p: &items_psn::Page) -> Value {
    json!({ "nextOffset": p.next_offset, "trophies": p.trophies })
}

fn xbox_page(p: &xbox_dates::Page) -> Value {
    let items: Vec<Value> = p
        .items
        .iter()
        .map(|i| {
            json!({ "description": i.description, "earned": i.earned, "hidden": i.hidden, "icon": i.icon, "id": i.id, "name": i.name,
                    "rarity": i.rarity, "time": i.time.map(|t| t.iso()) })
        })
        .collect();
    json!({ "items": items, "next": p.next, "unlocks": p.unlocks.iter().map(Instant::iso).collect::<Vec<_>>() })
}

fn parsed(case: &str, inputs: &[String], t0: Option<Instant>) -> Value {
    let read = |i: usize| read_fixture(&inputs[i]);
    let at = || t0.expect("a clock").iso();
    match case {
        "steam_player" => {
            let r = steam::parse(200, &read(0), Some("480"), &at());
            let value = match &r {
                steam::Reply::Ok {
                    earned,
                    total,
                    last_unlock,
                    items: list,
                } => {
                    json!({ "earned": earned, "total": total, "lastUnlock": last_unlock, "items": items(list) })
                }
                steam::Reply::Failed(status) => json!({ "status": status }),
                _ => json!({ "object": r.kind() }),
            };
            json!({ "reply": r.kind(), "value": value })
        }
        "steam_percent" => {
            let m: Map<String, Value> = items::parse_percentages(&read(0))
                .into_iter()
                .map(|(k, v)| (k, json!(v)))
                .collect();
            Value::Object(m)
        }
        "steam_schema" => {
            let m: Map<String, Value> = items::parse_schema(&read(0), "4000")
                .into_iter()
                .map(|(k, SchemaIcon { icon, locked })| (k, json!({ "icon": icon, "locked": locked })))
                .collect();
            Value::Object(m)
        }
        "psn_trophies" => {
            let defs = items_psn::parse_page(&read(0)).expect("defs");
            let earned = items_psn::parse_page(&read(1)).expect("earned");
            let merged = items_psn::merge("PPSA1", &defs.trophies, &earned.trophies, t0.expect("a clock"), "");
            json!({ "defs": psn_page(&defs), "earned": psn_page(&earned), "merged": items(&merged) })
        }
        "xbox_one" | "xbox_360" => {
            let id = if case == "xbox_one" { "1" } else { "2" };
            let p = xbox_dates::parse_page(&read(0), None).expect("a page");
            let list: Vec<AchItem> = p.items.iter().map(|i| i.to_ach_item(id, &at())).collect();
            json!({ "page": xbox_page(&p), "items": items(&list) })
        }
        other => panic!("parsers/ach/{other}.json: a case this test does not handle; port it"),
    }
}

#[test]
fn every_ach_case_matches() {
    let dir = playd_golden::path("parsers/ach");
    let mut names: Vec<String> = std::fs::read_dir(&dir)
        .expect("parsers/ach")
        .map(|e| e.expect("entry").file_name().to_string_lossy().into_owned())
        .filter(|n| n.ends_with(".json"))
        .collect();
    names.sort();
    assert!(names.len() >= 6, "the corpus has the six ach cases");
    for n in names {
        let case = read_json(&format!("parsers/ach/{n}"));
        let name = case["case"].as_str().expect("case");
        assert_eq!(case["source"], "ach");
        let inputs: Vec<String> = case["inputs"]
            .as_array()
            .expect("inputs")
            .iter()
            .map(|v| v.as_str().expect("input").to_string())
            .collect();
        let t0 = case["observed_at"]
            .as_str()
            .map(|s| Instant::parse(s).expect("observed_at"));
        assert_json(
            &format!("parsers/ach/{n} parsed"),
            &parsed(name, &inputs, t0),
            &case["parsed"],
        );
        // The ach cases are parse-only: nothing is observed and no state moves.
        assert_eq!(case["observations"], json!([]), "{n}");
        assert!(case["state_in"].is_null() && case["state_out"].is_null(), "{n}");
    }
}
