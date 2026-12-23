//! WP16 R5c: `AchItemsTest`'s and `XboxUnknownTest`'s run cases over `ach::runs` (the fetch loops), with the same
//! fixtures, scripted answers, caps, spacing and error texts.
use playd_core::ach::items::ItemCand;
use playd_core::ach::row::{AchBudget, AchLimits};
use playd_core::ach::runs;
use playd_core::ach::{items_psn, row};
use playd_core::http::{Http, HttpRequest, HttpResult};
use playd_core::sources::Secrets;
use playd_core::sources::xbox::XboxTitle;
use playd_core::zone::{Instant, Zone};
use std::collections::{BTreeMap, HashMap, HashSet};

fn now() -> Instant {
    Instant::parse("2026-12-16T12:00:00Z").unwrap()
}

fn res(name: &str) -> String {
    let p = playd_golden::dir()
        .join("../../android/core/src/testFixtures/resources/ach")
        .join(name);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

#[derive(Default)]
struct Script {
    results: Vec<HttpResult>,
    urls: Vec<String>,
    headers: Vec<Vec<(String, String)>>,
}

impl Script {
    fn new(results: Vec<HttpResult>) -> Script {
        Script {
            results,
            ..Script::default()
        }
    }
}

impl Http for Script {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        self.urls.push(req.url.clone());
        self.headers.push(req.headers.clone());
        self.results.remove(0)
    }
}

fn ok(body: &str) -> HttpResult {
    ok_left(body, None)
}

fn ok_left(body: &str, remaining: Option<i32>) -> HttpResult {
    let mut headers = BTreeMap::new();
    if let Some(r) = remaining {
        headers.insert("x-ratelimit-remaining".to_string(), r.to_string());
    }
    HttpResult::Ok {
        status: 200,
        body: body.into(),
        headers,
        set_cookies: vec![],
    }
}

fn fail(status: i32, body: &str) -> HttpResult {
    HttpResult::Failure {
        status,
        body: body.into(),
        headers: BTreeMap::new(),
    }
}

fn lim(req: i32) -> AchLimits {
    lim_bytes(req, 1_000_000)
}

fn lim_bytes(req: i32, bytes: i64) -> AchLimits {
    AchLimits::new(req, bytes, 60_000, Box::new(|| 0))
}

fn cand(source: &str, id: &str, earned: i32, total: i32, extra: Option<&str>) -> ItemCand {
    ItemCand {
        source: source.into(),
        id: id.into(),
        last_played: None,
        earned,
        total: Some(total),
        extra: extra.map(str::to_string),
    }
}

fn statuses(r: &[playd_core::ach::items::ItemResult]) -> Vec<&str> {
    r.iter().map(|r| r.status.as_str()).collect()
}

#[test]
fn steam_percentages_and_the_requests() {
    let mut http = Script::new(vec![
        ok(&res("steam_player.json")),
        fail(
            400,
            r#"{"playerstats":{"error":"Requested app has no stats","success":false}}"#,
        ),
    ]);
    let picks = [cand("steam", "480", 2, 4, None), cand("steam", "7", 1, 2, None)];
    let o = runs::steam_items(&mut http, "KEY", "765", &picks, &mut lim(10), now(), &mut |_| {});
    assert!(http.urls[0].contains("appid=480") && http.urls[0].contains("l=english"));
    assert_eq!(statuses(&o.results), ["ok", "none"]);
    assert!(o.results[0].story_candidate, "the ending reads as a story candidate");
    assert_eq!(o.items.len(), 4);
    assert_eq!(o.error, None);
    let mut r = Script::new(vec![ok(&res("steam_percent.json"))]);
    let ro = runs::steam_rarity(&mut r, &["480".to_string()], &mut lim(3), &mut |_| {});
    assert!(r.urls[0].contains("GetGlobalAchievementPercentagesForApp/v2/?gameid=480") && !r.urls[0].contains("key="));
    assert_eq!(ro.by_app[0].0, "480");
    assert_eq!(ro.by_app[0].1.len(), 4);
}

#[test]
fn steam_items_stop_on_private_profile_and_respect_the_request_cap() {
    let mut private = Script::new(vec![fail(
        403,
        r#"{"playerstats":{"error":"Profile is not public","success":false}}"#,
    )]);
    let one = [cand("steam", "1", 1, 2, None)];
    let o = runs::steam_items(&mut private, "K", "1", &one, &mut lim(5), now(), &mut |_| {});
    assert!(o.error.unwrap().contains("private"));
    let ten: Vec<ItemCand> = (1..=10).map(|i| cand("steam", &i.to_string(), 1, 2, None)).collect();
    let mut http = Script::new((0..10).map(|_| ok(&res("steam_player.json"))).collect());
    let o = runs::steam_items(&mut http, "K", "1", &ten, &mut lim(3), now(), &mut |_| {});
    assert_eq!(http.urls.len(), 3);
    assert_eq!(o.results.len(), 3);
    assert!(o.notes.contains(&"budget reached".to_string()));
    let mut big = Script::new((0..5).map(|_| ok(&res("steam_player.json"))).collect());
    let o = runs::steam_items(
        &mut big,
        "K",
        "1",
        &ten[..5],
        &mut lim_bytes(10, 100),
        now(),
        &mut |_| {},
    );
    assert_eq!(o.results.len(), 1, "byte cap");
    let mut gaps = vec![];
    let mut two = Script::new((0..2).map(|_| ok(&res("steam_player.json"))).collect());
    runs::steam_items(&mut two, "K", "1", &ten[..2], &mut lim(10), now(), &mut |g| {
        gaps.push(g)
    });
    assert_eq!(gaps, [250]);
    let mut limited = Script::new(vec![HttpResult::RateLimited {
        retry_after_seconds: Some(5),
    }]);
    let o = runs::steam_items(&mut limited, "K", "1", &one, &mut lim(5), now(), &mut |_| {});
    assert!(o.error.unwrap().contains("429"));
}

fn psn_picks() -> [ItemCand; 2] {
    [
        cand("psn", "PPSA1", 1, 4, Some("NPWR1_00|ps5")),
        cand("psn", "CUSA2", 1, 4, Some("NPWR2_00|ps4")),
    ]
}

#[test]
fn psn_run_uses_the_right_service_name_and_two_requests_per_set() {
    let defs = res("psn_defs.json");
    let earned = res("psn_earned.json");
    let mut http = Script::new(vec![ok(&defs), ok(&earned), ok(&defs), ok(&earned)]);
    let mut gaps = vec![];
    let picks = psn_picks();
    let o = runs::psn_items(&mut http, "TOKEN", &picks, &mut lim(12), now(), &mut |g| gaps.push(g));
    assert_eq!(http.urls.len(), 4);
    assert_eq!(
        http.urls[0],
        "https://m.np.playstation.com/api/trophy/v1/npCommunicationIds/NPWR1_00/trophyGroups/all/trophies?npServiceName=trophy2"
    );
    assert_eq!(
        http.urls[1],
        "https://m.np.playstation.com/api/trophy/v1/users/me/npCommunicationIds/NPWR1_00/trophyGroups/all/trophies?npServiceName=trophy2"
    );
    assert!(http.urls[2].ends_with("npServiceName=trophy"));
    assert!(
        http.headers
            .iter()
            .all(|h| h.contains(&("Authorization".to_string(), "Bearer TOKEN".to_string())))
    );
    assert_eq!(gaps, [1100, 1100, 1100]);
    assert_eq!(o.items.len(), 8);
    assert_eq!(statuses(&o.results), ["ok", "ok"]);
    assert!(o.results[0].story_candidate);
    // the cap counts both requests: 3 left is room for one set only
    let mut h2 = Script::new(vec![ok(&defs), ok(&earned)]);
    let o2 = runs::psn_items(&mut h2, "T", &picks, &mut lim(3), now(), &mut |_| {});
    assert_eq!(h2.urls.len(), 2);
    assert_eq!(o2.results.len(), 1);
    // paged definitions are followed
    let mut h3 = Script::new(vec![
        ok(r#"{"trophies":[{"trophyId":0,"trophyName":"A"}],"nextOffset":1}"#),
        ok(r#"{"trophies":[{"trophyId":1,"trophyName":"B"}]}"#),
        ok(r#"{"trophies":[]}"#),
    ]);
    let o3 = runs::psn_items(&mut h3, "T", &picks[..1], &mut lim(12), now(), &mut |_| {});
    assert_eq!(o3.items.iter().map(|i| i.name.as_str()).collect::<Vec<_>>(), ["A", "B"]);
    assert!(h3.urls[1].contains("offset=1"));
}

#[test]
fn psn_failures_end_or_skip() {
    let picks = [
        cand("psn", "PPSA1", 1, 4, Some("NPWR1_00|ps5")),
        cand("psn", "PPSA2", 1, 4, Some("NPWR2_00|ps5")),
    ];
    let denied = runs::psn_items(
        &mut Script::new(vec![fail(403, "TOKEN")]),
        "TOKEN",
        &picks,
        &mut lim(12),
        now(),
        &mut |_| {},
    );
    let e = denied.error.unwrap();
    assert!(e.contains("rejected") && !e.contains("TOKEN"));
    assert!(denied.results.is_empty());
    let mut h = Script::new(vec![
        fail(404, ""),
        ok(&res("psn_defs.json")),
        ok(&res("psn_earned.json")),
    ]);
    let missing = runs::psn_items(&mut h, "T", &picks, &mut lim(12), now(), &mut |_| {});
    assert_eq!(statuses(&missing.results), ["err", "ok"]);
    let mut limited = Script::new(vec![HttpResult::RateLimited {
        retry_after_seconds: Some(3),
    }]);
    let o = runs::psn_items(&mut limited, "T", &picks, &mut lim(12), now(), &mut |_| {});
    assert!(o.error.unwrap().contains("429"));
}

#[test]
fn psn_items_of_several_sets_do_not_collide_and_the_first_keeps_plain_ids() {
    let (d, e) = (res("psn_defs.json"), res("psn_earned.json"));
    let mut http = Script::new(vec![ok(&d), ok(&e), ok(&d), ok(&e), ok(&d), ok(&e)]);
    let pick = cand("psn", "CUSA20", 3, 12, Some("NPWR10_00,NPWR11_00,NPWR12_00|ps4"));
    let o = runs::psn_items(
        &mut http,
        "T",
        std::slice::from_ref(&pick),
        &mut lim(12),
        now(),
        &mut |_| {},
    );
    assert_eq!(http.urls.len(), 6);
    assert!(http.urls[2].contains("/npCommunicationIds/NPWR11_00/"));
    assert!(http.urls[4].contains("/npCommunicationIds/NPWR12_00/"));
    assert_eq!(statuses(&o.results), ["ok"]);
    let ids: HashSet<&str> = o.items.iter().map(|i| i.ach_id.as_str()).collect();
    assert_eq!(ids.len(), o.items.len());
    assert_eq!(o.items.len(), 12);
    assert!(o.items.iter().all(|i| i.source_game_id == "CUSA20"));
    assert!(["0", "1", "2", "3"].iter().all(|i| ids.contains(i)));
    assert!(ids.contains("NPWR11_00:1") && ids.contains("NPWR12_00:1"));
    assert!(
        o.items
            .iter()
            .filter(|i| i.ach_id.starts_with("NPWR11_00:") && i.ach_id != "NPWR11_00:3")
            .all(|i| i.group.is_none())
    );
    let dlc = o.items.iter().find(|i| i.ach_id == "NPWR11_00:3").unwrap();
    assert_eq!(dlc.group.as_deref(), Some("001"));
    // a missing later set fails the whole title (nothing half stored), the run goes on
    let mut h2 = Script::new(vec![ok(&d), ok(&e), fail(404, "")]);
    let o2 = runs::psn_items(
        &mut h2,
        "T",
        std::slice::from_ref(&pick),
        &mut lim(12),
        now(),
        &mut |_| {},
    );
    assert!(o2.items.is_empty());
    assert_eq!(statuses(&o2.results), ["err"]);
    // not started when its sets do not fit what is left of the run
    let mut h3 = Script::new(vec![ok(&d), ok(&e)]);
    let single = cand("psn", "PPSA1", 1, 4, Some("NPWR1_00|ps5"));
    let o3 = runs::psn_items(&mut h3, "T", &[single, pick], &mut lim(6), now(), &mut |_| {});
    assert_eq!(h3.urls.len(), 2);
    assert_eq!(o3.results.len(), 1);
}

#[derive(Default)]
struct MemSecrets(HashMap<String, String>);

impl Secrets for MemSecrets {
    fn get(&self, key: &str) -> Option<String> {
        self.0.get(key).cloned()
    }
    fn put(&mut self, key: &str, value: &str) {
        self.0.insert(key.into(), value.into());
    }
}

fn token_body(refresh: Option<&str>) -> String {
    match refresh {
        Some(r) => format!(
            r#"{{"access_token":"ACC","expires_in":3600,"refresh_token":"{r}","refresh_token_expires_in":5184000}}"#
        ),
        None => r#"{"access_token":"ACC","expires_in":3600}"#.into(),
    }
}

#[test]
fn refresh_token_request_rotation_and_rejection() {
    let mut secrets = MemSecrets(HashMap::from([("psn.refresh".to_string(), "OLDREFRESH".to_string())]));
    let mut gaps = vec![];
    let mut http = Script::new(vec![ok(&token_body(Some("NEWREFRESH")))]);
    let t = runs::psn_items_token(&mut http, &mut secrets, "OLDREFRESH", now(), &mut |g| gaps.push(g));
    assert_eq!(t.access.as_deref(), Some("ACC"));
    assert_eq!(secrets.get("psn.refresh").as_deref(), Some("NEWREFRESH"));
    assert_eq!(t.rotated_refresh_exp.as_deref(), Some("2027-02-14T12:00:00Z"));
    assert_eq!(http.urls.len(), 1);
    assert!(http.urls[0].ends_with("/oauth/token"));
    assert_eq!(gaps, [items_psn::GAP_MS]);
    assert!(!format!("{t:?}").contains("ACC"));
    // no rotation: the stored token stays
    let mut s2 = MemSecrets(HashMap::from([("psn.refresh".to_string(), "OLDREFRESH".to_string())]));
    let t2 = runs::psn_items_token(
        &mut Script::new(vec![ok(&token_body(None))]),
        &mut s2,
        "OLDREFRESH",
        now(),
        &mut |_| {},
    );
    assert_eq!(t2.access.as_deref(), Some("ACC"));
    assert_eq!(t2.rotated_refresh_exp, None);
    assert_eq!(s2.get("psn.refresh").as_deref(), Some("OLDREFRESH"));
    // rejected or failing: no token, nothing stored
    let t3 = runs::psn_items_token(
        &mut Script::new(vec![fail(400, "{}")]),
        &mut s2,
        "OLDREFRESH",
        now(),
        &mut |_| {},
    );
    assert!(t3.access.is_none() && t3.rejected);
    assert_eq!(s2.get("psn.refresh").as_deref(), Some("OLDREFRESH"));
    let t4 = runs::psn_items_token(
        &mut Script::new(vec![HttpResult::RateLimited {
            retry_after_seconds: Some(3),
        }]),
        &mut s2,
        "OLDREFRESH",
        now(),
        &mut |_| {},
    );
    assert!(t4.access.is_none() && !t4.rejected);
    assert!(t4.error.unwrap().contains("429"));
}

#[test]
fn tokenless_run_keeps_the_caps_and_the_rate() {
    let cands: Vec<ItemCand> = (1..=9)
        .map(|i| ItemCand {
            last_played: Some("2026-12-01".into()),
            ..cand("psn", &format!("G{i}"), 3, 10, Some(&format!("NPWR{i}_00|ps5")))
        })
        .collect();
    let max = (AchBudget::default().psn_item_requests / 2) as usize;
    let picks = items_psn::auth_plan(&cands, None, now(), max);
    assert_eq!(picks.len(), 6);
    let answers = || -> Vec<HttpResult> {
        (0..6)
            .flat_map(|_| [ok(&res("psn_defs.json")), ok(&res("psn_earned.json"))])
            .collect()
    };
    let mut gaps = vec![];
    let o = runs::psn_items(
        &mut Script::new(answers()),
        "ACC",
        &picks,
        &mut lim(12),
        now(),
        &mut |g| gaps.push(g),
    );
    assert_eq!(o.requests, 12);
    assert_eq!(o.results.len(), 6);
    assert!(
        gaps.len() == 11 && gaps.iter().all(|g| *g >= 1100),
        "every request after the first is spaced"
    );
    let o2 = runs::psn_items(
        &mut Script::new(answers()),
        "ACC",
        &picks,
        &mut lim(5),
        now(),
        &mut |_| {},
    );
    assert_eq!(o2.results.len(), 2);
}

fn title(id: &str, legacy: bool, modern: bool) -> XboxTitle {
    XboxTitle {
        legacy360: legacy,
        modern_devices: modern,
        ..XboxTitle::new(id, Some(&format!("T{id}")), 100)
    }
}

fn london() -> Zone {
    Zone::parse(Some("Europe/London")).unwrap()
}

fn set(ids: &[&str]) -> HashSet<String> {
    ids.iter().map(|s| s.to_string()).collect()
}

#[test]
fn xbox_one_fetch_serves_dates_and_items_once() {
    let mut http = Script::new(vec![
        ok_left(&res("xbox_360.json"), Some(100)),
        ok_left(&res("xbox_one.json"), Some(99)),
    ]);
    let (a, b) = (title("A", true, false), title("B", false, true));
    let o = runs::xbox_dates(
        &mut http,
        "KEY",
        "777",
        &[&a, &b],
        &mut lim(8),
        Some(100),
        now(),
        &london(),
        &set(&["B"]),
        &mut |_| {},
    );
    assert_eq!(http.urls.len(), 2, "one request per title");
    assert!(
        http.urls[0].ends_with("/achievements/x360/777/title/A")
            && http.urls[1].ends_with("/achievements/player/777/B")
    );
    assert_eq!(o.rows.iter().map(|r| r.title_id.as_str()).collect::<Vec<_>>(), ["A"]);
    assert_eq!(o.items.iter().map(|(k, _)| k.as_str()).collect::<Vec<_>>(), ["A", "B"]);
    assert_eq!(o.items[1].1.len(), 3);
    assert_eq!(o.remaining, Some(99));
    assert!(
        http.headers
            .iter()
            .all(|h| h.contains(&("X-Authorization".to_string(), "KEY".to_string())))
    );
}

#[test]
fn xbox_shared_remaining_guard() {
    let mut http = Script::new(vec![
        ok_left(&res("xbox_one.json"), Some(15)),
        ok_left(&res("xbox_one.json"), Some(14)),
    ]);
    let (a, b) = (title("A", false, true), title("B", false, true));
    let o = runs::xbox_dates(
        &mut http,
        "K",
        "1",
        &[&a, &b],
        &mut lim(8),
        Some(100),
        now(),
        &london(),
        &set(&["A", "B"]),
        &mut |_| {},
    );
    assert_eq!(http.urls.len(), 1);
    assert_eq!(o.items.iter().map(|(k, _)| k.as_str()).collect::<Vec<_>>(), ["A"]);
    assert!(o.notes.iter().any(|n| n.starts_with("rate budget low")));
    let none = runs::xbox_dates(
        &mut Script::default(),
        "K",
        "1",
        &[&a],
        &mut lim(8),
        Some(19),
        now(),
        &london(),
        &set(&["A"]),
        &mut |_| {},
    );
    assert_eq!(none.requests, 0);
    // a failed title is reported so the planner counts the try
    let f = runs::xbox_dates(
        &mut Script::new(vec![fail(404, "")]),
        "K",
        "1",
        &[&a],
        &mut lim(8),
        Some(100),
        now(),
        &london(),
        &set(&["A"]),
        &mut |_| {},
    );
    assert_eq!(f.failed, ["A"]);
    assert!(f.rows.is_empty());
}

#[test]
fn the_xbox_rows_of_a_handoff_are_the_title_history_counts() {
    let mut t = title("9", false, true);
    t.ach = Some(row::XboxAchievement {
        current: 3,
        total: 10,
        current_score: 30,
        total_score: 1000,
        percent: 30,
        base_completed: false,
    });
    let rows = row::xbox_rows(&[t], now());
    assert_eq!(rows.len(), 1);
    assert_eq!((rows[0].earned, rows[0].total), (3, Some(10)));
}
