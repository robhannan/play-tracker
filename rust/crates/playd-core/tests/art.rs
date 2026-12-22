//! Ported from `ArtDecisionTest.kt`, `ImageChoiceTest.kt`, `SgdbPinTest.kt` and `PrefsTest.kt` (WP16 R2d), the parts
//! that are logic: art decisions and their replay order, image choices, SteamGridDB ids and the planner's order for pins,
//! and preferences. The receiver routes, export and restore, the report and `ArtPick` are R3's and R4's.

use std::collections::HashMap;

use playd_core::art::decision::{self, ArtDecision, SgdbUserRow, StoredArt};
use playd_core::art::image_choice::ImageChoice;
use playd_core::art::sgdb::{self, SgdbGameIn, SgdbMatchRow, SgdbRoleRow, SgdbTask, planner, sgdb_id};
use playd_core::art::{ArtRef, ArtRole, ArtStatus};
use playd_core::derive::KINDS;
use playd_core::json::{JsonObject, Value};
use playd_core::model::{GameKey, Kind};
use playd_core::prefs::{self, GamePrefs, Pref, PrefDecision, StoredPref};
use playd_core::zone::Instant;

fn t0() -> Instant {
    Instant::parse("2026-12-16T10:00:00Z").unwrap()
}

fn plus(i: Instant, s: i64) -> Instant {
    Instant {
        second: i.second + s,
        nano: i.nano,
    }
}

fn ids() -> impl FnMut() -> String {
    let mut n = 0;
    move || {
        n += 1;
        format!("id{n}")
    }
}

fn obj(s: &str) -> JsonObject {
    serde_json::from_str::<Value>(s).unwrap().as_object().unwrap().clone()
}

fn psn() -> GameKey {
    GameKey::new("psn", "PPSA1")
}

fn steam() -> GameKey {
    GameKey::new("steam", "620")
}

// ---- ArtDecisionTest ----

#[test]
fn each_key_gets_its_own_observation_with_a_new_dedupe_key_every_time() {
    let mut id = ids();
    let keys = [psn(), steam()];
    let a = decision::to_observations(&keys, false, Some(4242), t0(), &mut id);
    let b = decision::to_observations(&keys, false, Some(4242), plus(t0(), 10), &mut id);
    assert_eq!(a.len(), 2);
    assert!(a.iter().all(|o| o.source == "manual"
        && o.kind == Kind::Art
        && o.source_game_id.is_none()
        && o.dedupe_key.as_deref().unwrap().starts_with("art:")));
    let mut dedupe: Vec<_> = a.iter().chain(&b).map(|o| o.dedupe_key.clone()).collect();
    dedupe.sort();
    dedupe.dedup();
    assert_eq!(dedupe.len(), 4);
    assert_eq!(
        a.iter().map(|o| o.observed_at.as_str()).collect::<Vec<_>>(),
        ["2026-12-16T10:00:00Z", "2026-12-16T10:00:01Z"]
    );
    assert_eq!(
        decision::parse(&a[0].payload),
        Some(ArtDecision {
            key: psn(),
            use_platform: false,
            sgdb_id: Some(4242)
        })
    );
    let p = decision::to_observations(&[steam()], true, None, t0(), &mut id);
    assert_eq!(
        decision::parse(&p[0].payload),
        Some(ArtDecision {
            key: steam(),
            use_platform: true,
            sgdb_id: None
        })
    );
    assert_eq!(
        decision::parse(&obj(
            r#"{"key":{"source":"psn","source_game_id":"A"},"use":"platform","sgdb_id":5}"#
        )),
        None
    );
    assert_eq!(decision::parse(&obj(r#"{"use":"sgdb"}"#)), None);
}

#[test]
fn the_latest_decision_per_key_wins_and_only_newer_ones_are_pending() {
    let s = |id: i64, at: i64, d: ArtDecision| StoredArt {
        id,
        observed_at: plus(t0(), at).to_string(),
        decision: d,
    };
    let d = |k: GameKey, p: bool, id: Option<i64>| ArtDecision {
        key: k,
        use_platform: p,
        sgdb_id: id,
    };
    let all = vec![
        s(1, 0, d(psn(), false, Some(7))),
        s(2, 1, d(psn(), true, None)),
        s(3, 2, d(steam(), false, Some(9))),
    ];
    assert_eq!(
        decision::pending(&all, 0),
        vec![d(psn(), true, None), d(steam(), false, Some(9))]
    );
    assert_eq!(decision::pending(&all, 2), vec![d(steam(), false, Some(9))]);
    assert!(decision::pending(&all, 3).is_empty());
    // An older decision restored later (higher id, earlier time) does not override the newer one already applied.
    let mut restored_old = all.clone();
    restored_old.push(s(4, -5, d(psn(), false, Some(1))));
    assert!(decision::pending(&restored_old, 3).is_empty());
}

#[test]
fn derive_ignores_art_observations() {
    assert!(!KINDS.contains(&Kind::Art));
    assert!(!KINDS.contains(&Kind::Pref));
    assert!(!KINDS.contains(&Kind::Goal));
}

#[test]
fn the_migration_makes_exactly_one_observation_per_existing_user_row() {
    let row = |s: &str, id: &str, sgdb: Option<i64>, how: &str, status: &str| SgdbUserRow {
        source: s.into(),
        source_game_id: id.into(),
        sgdb_id: sgdb,
        how: Some(how.into()),
        status: status.into(),
    };
    let rows = vec![
        row("steam", "620", Some(1001), "user", "ok"),
        row("psn", "PPSA1", Some(1002), "user", "ok"),
        row("xbox", "T1", Some(1003), "user", "ok"),
        row("nintendo", "APP1", Some(1004), "user", "ok"),
        row("steam", "10", Some(2001), "user", "cleared"),
        row("steam", "11", None, "user", "cleared"),
        row("psn", "PPSA2", Some(2002), "exact", "cleared"),
        row("steam", "12", Some(3001), "steam", "ok"),
        row("steam", "13", None, "none", "none"),
        row("psn", "PPSA3", Some(3002), "near", "ok"),
    ];
    let obs = decision::from_existing_rows(&rows, t0());
    assert_eq!(obs.len(), 7);
    let parsed: Vec<ArtDecision> = obs.iter().map(|o| decision::parse(&o.payload).unwrap()).collect();
    let keys: Vec<GameKey> = rows[..7]
        .iter()
        .map(|r| GameKey::new(&*r.source, &*r.source_game_id))
        .collect();
    assert_eq!(parsed.iter().map(|d| d.key.clone()).collect::<Vec<_>>(), keys);
    assert_eq!(
        parsed[..4].iter().map(|d| d.sgdb_id).collect::<Vec<_>>(),
        [Some(1001), Some(1002), Some(1003), Some(1004)]
    );
    assert!(parsed[4..].iter().all(|d| d.use_platform));
    let mut dedupe: Vec<_> = obs.iter().map(|o| o.dedupe_key.clone()).collect();
    // Running it again (same rows) gives the same dedupe keys: a second run stores nothing new.
    let again: Vec<_> = decision::from_existing_rows(&rows, plus(t0(), 500))
        .iter()
        .map(|o| o.dedupe_key.clone())
        .collect();
    assert_eq!(dedupe, again);
    dedupe.sort();
    dedupe.dedup();
    assert_eq!(dedupe.len(), 7);
    assert!(obs.iter().all(|o| o.source == "manual" && o.kind == Kind::Art));
}

// ---- ImageChoiceTest ----

fn fixture(rel: &str) -> String {
    let p = playd_golden::dir()
        .join("../../android/core/src/testFixtures/resources")
        .join(rel);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

fn options(role: ArtRole) -> Vec<ImageChoice> {
    let file = match role {
        ArtRole::Poster => "grids",
        ArtRole::Logo => "logos",
        ArtRole::Icon => "icons",
        ArtRole::Backdrop => "heroes",
        ArtRole::Landscape => {
            return vec![ImageChoice {
                ref_: Some(ArtRef {
                    src: "https://cdn2.steamgriddb.com/thumb/wide.jpg".into(),
                    width: 920,
                    height: 430,
                    large: None,
                }),
                ..ImageChoice::new(42, role)
            }];
        }
    };
    let items = sgdb::parse::images(&fixture(&format!("sgdb/{file}-portal2.json"))).unwrap();
    sgdb::pick::options(42, role, &items)
}

#[test]
fn each_role_round_trips_through_its_payload_and_observations() {
    let mut id = ids();
    for role in ArtRole::ALL {
        let choice = options(role).into_iter().next().unwrap();
        assert_eq!(ImageChoice::parse(&choice.payload()).as_ref(), Some(&choice));
        let obs = choice.observations(&[steam()], t0(), &mut id);
        assert_eq!(obs.len(), 1);
        assert_eq!(obs[0].kind, Kind::Art);
        assert_eq!(ImageChoice::parse(&obs[0].payload).as_ref(), Some(&choice));
        assert_eq!(decision::parse(&obs[0].payload), None, "an image choice is not a pin");
    }
    let poster = options(ArtRole::Poster).remove(0);
    assert!(poster.ref_.unwrap().large.unwrap().contains("/grid/"));
    let reset = ImageChoice::new(42, ArtRole::Logo);
    assert_eq!(ImageChoice::parse(&reset.payload()), Some(reset));
}

#[test]
fn rejects_mismatched_hosts_roles_and_full_size_urls() {
    let poster = options(ArtRole::Poster).remove(0);
    let with = |k: &str, v: Value| {
        let mut p = poster.payload();
        p.insert(k.into(), v);
        ImageChoice::parse(&p)
    };
    assert_eq!(with("role", "logo".into()), None);
    assert_eq!(with("image", "https://example.org/thumb/image.jpg".into()), None);
    assert_eq!(with("full", "https://example.org/grid/image.jpg".into()), None);
    assert_eq!(with("height", (-1).into()), None);
    assert_eq!(with("image", "backdrop".into()), None);
    assert_eq!(with("role", "unknown".into()), None);
}

// ---- SgdbPinTest ----

#[test]
fn an_id_or_a_steamgriddb_game_address_is_parsed() {
    for (text, want) in [
        ("5532594", 5532594),
        ("  5532594 ", 5532594),
        ("https://www.steamgriddb.com/game/5532594", 5532594),
        ("http://steamgriddb.com/game/5532594/", 5532594),
        ("www.steamgriddb.com/game/5532594/grids?x=1#y", 5532594),
        ("9999999999", 9_999_999_999),
    ] {
        assert_eq!(sgdb_id::parse(text), Some(want), "{text}");
    }
    for bad in [
        "",
        "0",
        "000",
        "-5",
        "5.5",
        "12345678901",
        "abc",
        "https://example.com/game/5",
        "https://www.steamgriddb.com/search/grids?term=5",
        "https://www.steamgriddb.com/game/",
        "https://evilsteamgriddb.com/game/5",
        "https://www.steamgriddb.com/game/5x",
    ] {
        assert_eq!(sgdb_id::parse(bad), None, "{bad}");
    }
}

#[test]
fn links_are_built_for_the_game_and_the_search() {
    assert_eq!(sgdb_id::game_url(5532594), "https://www.steamgriddb.com/game/5532594");
    assert_eq!(
        sgdb_id::search_url("Zelda: Ocarina & Time"),
        "https://www.steamgriddb.com/search/grids?term=Zelda%3A%20Ocarina%20%26%20Time"
    );
}

fn game(id: &str, last: Option<&str>, m: Option<SgdbMatchRow>, roles: HashMap<ArtRole, SgdbRoleRow>) -> SgdbGameIn {
    SgdbGameIn {
        key: GameKey::new("psn", id),
        name: id.into(),
        steam_app_id: None,
        last_played: last.map(str::to_string),
        match_: m,
        roles,
        scope: sgdb::Scope::Tracked,
        release_year: None,
    }
}

fn row(
    status: ArtStatus,
    id: Option<i64>,
    name: Option<&str>,
    tries: i32,
    next: Option<&str>,
    how: &str,
) -> SgdbMatchRow {
    SgdbMatchRow {
        status,
        sgdb_id: id,
        name: name.map(str::to_string),
        tries,
        next_try: next.map(str::to_string),
        how: Some(how.into()),
    }
}

fn desc(p: &[SgdbTask]) -> Vec<String> {
    p.iter()
        .map(|t| {
            let what = match t {
                SgdbTask::Fetch { role, .. } => role.wire(),
                SgdbTask::Resolve(_) => "resolve",
            };
            format!("{what}:{}", t.game().key.source_game_id)
        })
        .collect()
}

#[test]
fn pinned_and_unfetched_games_come_first_and_a_user_row_is_never_matched_again() {
    let now = Instant::parse("2026-12-16T12:00:00Z").unwrap();
    let none = HashMap::new;
    let games = vec![
        game("new", Some("2026-12-15"), None, none()),
        game(
            "auto",
            Some("2026-12-15"),
            Some(row(ArtStatus::Ok, Some(9), Some("A"), 0, None, "exact")),
            none(),
        ),
        game(
            "pin",
            Some("2020-01-01"),
            Some(row(
                ArtStatus::Ok,
                Some(5532594),
                None,
                0,
                Some("2026-12-16T11:59:00Z"),
                "user",
            )),
            none(),
        ),
        game(
            "badpin",
            Some("2026-12-15"),
            Some(row(ArtStatus::Failed, Some(5), None, 1, None, "user")),
            none(),
        ),
        game(
            "cleared",
            Some("2026-12-15"),
            Some(row(ArtStatus::Cleared, Some(5), None, 0, None, "user")),
            none(),
        ),
        game(
            "ambiguous",
            Some("2026-12-15"),
            Some(row(
                ArtStatus::None,
                None,
                None,
                0,
                Some("2026-12-01T00:00:00Z"),
                "ambiguous",
            )),
            none(),
        ),
    ];
    let p = desc(&planner::plan(&games, now, 200));
    assert_eq!(p[..3], ["poster:pin", "logo:pin", "backdrop:pin"]);
    assert_eq!(
        p[3..6],
        ["poster:auto", "logo:auto", "backdrop:auto"],
        "then matched games' images"
    );
    assert!(p[6] == "resolve:new" || p[6..].contains(&"resolve:ambiguous".to_string()));
    assert!(!p.contains(&"resolve:pin".to_string()), "a user row is never resolved");
    assert!(p.iter().all(|t| !t.ends_with(":badpin")), "a failed pin is left alone");
    assert!(p.iter().all(|t| !t.ends_with(":cleared")));
}

#[test]
fn a_pinned_row_that_is_not_due_yet_is_still_fetched_and_one_with_images_is_not() {
    let now = Instant::parse("2026-12-16T12:00:00Z").unwrap();
    let pin = row(ArtStatus::Ok, Some(5), None, 0, None, "user");
    let done: HashMap<ArtRole, SgdbRoleRow> = ArtRole::ALL
        .iter()
        .map(|r| (*r, SgdbRoleRow::new(ArtStatus::Ok)))
        .collect();
    assert!(planner::plan(&[game("p", None, Some(pin.clone()), done)], now, 200).is_empty());
    assert_eq!(
        desc(&planner::plan(&[game("p", None, Some(pin), HashMap::new())], now, 200)),
        ["poster:p", "logo:p", "backdrop:p", "icon:p", "landscape:p"]
    );
}

// ---- PrefsTest ----

fn key() -> GameKey {
    GameKey::new("steam", "1")
}

fn body(pref: &str, value: &str) -> String {
    format!(r#"{{"game":{{"source":"steam","source_game_id":"1"}},"pref":"{pref}","value":{value}}}"#)
}

#[test]
fn bodies_parse_and_out_of_range_values_are_refused() {
    assert_eq!(
        prefs::parse_body(&body("rating", "4")),
        Ok(PrefDecision::new(key(), Pref::Rating, 4))
    );
    assert_eq!(
        prefs::parse_body(&body("favourite", "0")),
        Ok(PrefDecision::new(key(), Pref::Favourite, 0))
    );
    assert_eq!(
        prefs::parse_body(&body("bookmark", "1")),
        Ok(PrefDecision::new(key(), Pref::Bookmark, 1))
    );
    for bad in [
        body("rating", "6"),
        body("rating", "-1"),
        body("rating", "2.5"),
        body("favourite", "2"),
        body("rating", "\"3\""),
        body("stars", "3"),
        "{}".into(),
        "nope".into(),
        body("platform", "12"),
    ] {
        assert!(prefs::parse_body(&bad).is_err(), "accepted {bad}");
    }
    assert_eq!(prefs::parse(&obj(&body("rating", "9"))), None);
    let correction = PrefDecision::platform(key(), "steam", vec![12, 49]);
    assert_eq!(
        prefs::parse_body(&playd_core::json::org_json_string(&Value::Object(correction.payload()))),
        Ok(correction)
    );
}

#[test]
fn the_observation_is_a_manual_pref_that_round_trips() {
    let d = PrefDecision::new(key(), Pref::Rating, 3);
    let o = prefs::to_observation(&d, Instant::parse("2026-12-18T10:00:00Z").unwrap(), "u1");
    assert_eq!(o.source, "manual");
    assert_eq!(o.kind, Kind::Pref);
    assert_eq!(o.dedupe_key.as_deref(), Some("pref:u1"));
    assert_eq!(prefs::parse(&o.payload), Some(d));
    assert_eq!(Kind::parse("pref"), Some(Kind::Pref));
}

#[test]
fn the_latest_decision_of_each_pref_wins_whatever_the_row_order() {
    let other = GameKey::new("psn", "X");
    let s = |id: i64, at: &str, d: PrefDecision| StoredPref {
        id,
        observed_at: at.into(),
        decision: d,
    };
    let p = prefs::current(&[
        s(3, "2026-12-18T10:00:02Z", PrefDecision::new(key(), Pref::Rating, 2)),
        s(
            1,
            "2026-12-18T10:00:00Z",
            PrefDecision::new(other.clone(), Pref::Rating, 5),
        ),
        s(2, "2026-12-18T10:00:01Z", PrefDecision::new(key(), Pref::Favourite, 1)),
        s(4, "2026-12-18T10:00:03Z", PrefDecision::new(other, Pref::Bookmark, 1)),
        s(5, "2026-12-18T10:00:04Z", PrefDecision::new(key(), Pref::Bookmark, 0)),
    ]);
    assert_eq!(
        p,
        GamePrefs {
            rating: 2,
            favourite: true,
            bookmark: false,
            set: [Pref::Rating, Pref::Favourite, Pref::Bookmark].into_iter().collect(),
            platform_overrides: Default::default(),
        }
    );
    assert_eq!(prefs::current(&[]), GamePrefs::default());
}

#[test]
fn saved_art_roles_apply_and_reset_independently() {
    use playd_core::art::image_choice::ImageChoices;
    use playd_core::report::art_view::{GameArt, SgdbInfo, SgdbMatchInfo, apply_choices};
    let key = steam();
    let original = GameArt {
        sgdb: Some(SgdbInfo {
            id: Some(42),
            name: Some("Portal 2".into()),
            cleared: false,
        }),
        match_: Some(SgdbMatchInfo {
            source: key.source.clone(),
            source_game_id: key.source_game_id.clone(),
            status: ArtStatus::Ok,
            sgdb_id: Some(42),
            name: Some("Portal 2".into()),
            how: None,
        }),
        logo: Some(ArtRef::new("original", 500, 100, None)),
        ..GameArt::default()
    };
    let mut saved = ImageChoices::default();
    assert_eq!(apply_choices(&saved, original.clone()), original);
    let mut id = ids();
    let mut expected = HashMap::new();
    for role in ArtRole::ALL {
        let choice = options(role).remove(0);
        saved.add(&choice.observations(&[steam()], t0(), &mut id)[0].payload);
        expected.insert(role, choice.ref_);
    }
    let mut art = apply_choices(&saved, original.clone());
    assert_eq!(art.custom_roles, ArtRole::ALL.into_iter().collect());
    assert_eq!(art.poster, expected[&ArtRole::Poster]);
    assert_eq!(art.logo, expected[&ArtRole::Logo]);
    assert_eq!(art.icon, expected[&ArtRole::Icon]);
    assert_eq!(art.backdrop, expected[&ArtRole::Backdrop]);
    assert_eq!(
        art.wide_images()[0],
        expected[&ArtRole::Landscape].as_ref().unwrap().src
    );
    saved.add(&ImageChoice::new(42, ArtRole::Logo).observations(&[key], t0(), &mut id)[0].payload);
    art.logo = original.logo.clone();
    art.custom_roles.remove(&ArtRole::Logo);
    assert_eq!(apply_choices(&saved, original), art);
}
