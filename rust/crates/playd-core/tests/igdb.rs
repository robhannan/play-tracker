//! Ported from `IgdbTest.kt` (WP16 R2d), the logic: the queries, parsing the trimmed real answers, the stored token,
//! external-id and name matching with its tie rules, trimming, and the planner. The run (`IgdbRun.run`, HTTP) is R5's.

use std::collections::BTreeSet;

use playd_core::art::ArtStatus;
use playd_core::igdb::meta;
use playd_core::igdb::run::{IgdbCreds, IgdbGameIn, IgdbMatchRow, IgdbPlan, parse_token, planner, stored_token};
use playd_core::igdb::{IgdbCandidate, IgdbConfidence, IgdbTtb, api, igdb_match, parse, platforms};
use playd_core::json::{JsonObject, OrgJson, Value, org_json_string};
use playd_core::model::GameKey;
use playd_core::zone::Instant;
use serde_json::json;

fn now() -> Instant {
    Instant::parse("2026-12-16T12:00:00Z").unwrap()
}

fn ago(days: i64) -> String {
    Instant {
        second: now().second - days * 86_400,
        nano: 0,
    }
    .to_string()
}

fn res(n: &str) -> String {
    let p = playd_golden::dir().join("fixtures/igdb").join(n);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

fn game(id: &str, name: &str, last: Option<&str>, m: Option<IgdbMatchRow>, fetched: Option<String>) -> IgdbGameIn {
    IgdbGameIn {
        key: GameKey::new("steam", id),
        name: name.into(),
        steam_app_id: None,
        psn_concept_id: None,
        xbox_title_id: None,
        platforms: vec![],
        last_played: last.map(str::to_string),
        match_: m,
        meta_fetched_at: fetched,
        year: None,
    }
}

fn row(
    status: ArtStatus,
    id: Option<i64>,
    name: Option<&str>,
    tries: i32,
    next: Option<String>,
    how: &str,
) -> IgdbMatchRow {
    IgdbMatchRow {
        status,
        igdb_id: id,
        name: name.map(str::to_string),
        tries,
        next_try: next,
        how: Some(how.into()),
    }
}

fn ok(id: i64) -> IgdbMatchRow {
    row(ArtStatus::Ok, Some(id), Some("N"), 0, None, "exact")
}

fn plan(games: &[IgdbGameIn]) -> IgdbPlan {
    planner::plan(games, now(), &[], &[])
}

#[test]
fn start_playing_schedules_only_missing_or_stale_metadata_without_matching() {
    let p = planner::plan(
        &[],
        now(),
        &[
            (10, None),
            (11, Some(now().to_string())),
            (12, Some("2024-01-01T00:00:00Z".into())),
        ],
        &[],
    );
    assert_eq!(p.details, [10, 12]);
    assert!(p.search.is_empty() && p.pinned.is_empty());
    let week_old = Some(ago(8));
    assert_eq!(
        planner::plan(&[], now(), &[(20, week_old.clone()), (21, week_old)], &[21]).details,
        [21]
    );
}

// ---- requests ----

#[test]
fn the_queries_are_apicalypse_with_quoted_values() {
    assert_eq!(
        api::steam(&["620".into(), "72850".into()]),
        "fields uid,game.name; where external_game_source = 1 & uid = (\"620\",\"72850\"); limit 500;"
    );
    assert_eq!(
        api::psn(&[10002684]),
        "fields uid,game.name; where external_game_source = 36 & uid = (\"10002684\"); limit 500;"
    );
    assert_eq!(api::x360_uid(1096157387), "66acd000-77fe-1000-9115-d802415608cb");
    assert!(
        api::xbox(&[1313671226])
            .contains("external_game_source = (11,31) & uid = (\"66acd000-77fe-1000-9115-d8024e4d083a\")")
    );
    assert_eq!(
        api::search("Tears \"of\" the \\ Kingdom™", false, false),
        "search \"Tears \\\"of\\\" the \\\\ Kingdom\"; fields name,first_release_date,platforms,game_type,parent_game,version_parent; where game_type = (0,4,8,9,10,11); limit 10;"
    );
    assert_eq!(
        api::person_search("Super Mario All-Stars", true, false),
        "search \"Super Mario All-Stars\"; fields name,cover.image_id,first_release_date,platforms,game_type,parent_game,version_parent; where game_type = (0,3,4,8,9,10,11); limit 10;"
    );
    assert_eq!(
        api::slug("portal-2"),
        "fields name; where slug = \"portal-2\"; limit 1;"
    );
    assert!(api::games(&[1, 2, 3]).ends_with("where id = (1,2,3); limit 3;"));
    assert_eq!(
        api::time_to_beat(&[1, 2]),
        "fields game_id,hastily,normally,completely,count; where game_id = (1,2); limit 2;"
    );
    assert_eq!(
        String::from_utf8(api::token_body("a&b", "c d")).unwrap(),
        "client_id=a%26b&client_secret=c+d&grant_type=client_credentials"
    );
    assert!(!(api::GAME_FIELDS.contains("storyline") || api::GAME_FIELDS.contains("total_rating")));
}

#[test]
fn parses_the_trimmed_real_answers() {
    let steam = parse::external(&res("ext_steam.json")).unwrap();
    assert_eq!(
        steam.iter().map(|e| (e.uid.as_str(), e.game_id)).collect::<Vec<_>>(),
        [("620", 72), ("72850", 472)]
    );
    let hits = parse::search(&res("search_oot.json")).unwrap();
    assert_eq!(hits.len(), 10);
    let find = |id: i64| hits.iter().find(|h| h.id == id).unwrap();
    assert_eq!(
        hits.iter()
            .find(|h| h.name == "The Legend of Zelda: Ocarina of Time")
            .unwrap()
            .id,
        1029
    );
    assert_eq!(find(172478).type_, 5);
    assert_eq!(find(1029).year, Some(1998));
    assert_eq!(
        find(1029).platforms.iter().copied().collect::<BTreeSet<_>>(),
        [5, 4, 416, 41].into()
    );
    assert!(!find(199421).dated);
    let ttb = parse::time_to_beat(&res("ttb.json")).unwrap();
    assert_eq!(
        ttb[&72],
        IgdbTtb {
            hastily: Some(16650),
            normally: Some(37309),
            completely: Some(97500),
            count: Some(37)
        }
    );
    assert_eq!(
        ttb[&113119],
        IgdbTtb {
            hastily: None,
            normally: Some(21600),
            completely: None,
            count: Some(3)
        }
    );
    assert_eq!(parse::slug(&res("slug.json")).unwrap().0, 72);
    assert_eq!(parse::games(&res("games.json")).unwrap().len(), 2);
    assert_eq!(parse::external("{}"), None);
    assert_eq!(parse::search("nope"), None);
    assert_eq!(parse::games("{}"), None);
    assert_eq!(parse::time_to_beat("x"), None);
    assert_eq!(
        parse::external(r#"[{"uid":"1","game":5},{"uid":"2"},{"game":{"id":3}}]"#)
            .unwrap()
            .len(),
        1
    );
}

// ---- the token ----

#[test]
fn a_stored_token_is_used_until_a_day_before_it_ends() {
    let n = now();
    let at = |s: i64| (n.second + s).to_string();
    assert_eq!(
        stored_token(Some("stored-token"), Some(&at(3 * 86_400)), n),
        Some("stored-token")
    );
    assert_eq!(
        stored_token(Some("stored-token"), Some(&at(12 * 3600)), n),
        None,
        "ends in 12 hours: renewed"
    );
    assert_eq!(stored_token(Some("x"), None, n), None);
    assert_eq!(stored_token(None, None, n), None);
    assert_eq!(stored_token(Some("x"), Some(&at(90_000)), n), Some("x"));
    // The token answer: kept with its end.
    let (token, expires) = parse_token(&res("token.json"), n).unwrap();
    assert_eq!(token, "test-token-not-real");
    assert_eq!(expires.second, n.second + 5_432_435);
    // Nothing printable carries the secret.
    let creds = IgdbCreds::new("client-abc".into(), "s3cr3t-value-xyz".into());
    assert!(!format!("{creds:?}").contains("s3cr3t"));
    let body = String::from_utf8(creds.body()).unwrap();
    assert!(body.contains("client_id=client-abc") && body.contains("client_secret=s3cr3t-value-xyz"));
}

#[test]
fn an_external_id_that_points_to_several_games_is_not_taken() {
    let rows = parse::external(
        r#"[{"uid":"9","game":{"id":1,"name":"A"}},{"uid":"9","game":{"id":2,"name":"B"}},{"uid":"9","game":{"id":1,"name":"A"}}]"#,
    )
    .unwrap();
    assert_eq!(igdb_match::single(&rows), None);
    assert_eq!(igdb_match::single(&rows[..1]).unwrap().game_id, 1);
    assert_eq!(
        igdb_match::single(&[rows[0].clone(), rows[2].clone()]).unwrap().game_id,
        1
    );
    assert_eq!(igdb_match::single(&[]), None);
}

// ---- name matching ----

struct C(IgdbCandidate);

fn c(id: i64, name: &str) -> C {
    C(IgdbCandidate {
        id,
        name: name.into(),
        year: Some(2000),
        platforms: vec![],
        type_: 0,
        dated: true,
        cover_id: None,
    })
}

impl C {
    fn year(mut self, y: Option<i32>) -> C {
        self.0.year = y;
        self
    }
    fn platforms(mut self, p: &[i32]) -> C {
        self.0.platforms = p.to_vec();
        self
    }
    fn type_(mut self, t: i32) -> C {
        self.0.type_ = t;
        self
    }
    fn undated(mut self) -> C {
        self.0.dated = false;
        self.0.year = None;
        self
    }
}

fn pick(name: &str, cs: Vec<C>, year: Option<i32>, our: &[&str]) -> playd_core::igdb::IgdbMatchResult {
    let cands: Vec<IgdbCandidate> = cs.into_iter().map(|c| c.0).collect();
    igdb_match::choose(name, year, &platforms::ids_for(our.iter().copied()), &cands)
}

fn conf(name: &str, cs: Vec<C>) -> IgdbConfidence {
    pick(name, cs, None, &[]).confidence
}

fn picked(name: &str, cs: Vec<C>, year: Option<i32>, our: &[&str]) -> Option<i64> {
    pick(name, cs, year, our).game.map(|g| g.id)
}

#[test]
fn mods_and_fan_projects_are_never_accepted() {
    assert_eq!(
        conf("Quest of Zorp Redux", vec![c(1, "Quest of Zorp Redux").type_(5)]),
        IgdbConfidence::None
    );
    assert_eq!(
        conf(
            "Quest of Zorp",
            vec![
                c(2, "Super Plumber 64: Quest of Zorp").type_(5),
                c(3, "Quest of Zorp Redux").type_(5)
            ]
        ),
        IgdbConfidence::None
    );
    assert_eq!(
        picked("Quest of Zorp", vec![c(2, "Quest of Zorp").type_(5)], None, &[]),
        None
    );
    for t in [1, 2, 3, 5, 6, 7, 12, 13, 14] {
        assert_eq!(
            picked("Quest of Zorp", vec![c(9, "Quest of Zorp").type_(t)], None, &[]),
            None,
            "type {t}"
        );
    }
    for t in [0, 4, 8, 9, 10, 11] {
        assert_eq!(
            picked("Quest of Zorp", vec![c(9, "Quest of Zorp").type_(t)], None, &[]),
            Some(9),
            "type {t}"
        );
    }
    let r = pick(
        "Quest of Zorp",
        vec![c(2, "Quest of Zorp").type_(5), c(3, "Quest of Zorp").type_(0)],
        None,
        &[],
    );
    assert_eq!(r.game.unwrap().id, 3);
    assert_eq!(r.confidence, IgdbConfidence::Exact);
    let real = parse::search(&res("search_oot.json")).unwrap();
    let none = BTreeSet::new();
    assert_eq!(
        igdb_match::choose("The Legend of Zelda: Ocarina of Time", None, &none, &real)
            .game
            .unwrap()
            .id,
        1029
    );
    assert_eq!(
        igdb_match::choose("Ocarina of Time Redux", None, &none, &real).confidence,
        IgdbConfidence::None
    );
    assert_eq!(
        igdb_match::choose("Super Mario 64: Ocarina of Time", None, &none, &real).confidence,
        IgdbConfidence::None
    );
}

#[test]
fn exact_beats_near_and_near_needs_one_answer_and_nothing_is_guessed() {
    assert_eq!(
        conf("Hades", vec![c(1, "Hades"), c(2, "Hades II")]),
        IgdbConfidence::Exact
    );
    let near = pick(
        "Quest of Zorp: Deluxe Edition",
        vec![c(1, "Quest of Zorp"), c(2, "Quest of Zorp 2")],
        None,
        &[],
    );
    assert_eq!(near.confidence, IgdbConfidence::Near);
    assert_eq!(near.game.unwrap().id, 1);
    assert_eq!(
        conf("Quest of Zorp for PS5", vec![c(1, "The Quest of Zorp")]),
        IgdbConfidence::Near
    );
    assert_eq!(
        conf("Quest of Zorp", vec![c(1, "Quest of Zorp 2"), c(2, "Zorp")]),
        IgdbConfidence::None
    );
    assert_eq!(conf("", vec![c(1, "x")]), IgdbConfidence::None);
    assert_eq!(conf("Zorp", vec![]), IgdbConfidence::None);
    assert_eq!(
        picked("QUEST of Zorp™", vec![c(1, "Quest of Zorp")], None, &[]),
        Some(1)
    );
    assert_eq!(
        conf("Quest of Zorp", vec![c(1, "Quest of Zorp"), c(2, "Quest of Zorp")]),
        IgdbConfidence::Ambiguous
    );
    assert_eq!(
        pick(
            "Quest of Zorp",
            vec![
                c(1, "Quest of Zorp").platforms(&[6]),
                c(2, "Quest of Zorp").platforms(&[6])
            ],
            None,
            &["pc"]
        )
        .confidence,
        IgdbConfidence::Ambiguous
    );
    assert_eq!(
        picked("Zorp", vec![c(1, "Zorp"), c(1, "Zorp")], None, &[]),
        Some(1),
        "the same game twice is one"
    );
}

#[test]
fn ties_are_broken_by_year_then_platform_then_main_game_then_release_date() {
    let old = || c(1, "Hadeon").year(Some(1995)).platforms(&[6]);
    let new = || c(2, "Hadeon").year(Some(2020)).platforms(&[130, 6, 14]);
    assert_eq!(
        picked("Hadeon", vec![old(), new()], Some(2020), &[]),
        Some(2),
        "year known"
    );
    assert_eq!(
        pick("Hadeon", vec![old(), new()], Some(2001), &[]).confidence,
        IgdbConfidence::Ambiguous
    );
    assert_eq!(
        picked("Hadeon", vec![old(), new()], None, &["switch"]),
        Some(2),
        "our platform overlaps one"
    );
    assert_eq!(picked("Hadeon", vec![old(), new()], None, &["mac"]), Some(2), "Mac too");
    assert_eq!(
        pick("Hadeon", vec![old(), new()], None, &["pc"]).confidence,
        IgdbConfidence::Ambiguous
    );
    assert_eq!(
        pick("Hadeon", vec![old(), new()], None, &["ps5"]).confidence,
        IgdbConfidence::Ambiguous
    );
    let main = || c(3, "Zorp: Origins").platforms(&[4]).type_(0);
    let remake = || c(4, "Zorp: Origins").platforms(&[508]).type_(8);
    assert_eq!(
        picked("Zorp: Origins", vec![main(), remake()], None, &[]),
        Some(3),
        "main game preferred"
    );
    assert_eq!(
        picked("Zorp: Origins", vec![main(), remake()], None, &["switch2"]),
        Some(4),
        "platform first"
    );
    assert_eq!(
        picked("Zorp Jr", vec![c(5, "Zorp Jr").undated(), c(6, "Zorp Jr")], None, &[]),
        Some(6)
    );
    assert_eq!(
        conf("Zorp Jr", vec![c(5, "Zorp Jr").undated(), c(7, "Zorp Jr").undated()]),
        IgdbConfidence::Ambiguous
    );
    assert_eq!(platforms::ids_for(["ps5", "ps4"]), [167, 48].into());
    assert_eq!(platforms::ids_for(["xbox"]), [49, 169, 12].into());
    assert_eq!(platforms::ids_for(["android"]), [34].into());
    assert_eq!(platforms::ids_for(["pc", "steam", "deck"]), [6].into());
    assert!(platforms::ids_for(["tv"]).is_empty());
}

// ---- trimming ----

fn obj(v: Value) -> JsonObject {
    v.as_object().unwrap().clone()
}

#[test]
fn trimming_keeps_only_what_the_page_uses_and_stays_small() {
    let g = parse::games(&res("games.json"))
        .unwrap()
        .into_iter()
        .find(|o| o.opt_long_or("id", 0) == 72)
        .unwrap();
    let ttb = parse::time_to_beat(&res("ttb.json")).unwrap()[&72];
    let j = meta::trim(&g, Some(&ttb));
    let text = org_json_string(&Value::Object(j.clone()));
    assert!((1000..=2500).contains(&text.len()), "{}", text.len());
    assert!(org_json_string(&Value::Object(g.clone())).len() > 4000);
    for dropped in [
        "storyline",
        "slug",
        "release_dates",
        "involved_companies",
        "aggregated_rating",
        "total_rating",
        "human",
        "\"id\"",
        "platforms",
    ] {
        assert!(!text.contains(dropped), "{dropped}");
    }
    let i = meta::parse(Some(&text)).unwrap();
    assert_eq!(i.name, "Portal 2");
    assert!(
        i.summary
            .as_deref()
            .unwrap()
            .starts_with("Sequel to the acclaimed Portal")
    );
    assert_eq!(i.released, Some(1303084800));
    assert_eq!(i.release_date().unwrap().to_string(), "2011-04-18");
    assert_eq!(i.genres, ["Platform", "Puzzle", "Adventure"]);
    assert_eq!(i.themes, ["Action", "Science fiction", "Comedy"]);
    assert_eq!(
        i.modes,
        ["Single player", "Multiplayer", "Co-operative", "Split screen"]
    );
    assert_eq!(i.perspectives, ["First person"]);
    assert_eq!(i.developers, ["Valve"]);
    assert_eq!(i.publishers, ["Valve", "Electronic Arts"]);
    assert_eq!(i.series, ["Portal"]);
    assert_eq!((i.critic_score, i.critic_count), (Some(92), Some(9)));
    assert_eq!((i.user_score, i.user_count), (Some(91), Some(4571)));
    assert_eq!(i.igdb_url.as_deref(), Some("https://www.igdb.com/games/portal-2"));
    assert_eq!(i.official_url.as_deref(), Some("http://www.thinkwithportals.com/"));
    assert_eq!(i.steam_url.as_deref(), Some("https://store.steampowered.com/app/620"));
    assert_eq!(i.wiki_url.as_deref(), Some("https://en.wikipedia.org/wiki/Portal_2"));
    assert_eq!(i.trailers.len(), 3);
    assert_eq!(i.trailers[0].video_id, "mC_u9ZwlIUc");
    assert_eq!(i.similar.len(), 8);
    assert_eq!(i.similar[0].id, 16992);
    assert_eq!(
        i.addons.iter().map(|a| a.name.as_str()).collect::<Vec<_>>(),
        ["Portal 2: Peer Review", "Portal 2: In Motion"]
    );
    assert_eq!(i.ttb, Some(ttb));
    let date = |p: i32| i.releases.iter().find(|r| r.0 == p).map(|r| r.1);
    assert_eq!(date(6), Some(1303084800));
    assert_eq!(date(14), Some(1303084800));
    assert_eq!(date(9), Some(1303257600));
    assert_eq!(date(3), Some(1393372800));
    assert_eq!(date(130), Some(1656374400));
    let mut sorted = i.releases.clone();
    sorted.sort_by_key(|r| r.1);
    assert_eq!(sorted, i.releases);
    assert_eq!(meta::genres_column(&j).as_deref(), Some("Platform|Puzzle|Adventure"));
    assert_eq!(meta::released_column(&j).as_deref(), Some("2011-04-18"));
    assert_eq!(
        meta::brief(Some("Platform|Puzzle|Adventure"), Some("2011-04-18")).genres,
        ["Platform", "Puzzle", "Adventure"]
    );
}

#[test]
fn trimming_caps_everything_and_drops_unsafe_values() {
    let dlcs: Vec<Value> = (1..=30)
        .map(|n| {
            let mut o = json!({"id": 100 + n, "name": format!("D{n}")});
            match n {
                2 => {
                    o["first_release_date"] = json!(1717804800);
                    o["cover"] = json!({"image_id": "co2abc"});
                }
                3 => o["cover"] = json!({"image_id": "co3xyz"}),
                4 => o["cover"] = json!({"image_id": "bad id\""}),
                _ => {}
            }
            o
        })
        .collect();
    let videos: Vec<Value> = ["abc", "OK_video-1", "bad id!", "OK_video-2", "OK_video-3", "OK_video-4"]
        .iter()
        .map(|v| json!({"video_id": v, "name": "T"}))
        .collect();
    let big = obj(json!({
        "id": 1, "name": "N".repeat(300), "summary": "word ".repeat(600),
        "genres": (1..=20).map(|n| json!({"name": format!("Genre {n}")})).collect::<Vec<_>>(),
        "similar_games": (1..=30).map(|n| json!({"id": n, "name": format!("S{n}")})).collect::<Vec<_>>(),
        "dlcs": dlcs,
        "expansions": [{"id": 101, "name": "dup of D1"}],
        "involved_companies": (1..=9).map(|n| json!({"developer": true, "company": {"name": format!("Dev {n}")}})).collect::<Vec<_>>(),
        "videos": videos,
        "url": "https://evil.example/games/x", "rating": 150, "aggregated_rating": -3, "rating_count": 0,
        "websites": [
            {"type": 1, "url": "javascript:alert(1)"},
            {"type": 13, "url": "https://store.steampowered.com/app/1\" onclick=\"x"},
            {"type": 3, "url": "https://en.wikipedia.org/wiki/X"}
        ],
        "release_dates": [{"platform": 99999, "date": 5}, {"platform": 6, "date": 9}, {"platform": 6, "date": 3}]
    }));
    let j = meta::trim(&big, None);
    let i = meta::parse(Some(&org_json_string(&Value::Object(j.clone())))).unwrap();
    assert_eq!(i.name.chars().count(), 90);
    let summary = i.summary.as_deref().unwrap();
    assert!(summary.encode_utf16().count() <= meta::MAX_SUMMARY && summary.ends_with('…'));
    assert_eq!(i.genres.len(), 6);
    assert_eq!(i.similar.len(), 8);
    assert_eq!(i.addons.len(), 20);
    assert_eq!(
        i.addons.iter().filter(|a| a.id == 101).count(),
        1,
        "a duplicate id is listed once"
    );
    let addon = |id: i64| i.addons.iter().find(|a| a.id == id).unwrap();
    assert_eq!(addon(102).released, Some(1717804800));
    assert_eq!(addon(103).released, None);
    assert_eq!(addon(102).cover.as_deref(), Some("co2abc"));
    assert_eq!(
        (addon(103).released, addon(103).cover.as_deref()),
        (None, Some("co3xyz"))
    );
    assert_eq!(addon(104).cover, None, "an unsafe image id is dropped");
    assert_eq!(j.opt_int_or("v", 0), 3);
    for f in [
        "dlcs.first_release_date",
        "expansions.first_release_date",
        "dlcs.cover.image_id",
        "expansions.cover.image_id",
    ] {
        assert!(api::GAME_FIELDS.contains(f), "{f}");
    }
    assert_eq!(i.developers.len(), 4);
    assert_eq!(
        i.trailers.iter().map(|t| t.video_id.as_str()).collect::<Vec<_>>(),
        ["OK_video-1", "OK_video-2", "OK_video-3"]
    );
    assert_eq!(i.igdb_url, None);
    assert_eq!(i.official_url, None);
    assert_eq!(i.steam_url, None);
    assert_eq!(i.wiki_url.as_deref(), Some("https://en.wikipedia.org/wiki/X"));
    assert_eq!((i.critic_score, i.user_score, i.user_count), (None, None, None));
    assert_eq!(i.releases, [(6, 3)]);
    assert_eq!(meta::parse(Some("{}")), None);
    assert_eq!(meta::parse(Some("not json")), None);
    assert_eq!(meta::parse(None), None);
    assert!(!meta::parse(Some(r#"{"n":"X"}"#)).unwrap().has_content());
    assert_eq!(meta::cover_id(&obj(json!({"cover": {"image_id": "../bad"}}))), None);
    assert_eq!(meta::cover_id(&JsonObject::new()), None);
}

// ---- planner ----

#[test]
fn the_users_pins_come_first_then_the_most_recently_played() {
    let user = |id: i64| row(ArtStatus::Ok, Some(id), None, 0, None, "user");
    let p = plan(&[
        game("old", "Old", Some("2025-01-01"), None, None),
        game("recent", "Recent", Some("2026-12-15"), None, None),
        game("never", "Never", None, None, None),
        game("mid", "Mid", Some("2026-10-01"), None, None),
        game("pin", "Pin", Some("2020-01-01"), Some(user(5)), None),
        game("pin2", "Pin 2", None, Some(user(6)), Some(ago(10))),
    ]);
    assert_eq!(p.pinned_details, [5]);
    assert_eq!(
        p.search
            .iter()
            .map(|g| g.key.source_game_id.as_str())
            .collect::<Vec<_>>(),
        ["recent", "mid", "old", "never"]
    );
    assert!(p.pinned_to(5).is_some());
}

#[test]
fn matches_wait_for_their_retry_and_details_refresh_after_180_days() {
    let at = |s: i64| {
        Some(
            Instant {
                second: now().second + s,
                nano: 0,
            }
            .to_string(),
        )
    };
    let p = plan(&[
        game("fresh", "fresh", None, Some(ok(1)), Some(ago(10))),
        game("stale", "stale", Some("2026-12-01"), Some(ok(2)), Some(ago(200))),
        game("missing", "missing", Some("2026-12-10"), Some(ok(3)), None),
        game(
            "none-wait",
            "none-wait",
            None,
            Some(row(ArtStatus::None, None, None, 0, at(3 * 86_400), "none")),
            None,
        ),
        game(
            "none-due",
            "none-due",
            None,
            Some(row(ArtStatus::None, None, None, 0, at(-1), "ambiguous")),
            None,
        ),
        game(
            "failed-wait",
            "failed-wait",
            None,
            Some(row(ArtStatus::Failed, None, None, 1, at(3600), "failed")),
            None,
        ),
        game(
            "failed-due",
            "failed-due",
            None,
            Some(row(ArtStatus::Failed, None, None, 1, at(-3600), "failed")),
            None,
        ),
        game(
            "badpin",
            "badpin",
            None,
            Some(row(ArtStatus::Failed, Some(9), None, 1, None, "user")),
            None,
        ),
        game(
            "slug",
            "slug",
            None,
            Some(row(ArtStatus::Ok, None, Some("portal-2"), 0, None, "user")),
            None,
        ),
        game(
            "slug-failed",
            "slug-failed",
            None,
            Some(row(ArtStatus::Failed, None, Some("nope"), 1, None, "user")),
            None,
        ),
    ]);
    assert_eq!(p.details, [3, 2], "most recent first");
    let search: BTreeSet<&str> = p.search.iter().map(|g| g.key.source_game_id.as_str()).collect();
    assert_eq!(search, ["none-due", "failed-due"].into());
    assert_eq!(
        p.slugs
            .iter()
            .map(|g| g.key.source_game_id.as_str())
            .collect::<Vec<_>>(),
        ["slug"]
    );
    assert!(planner::meta_due(None, now(), planner::META_REFRESH));
    assert!(planner::meta_due(Some(&ago(200)), now(), planner::META_REFRESH));
    assert!(!planner::meta_due(Some(&ago(10)), now(), planner::META_REFRESH));
    assert!(plan(&[game("a", "a", None, Some(ok(1)), Some(ago(10)))]).is_empty());
}
