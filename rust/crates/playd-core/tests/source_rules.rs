//! The Kotlin unit tests that pin the source parsers' rules (WP16 R2b), one module per Kotlin test class, each test named
//! after its Kotlin one in snake case. They read the same fixtures (`android/core/src/testFixtures/resources`).
//!
//! Not here: the tests of each source's `collect` with a scripted HTTP (`SteamSource`, `XboxSource`: `playd-host/tests/sources.rs`, R5b), `Fixes` and the
//! report pages (R3), the receiver routes (R4), derive (R2a) and `XboxDates` (R2c).

use std::collections::HashMap;

use playd_core::http::{Http, HttpRequest, HttpResult};
use playd_core::json::{JsonObject, OrgJson, Value, org_json_string};
use playd_core::model::{Kind, Observation};
use playd_core::sources::Secrets;
use playd_core::zone::Instant;

fn fixture(rel: &str) -> String {
    let p = playd_golden::dir()
        .join("../../android/core/src/testFixtures/resources")
        .join(rel);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

fn at(s: &str) -> Instant {
    Instant::parse(s).unwrap()
}

fn plus(i: Instant, seconds: i64) -> Instant {
    Instant {
        second: i.second + seconds,
        nano: i.nano,
    }
}

fn json(text: &str) -> JsonObject {
    serde_json::from_str(text).unwrap()
}

fn mins(o: &Observation) -> i32 {
    o.payload.opt_int("minutes")
}

fn id(o: &Observation) -> &str {
    o.source_game_id.as_deref().unwrap()
}

fn sub<'a>(o: &'a JsonObject, path: &[&str]) -> &'a JsonObject {
    path.iter()
        .fold(o, |o, k| o.opt_object(k).unwrap_or_else(|| panic!("no {k}")))
}

/// The observation survives the wire: `Observation.fromJson(JSONObject(it.toJson().toString()))`.
fn round_trips(o: &Observation) {
    let text = org_json_string(&Value::Object(o.to_json()));
    Observation::from_json(&json(&text)).unwrap();
}

mod steam_parse_test {
    use super::*;
    use playd_core::sources::steam::{self, SteamGame};

    fn t0() -> Instant {
        at("2026-12-15T10:00:00Z")
    }

    fn owned() -> Vec<SteamGame> {
        steam::parse_games(&fixture("steam/owned.json")).unwrap()
    }

    fn by(obs: &[Observation]) -> HashMap<String, &Observation> {
        obs.iter()
            .map(|o| (format!("{}/{}", id(o), o.platform.as_deref().unwrap()), o))
            .collect()
    }

    fn keys(obs: &[Observation]) -> std::collections::BTreeSet<String> {
        by(obs).into_keys().collect()
    }

    fn set(v: &[&str]) -> std::collections::BTreeSet<String> {
        v.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn first_run_emits_one_total_per_played_platform_and_nothing_for_unplayed() {
        let (obs, state) = steam::diff(&owned(), None, t0(), None);
        let m = by(&obs);
        assert_eq!(
            keys(&obs),
            set(&[
                "400/steam",
                "32360/deck",
                "39140/steam",
                "39140/deck",
                "8930/steam",
                "8930/mac"
            ])
        );
        assert!(obs.iter().all(|o| id(o) != "550"));
        assert_eq!(mins(m["400/steam"]), 757);
        assert_eq!(m["400/steam"].payload.opt_string("last_played"), "2013-06-03T19:17:53Z");
        assert_eq!(mins(m["32360/deck"]), 80);
        assert_eq!(mins(m["39140/deck"]), 4275);
        assert_eq!(mins(m["39140/steam"]), 5965 - 4275);
        assert_eq!(mins(m["8930/mac"]), 120);
        assert_eq!(mins(m["8930/steam"]), 180);
        for o in &obs {
            assert_eq!(o.source, "steam");
            assert_eq!(o.kind, Kind::Total);
            assert_eq!(o.observed_at, t0().iso());
            assert!(o.dedupe_key.as_deref().unwrap().starts_with("steam:"));
            round_trips(o);
        }
        let dedupe: std::collections::HashSet<_> = obs.iter().map(|o| &o.dedupe_key).collect();
        assert_eq!(dedupe.len(), obs.len());
        assert_eq!(sub(&state, &["games"]).len(), 4); // the unplayed game is not stored
    }

    #[test]
    fn unchanged_second_run_emits_nothing() {
        let (_, s1) = steam::diff(&owned(), None, t0(), None);
        let (obs, s2) = steam::diff(&owned(), Some(&s1), plus(t0(), 86_400), None);
        assert!(obs.is_empty());
        assert_eq!(s1, s2);
    }

    #[test]
    fn only_changed_platforms_are_emitted() {
        let (_, s1) = steam::diff(&owned(), None, t0(), None);
        let g: Vec<SteamGame> = owned()
            .into_iter()
            .map(|mut g| {
                if g.appid == 39140 {
                    g.forever += 30;
                    g.deck = Some(g.deck.unwrap() + 30);
                    g.last_played = Some(g.last_played.unwrap() + 5000);
                }
                g
            })
            .collect();
        let (obs, _) = steam::diff(&g, Some(&s1), plus(t0(), 3600), None);
        assert_eq!(keys(&obs), set(&["39140/deck"]));
        assert_eq!(mins(&obs[0]), 4305);
    }

    #[test]
    fn decreases_and_missing_games_are_recorded_not_emitted() {
        let (_, s1) = steam::diff(&owned(), None, t0(), None);
        let lower: Vec<SteamGame> = owned()
            .into_iter()
            .filter(|g| g.appid != 400)
            .map(|mut g| {
                if g.appid == 39140 {
                    g.forever = 4500;
                    g.deck = Some(3000);
                }
                g
            })
            .collect();
        let (obs, s2) = steam::diff(&lower, Some(&s1), plus(t0(), 3600), None);
        assert!(obs.is_empty());
        let ff = sub(&s2, &["games", "39140"]);
        assert_eq!(ff.opt_int("deck"), 3000);
        assert_eq!(ff.opt_int("steam"), 1500);
        assert_eq!(sub(&s2, &["games", "400"]).opt_int("steam"), 757); // missing game keeps its state
        // Coming back to the old value re-emits only what is above the lowered value, with the same key as before.
        let (back, _) = steam::diff(&owned(), Some(&s2), plus(t0(), 7200), None);
        assert_eq!(keys(&back), set(&["39140/steam", "39140/deck"]));
        assert_eq!(
            by(&back)["39140/deck"].dedupe_key.as_deref(),
            Some("steam:39140:deck:4275:1791071454")
        );
        assert!(back.iter().all(|o| mins(o) >= 0));
    }

    #[test]
    fn recent_only_updates_totals_of_listed_games() {
        let (_, s1) = steam::diff(&owned(), None, t0(), None);
        let recent = steam::parse_games(&fixture("steam/recent.json")).unwrap();
        assert_eq!(recent.len(), 2);
        assert_eq!(recent[1].deck, None);
        assert_eq!(recent[1].last_played, None);
        let (obs, s2) = steam::diff(&recent, Some(&s1), plus(t0(), 3600), None);
        let m = by(&obs);
        assert_eq!(keys(&obs), set(&["39140/deck", "400/steam"]));
        assert_eq!(mins(m["39140/deck"]), 4365);
        assert_eq!(mins(m["400/steam"]), 777);
        // Portal's response had no last_played or OS fields: its previous last_played is kept.
        assert_eq!(m["400/steam"].payload.opt_string("last_played"), "2013-06-03T19:17:53Z");
        assert_eq!(sub(&s2, &["games"]).len(), 4);
    }

    #[test]
    fn empty_recent_is_fine_and_zero_play_with_last_played_is_one_steam_total() {
        assert!(
            steam::parse_games(r#"{"response":{"total_count":0}}"#)
                .unwrap()
                .is_empty()
        );
        assert!(steam::parse_games(r#"{"response":{}}"#).unwrap().is_empty());
        let g = SteamGame {
            appid: 1,
            name: Some("X".into()),
            forever: 0,
            deck: Some(0),
            mac: Some(0),
            last_played: Some(1_700_000_000),
        };
        let (obs, _) = steam::diff(&[g], None, t0(), None);
        assert_eq!(obs.len(), 1);
        assert_eq!(mins(&obs[0]), 0);
        assert_eq!(obs[0].platform.as_deref(), Some("steam"));
        assert!(steam::parse_games("<html>").is_err());
    }

    #[test]
    fn placeholder_last_played_is_unknown_and_remainder_is_floored() {
        let g = |appid, name: &str, forever, deck, lp| SteamGame {
            appid,
            name: Some(name.into()),
            forever,
            deck: Some(deck),
            mac: Some(0),
            last_played: lp,
        };
        let (obs, _) = steam::diff(
            &[g(440, "TF2", 51, 0, Some(86_400)), g(2, "Y", 10, 20, None)],
            None,
            t0(),
            None,
        );
        let m = by(&obs);
        assert!(m["440/steam"].payload.is_null("last_played"));
        assert_eq!(mins(m["2/deck"]), 20);
        assert!(!m.contains_key("2/steam"));
    }
}

mod psn_parse_test {
    use super::*;
    use playd_core::sources::psn::{self, PsnAuthStep, PsnPage, PsnTitle};

    fn t0() -> Instant {
        at("2026-12-15T10:00:00Z")
    }

    fn page() -> PsnPage {
        psn::parse_page(&fixture("psn/titles.json")).unwrap()
    }

    fn by_id(obs: &[Observation]) -> HashMap<&str, &Observation> {
        obs.iter().map(|o| (id(o), o)).collect()
    }

    fn with(titles: &[PsnTitle], title_id: &str, f: impl Fn(&mut PsnTitle)) -> Vec<PsnTitle> {
        titles
            .iter()
            .cloned()
            .map(|mut t| {
                if t.title_id == title_id {
                    f(&mut t);
                }
                t
            })
            .collect()
    }

    fn ids(obs: &[Observation]) -> Vec<&str> {
        obs.iter().map(id).collect()
    }

    #[test]
    fn durations() {
        let m = |s: &str| psn::duration_minutes(Some(s));
        let sec = |s: &str| psn::duration_seconds(Some(s));
        assert_eq!(m("PT59.9S"), Some(0));
        assert_eq!(sec("PT59.9S"), Some(59));
        assert_eq!(m("PT69H47M12S"), Some(69 * 60 + 47));
        assert_eq!(m("PT3M20S"), Some(3));
        assert_eq!(sec("PT3M20S"), Some(200));
        assert_eq!(m("PT56S"), Some(0));
        assert_eq!(m("PT0S"), Some(0));
        assert_eq!(m("PT5H"), Some(300));
        assert_eq!(m("P2DT1H30M"), Some(2 * 1440 + 90));
        assert_eq!(m("PT60.5S"), Some(1));
        assert_eq!(sec("PT60.5S"), Some(60));
        assert_eq!(m("PT1.5H"), Some(90));
        assert_eq!(m("P1W"), Some(7 * 1440));
        assert_eq!(m("pt1m"), Some(1));
        assert_eq!(m("PT2894H"), Some(2894 * 60));
        assert_eq!(psn::duration_minutes(None), None);
        for bad in [
            "", "P", "PT", "PT1", "1H", "PT-5M", "P1M", "P1Y", "PT1H2", "garbage", "PT1S2M", "PT1H ago",
        ] {
            assert_eq!(m(bad), None, "{bad}");
        }
    }

    #[test]
    fn parse_page_fields_and_platforms() {
        let page = page();
        assert_eq!(page.titles.len(), 6);
        assert_eq!(page.total, Some(6));
        assert_eq!(page.next_offset, None);
        let m: HashMap<&str, &PsnTitle> = page.titles.iter().map(|t| (t.title_id.as_str(), t)).collect();
        assert_eq!(m["PPSA00001_00"].platform, "ps5");
        assert_eq!(m["PPSA00001_00"].category, "ps5_native_game");
        assert_eq!(m["CUSA00002_00"].platform, "ps4");
        assert_eq!(m["PPSA00001_00"].minutes, Some(4187));
        assert_eq!(m["PPSA00001_00"].play_count, Some(50));
        assert_eq!(m["PPSA00001_00"].last_played.as_deref(), Some("2026-12-08T17:00:17Z"));
        assert_eq!(m["PPSA00005_00"].last_played, None);
        assert_eq!(m["PPSA00006_00"].minutes, None);
        assert_eq!(psn::platform_of(Some("pspc_game")), None);
        assert_eq!(psn::platform_of(None), None);
        let other =
            psn::parse_page(r#"{"titles":[{"titleId":"X","category":"pspc_game","playDuration":"PT1H"}]}"#).unwrap();
        assert!(other.titles.is_empty()); // unknown category skipped
    }

    #[test]
    fn pagination_fields() {
        let p = |j: &str| psn::parse_page(j).unwrap();
        let a = r#"{"titleId":"A","category":"ps4_game"}"#;
        assert_eq!(
            psn::next_offset(
                &p(&format!(r#"{{"nextOffset":200,"totalItemCount":300,"titles":[{a}]}}"#)),
                0
            ),
            Some(200)
        );
        assert_eq!(
            psn::next_offset(&p(&format!(r#"{{"totalItemCount":1,"titles":[{a}]}}"#)), 0),
            None
        );
        assert_eq!(
            psn::next_offset(&p(&format!(r#"{{"totalItemCount":2,"titles":[{a}]}}"#)), 0),
            Some(1)
        );
        assert_eq!(
            psn::next_offset(&p(&format!(r#"{{"nextOffset":0,"titles":[{a}]}}"#)), 0),
            None
        ); // no advance
        assert_eq!(psn::next_offset(&p(r#"{"totalItemCount":5,"titles":[]}"#), 0), None);
    }

    #[test]
    fn first_run_emits_one_total_per_title_with_minutes() {
        let (obs, state) = psn::diff(&page().titles, None, t0());
        let m = by_id(&obs);
        let mut got: Vec<&str> = m.keys().copied().collect();
        got.sort();
        assert_eq!(got, ["CUSA00002_00", "CUSA00004_00", "PPSA00001_00"]); // 56 s, 0 s, no duration: no total
        let one = m["PPSA00001_00"];
        assert_eq!(mins(one), 4187);
        assert_eq!(one.platform.as_deref(), Some("ps5"));
        assert_eq!(one.title.as_deref(), Some("Example Quest"));
        assert_eq!(one.payload.opt_string("category"), "ps5_native_game");
        assert_eq!(one.payload.opt_int("play_count"), 50);
        assert_eq!(one.payload.opt_long("concept_id"), 1_000_001);
        assert!(m["CUSA00002_00"].payload.is_null("concept_id"));
        assert_eq!(one.payload.opt_string("first_played"), "2026-10-06T20:33:36Z");
        assert_eq!(one.payload.opt_string("last_played"), "2026-12-08T17:00:17Z");
        assert_eq!(m["CUSA00002_00"].platform.as_deref(), Some("ps4"));
        assert_eq!(mins(m["CUSA00002_00"]), 3);
        for o in &obs {
            assert_eq!(o.source, "psn");
            assert_eq!(o.kind, Kind::Total);
            assert_eq!(o.observed_at, t0().iso());
            round_trips(o);
        }
        let dedupe: std::collections::HashSet<_> = obs.iter().map(|o| &o.dedupe_key).collect();
        assert_eq!(dedupe.len(), obs.len());
        assert_eq!(
            one.dedupe_key.as_deref(),
            Some("psn:PPSA00001_00:4187:2026-12-08T17:00:17Z:c1000001")
        );
        assert_eq!(sub(&state, &["titles"]).len(), 5); // PPSA00006 had no duration and no state: not stored
    }

    #[test]
    fn concept_id_links_and_a_re_emit_happens_once_for_state_without_it() {
        // State from before the concept id was kept: same minutes, but the concept is new information, so one more total.
        let old = json(
            r#"{"titles":{"PPSA00001_00":{"m":4187,"lp":"2026-12-08T17:00:17Z"},"CUSA00002_00":{"m":3,"lp":"2019-04-02T21:15:30Z"},"CUSA00004_00":{"m":300,"lp":"2020-01-05T00:00:00Z"}}}"#,
        );
        let (obs, s1) = psn::diff(&page().titles, Some(&old), t0());
        assert_eq!(ids(&obs), ["PPSA00001_00"]);
        assert_eq!(obs[0].payload.opt_long("concept_id"), 1_000_001);
        assert_eq!(sub(&s1, &["titles", "PPSA00001_00"]).opt_long("c"), 1_000_001);
        assert!(psn::diff(&page().titles, Some(&s1), plus(t0(), 3600)).0.is_empty());
        let two = psn::parse_page(
            r#"{"titles":[{"titleId":"A","category":"ps5_native_game","concept":{"id":9}},{"titleId":"B","category":"ps4_game","concept":{"id":"x"}},{"titleId":"C","category":"ps4_game","concept":"no"}]}"#,
        )
        .unwrap();
        assert_eq!(
            two.titles.iter().map(|t| t.concept_id).collect::<Vec<_>>(),
            [Some(9), None, None]
        );
    }

    #[test]
    fn unchanged_second_run_emits_nothing() {
        let (_, s1) = psn::diff(&page().titles, None, t0());
        let (obs, s2) = psn::diff(&page().titles, Some(&s1), plus(t0(), 3600));
        assert!(obs.is_empty());
        assert_eq!(s1, s2);
    }

    #[test]
    fn changed_minutes_emit_exactly_one() {
        let (_, s1) = psn::diff(&page().titles, None, t0());
        let g = with(&page().titles, "PPSA00001_00", |t| {
            t.minutes = Some(t.minutes.unwrap() + 25);
            t.last_played = Some("2026-12-15T09:40:00Z".into());
        });
        let (obs, s2) = psn::diff(&g, Some(&s1), plus(t0(), 3600));
        assert_eq!(obs.len(), 1);
        assert_eq!(mins(&obs[0]), 4212);
        assert_eq!(id(&obs[0]), "PPSA00001_00");
        assert_eq!(sub(&s2, &["titles", "PPSA00001_00"]).opt_int("m"), 4212);
    }

    #[test]
    fn last_played_change_alone_emits_once_when_there_are_minutes() {
        let (_, s1) = psn::diff(&page().titles, None, t0());
        let g = with(&page().titles, "CUSA00002_00", |t| {
            t.last_played = Some("2019-05-01T00:00:00Z".into())
        });
        let (obs, _) = psn::diff(&g, Some(&s1), plus(t0(), 60));
        assert_eq!(ids(&obs), ["CUSA00002_00"]);
        assert_eq!(mins(&obs[0]), 3);
        // A title with 0 minutes never emits, even when it was just played for seconds.
        let h = with(&page().titles, "CUSA00003_00", |t| {
            t.last_played = Some("2026-12-14T00:00:00Z".into());
            t.minutes = Some(0);
        });
        assert!(psn::diff(&h, Some(&s1), t0()).0.iter().all(|o| id(o) != "CUSA00003_00"));
    }

    #[test]
    fn minutes_crossing_zero_to_one_emits_after_first_sight_with_zero() {
        let (_, s1) = psn::diff(&page().titles, None, t0());
        let g = with(&page().titles, "CUSA00003_00", |t| {
            t.minutes = Some(1);
            t.last_played = Some("2026-12-14T00:00:00Z".into());
        });
        let (obs, _) = psn::diff(&g, Some(&s1), plus(t0(), 60));
        assert_eq!(ids(&obs), ["CUSA00003_00"]);
        assert_eq!(mins(&obs[0]), 1);
    }

    #[test]
    fn decrease_and_missing_are_not_emitted() {
        let (_, s1) = psn::diff(&page().titles, None, t0());
        let lower: Vec<PsnTitle> = with(&page().titles, "PPSA00001_00", |t| {
            t.minutes = Some(4000);
            t.last_played = Some("2026-12-15T09:40:00Z".into());
        })
        .into_iter()
        .filter(|t| t.title_id != "CUSA00002_00")
        .collect();
        let (obs, s2) = psn::diff(&lower, Some(&s1), plus(t0(), 3600));
        assert!(obs.is_empty());
        assert_eq!(sub(&s2, &["titles", "PPSA00001_00"]).opt_int("m"), 4000);
        assert_eq!(sub(&s2, &["titles", "CUSA00002_00"]).opt_int("m"), 3); // missing title keeps its state
        // Missing duration for a known title: nothing emitted, state kept.
        let no_dur = with(&page().titles, "PPSA00001_00", |t| t.minutes = None);
        let (o3, s3) = psn::diff(&no_dur, Some(&s1), plus(t0(), 3600));
        assert!(o3.is_empty());
        assert_eq!(sub(&s3, &["titles", "PPSA00001_00"]).opt_int("m"), 4187);
        // Coming back to the old value uses the same key as the first sight: a no-op in the database.
        let again = with(&page().titles, "PPSA00001_00", |t| {
            t.last_played = Some("2026-12-08T17:00:17Z".into())
        });
        let (back, _) = psn::diff(&again, Some(&s2), plus(t0(), 7200));
        assert_eq!(back.len(), 1);
        assert_eq!(
            back[0].dedupe_key.as_deref(),
            Some("psn:PPSA00001_00:4187:2026-12-08T17:00:17Z:c1000001")
        );
    }

    // ---- auth ----

    #[test]
    fn auth_plan_prefers_cached_access_then_refresh_then_npsso() {
        use PsnAuthStep::{Npsso, Refresh, UseAccess};
        let now = t0();
        let plan = |access: Option<i64>, refresh: Option<i64>, has_r, has_n| {
            psn::auth_plan(
                now,
                access.map(|a| plus(now, a)),
                refresh.map(|r| plus(now, r)),
                has_r,
                has_n,
            )
        };
        assert_eq!(plan(Some(3000), Some(800_000), true, true), [UseAccess, Refresh, Npsso]);
        assert_eq!(plan(None, Some(800_000), true, true), [Refresh, Npsso]);
        assert_eq!(plan(Some(299), Some(800_000), true, true), [Refresh, Npsso]); // within the 5 min margin
        assert_eq!(plan(Some(300), None, true, true), [Refresh, Npsso]);
        assert_eq!(plan(Some(301), Some(-5), true, true), [UseAccess, Npsso]); // refresh expired: skip it
        assert_eq!(plan(None, None, true, false), [Refresh]); // refresh expiry unknown: try it
        assert_eq!(plan(None, None, false, true), [Npsso]);
        assert!(plan(None, None, false, false).is_empty());
    }

    #[test]
    fn auth_code_and_token_parsing() {
        let code = |l: Option<&str>| psn::auth_code(l).unwrap();
        assert_eq!(
            code(Some("com.scee.psxandroid.scecompcall://redirect/?code=v3.abC&cid=9")).as_deref(),
            Some("v3.abC")
        );
        assert_eq!(code(Some("x://r?cid=1&code=a%20b")).as_deref(), Some("a b"));
        assert_eq!(code(Some("x://r?error=login_required")), None);
        assert_eq!(code(Some("x://r?code=")), None);
        assert_eq!(code(None), None);
        let t = psn::parse_tokens(
            r#"{"access_token":"A","expires_in":3599,"refresh_token":"R","refresh_token_expires_in":863999,"scope":"s"}"#,
        )
        .unwrap();
        assert_eq!(t.access, "A");
        assert_eq!(t.refresh.as_deref(), Some("R"));
        assert_eq!(t.expires_in_seconds, 3599);
        assert_eq!(t.refresh_expires_in_seconds, Some(863_999));
        assert!(psn::parse_tokens(r#"{"error":"invalid_grant"}"#).is_none());
        assert!(psn::parse_tokens("nope").is_none());
        assert_eq!(
            psn::parse_tokens(r#"{"access_token":"A","expires_in":1}"#)
                .unwrap()
                .refresh,
            None
        );
    }

    fn st(at: Option<&str>, force: Option<bool>) -> JsonObject {
        let mut o = JsonObject::new();
        if let Some(a) = at {
            o.insert("titles_at".into(), a.into());
        }
        if let Some(f) = force {
            o.insert("force_next".into(), f.into());
        }
        o
    }

    const LAST: &str = "2026-12-15T10:00:00Z";

    fn hm(h: i64, m: i64) -> Instant {
        plus(at(LAST), h * 3600 + m * 60)
    }

    #[test]
    fn schedule_fetches_without_history() {
        assert!(psn::decide(None, t0()).fetch);
        assert!(psn::decide(Some(&json(r#"{"titles":{}}"#)), t0()).fetch);
        assert!(psn::decide(Some(&st(Some("junk"), None)), t0()).fetch);
    }

    #[test]
    fn schedule_skips_then_fetches_at_three_hours_less_tolerance() {
        let s = st(Some(LAST), None);
        assert!(!psn::decide(Some(&s), hm(0, 0)).fetch);
        assert!(!psn::decide(Some(&s), hm(1, 0)).fetch);
        let d = psn::decide(Some(&s), hm(2, 39));
        assert!(!d.fetch);
        assert_eq!(d.next_after, Some(hm(3, 0)));
        assert!(psn::decide(Some(&s), hm(2, 40)).fetch); // 3 h - 20 min
        assert!(psn::decide(Some(&s), hm(2, 50)).fetch); // an early job in the flex window
        assert!(psn::decide(Some(&s), hm(5, 0)).fetch);
    }

    #[test]
    fn schedule_clock_went_back() {
        let s = st(Some(LAST), None);
        assert!(psn::decide(Some(&s), plus(hm(0, 0), -3600)).fetch);
        assert!(!psn::decide(Some(&s), plus(hm(0, 0), -60)).fetch);
    }

    #[test]
    fn schedule_force_override() {
        assert!(psn::decide(Some(&st(Some(LAST), Some(true))), hm(0, 1)).fetch);
        assert!(!psn::decide(Some(&st(Some(LAST), Some(false))), hm(0, 1)).fetch);
        let forced = psn::with_force_next(Some(&st(Some(LAST), None)));
        assert!(psn::decide(Some(&forced), hm(0, 1)).fetch);
        assert_eq!(psn::decide(Some(&forced), hm(0, 1)).reason, "forced");
        assert!(psn::decide(Some(&psn::with_force_next(None)), t0()).fetch);
        // A successful fetch stamps the time and drops the flag, so the next hourly run skips again.
        let mut after = forced.clone();
        psn::stamped(&mut after, hm(0, 1));
        assert!(!after.has("force_next"));
        assert_eq!(psn::titles_at(Some(&after)), Some(hm(0, 1)));
        assert!(!psn::decide(Some(&after), hm(1, 1)).fetch);
        // withForceNext doesn't change its input.
        let orig = st(Some(LAST), None);
        psn::with_force_next(Some(&orig));
        assert!(!orig.has("force_next"));
    }
}

mod xbox_parse_test {
    use super::*;
    use playd_core::sources::xbox::{self, XboxTitle};

    fn t0() -> Instant {
        at("2026-12-15T10:00:00Z")
    }

    fn titles() -> Vec<XboxTitle> {
        xbox::parse_titles(&fixture("xbox/titlehistory.json")).unwrap()
    }

    fn title(id: &str, lp: i64) -> XboxTitle {
        XboxTitle::new(id, Some(&format!("T{id}")), lp)
    }

    fn fetched(pairs: &[(&str, Option<i32>)]) -> HashMap<String, Option<i32>> {
        pairs.iter().map(|(k, v)| (k.to_string(), *v)).collect()
    }

    fn plan_ids(titles: &[XboxTitle], st: Option<&JsonObject>, max: usize) -> Vec<String> {
        xbox::plan(titles, st, max).iter().map(|t| t.id.clone()).collect()
    }

    #[test]
    fn parses_titles_filters_and_seven_digit_timestamps() {
        let titles = titles();
        // The app and the never-played (year 0001) one are out; no devices listed is kept.
        assert_eq!(
            titles.iter().map(|t| t.id.as_str()).collect::<Vec<_>>(),
            ["1000000001", "1000000002", "1000000003", "1000000006"]
        );
        assert_eq!(
            titles.iter().map(|t| t.platform.as_str()).collect::<Vec<_>>(),
            ["xbox", "xbox", "pc", "xbox"]
        );
        assert_eq!(titles[0].name.as_deref(), Some("Synthetic Racer"));
        assert_eq!(titles[0].last_played, at("2026-06-06T20:21:41Z").second);
    }

    #[test]
    fn parses_minutes_or_null() {
        assert_eq!(xbox::parse_minutes(&fixture("xbox/stats.json")).unwrap(), Some(2945));
        assert_eq!(xbox::parse_minutes(&fixture("xbox/stats-none.json")).unwrap(), None);
        assert_eq!(xbox::parse_minutes(r#"{"content":{}}"#).unwrap(), None);
        assert!(xbox::parse_minutes("nope").is_err());
        assert!(xbox::parse_titles(r#"{"content":{}}"#).is_err());
    }

    #[test]
    fn first_sight_emits_with_known_and_unknown_minutes() {
        let f = fetched(&[("1000000001", Some(2945)), ("1000000002", None)]);
        let (obs, st) = xbox::diff(&titles(), &f, None, t0());
        assert_eq!(obs.len(), 2);
        let a = obs.iter().find(|o| id(o) == "1000000001").unwrap();
        assert_eq!(a.kind, Kind::Total);
        assert_eq!(a.source, "xbox");
        assert_eq!(a.platform.as_deref(), Some("xbox"));
        assert_eq!(a.title.as_deref(), Some("Synthetic Racer"));
        assert_eq!(mins(a), 2945);
        assert_eq!(a.payload.opt_string("last_played"), "2026-06-06T20:21:41Z");
        assert!(a.payload.is_null("first_played"));
        assert_eq!(
            a.dedupe_key.as_deref(),
            Some("xbox:1000000001:2945:2026-06-06T20:21:41Z")
        );
        let b = obs.iter().find(|o| id(o) == "1000000002").unwrap();
        assert!(b.payload.is_null("minutes"));
        assert_eq!(b.dedupe_key.as_deref(), Some("xbox:1000000002:na:2026-05-29T20:37:16Z"));
        assert_eq!(sub(&st, &["t"]).len(), 2);
    }

    #[test]
    fn unchanged_nothing() {
        let f = fetched(&[("1000000001", Some(2945)), ("1000000002", None)]);
        let (_, st) = xbox::diff(&titles(), &f, None, t0());
        assert_eq!(plan_ids(&titles(), Some(&st), 10), ["1000000003", "1000000006"]); // only the never-fetched are left
        let (obs, _) = xbox::diff(&titles(), &f, Some(&st), t0());
        assert!(obs.is_empty());
    }

    #[test]
    fn minutes_rose_emits_one_total() {
        let (_, st) = xbox::diff(&[title("A", 1_800_000_000)], &fetched(&[("A", Some(100))]), None, t0());
        let moved = [title("A", 1_800_100_000)];
        assert_eq!(plan_ids(&moved, Some(&st), 10), ["A"]);
        let (obs, st2) = xbox::diff(&moved, &fetched(&[("A", Some(130))]), Some(&st), t0());
        assert_eq!(obs.len(), 1);
        assert_eq!(mins(&obs[0]), 130);
        assert_eq!(sub(&st2, &["t", "A"]).opt_long("l"), 1_800_100_000);
        assert!(xbox::plan(&moved, Some(&st2), 10).is_empty());
    }

    #[test]
    fn moved_with_unknown_minutes_emits_null_total() {
        let none = fetched(&[("A", None)]);
        let (_, st) = xbox::diff(&[title("A", 1_800_000_000)], &none, None, t0());
        let moved = [title("A", 1_800_100_000)];
        let (obs, st2) = xbox::diff(&moved, &none, Some(&st), t0());
        assert_eq!(obs.len(), 1);
        assert!(obs[0].payload.is_null("minutes"));
        // Same lastPlayed again: no emission.
        assert!(xbox::diff(&moved, &none, Some(&st2), t0()).0.is_empty());
        // Minutes appear later: emitted once.
        let (o3, _) = xbox::diff(&moved, &fetched(&[("A", Some(50))]), Some(&st2), t0());
        assert_eq!(o3.len(), 1);
        assert_eq!(mins(&o3[0]), 50);
    }

    #[test]
    fn decrease_ignored_and_higher_kept() {
        let (_, st) = xbox::diff(&[title("A", 1_800_000_000)], &fetched(&[("A", Some(100))]), None, t0());
        let (obs, st2) = xbox::diff(
            &[title("A", 1_800_100_000)],
            &fetched(&[("A", Some(90))]),
            Some(&st),
            t0(),
        );
        assert!(obs.is_empty());
        assert_eq!(sub(&st2, &["t", "A"]).opt_int("m"), 100);
        // Stats vanished: also nothing, minutes kept.
        let (o2, st3) = xbox::diff(&[title("A", 1_800_200_000)], &fetched(&[("A", None)]), Some(&st2), t0());
        assert!(o2.is_empty());
        assert_eq!(sub(&st3, &["t", "A"]).opt_int("m"), 100);
    }

    #[test]
    fn moved_with_same_minutes_is_rechecked_once() {
        let (_, st) = xbox::diff(&[title("A", 1_800_000_000)], &fetched(&[("A", Some(100))]), None, t0());
        let moved = [title("A", 1_800_100_000)];
        let (o1, st2) = xbox::diff(&moved, &fetched(&[("A", Some(100))]), Some(&st), t0());
        assert!(o1.is_empty());
        assert_eq!(plan_ids(&moved, Some(&st2), 10), ["A"]); // asked again
        let (o2, st3) = xbox::diff(&moved, &fetched(&[("A", Some(112))]), Some(&st2), t0()); // the stats caught up
        assert_eq!(o2.len(), 1);
        assert_eq!(mins(&o2[0]), 112);
        assert!(xbox::plan(&moved, Some(&st3), 10).is_empty());
        let (o3, st4) = xbox::diff(&moved, &fetched(&[("A", Some(112))]), Some(&st2), t0()); // or did not: asked once
        assert_eq!(o3.len(), 1);
        let (_, st5) = xbox::diff(&moved, &fetched(&[("A", Some(100))]), Some(&st), t0());
        let (_, st6) = xbox::diff(&moved, &fetched(&[("A", Some(100))]), Some(&st5), t0());
        assert!(xbox::plan(&moved, Some(&st6), 10).is_empty());
        assert!(xbox::plan(&moved, Some(&st4), 10).is_empty());
    }

    #[test]
    fn backfill_respects_max_and_progresses() {
        let all: Vec<XboxTitle> = (1..=25)
            .map(|i| title(&format!("G{i}"), 1_700_000_000 + i * 1000))
            .collect();
        let mut st: Option<JsonObject> = None;
        let mut seen = std::collections::HashSet::new();
        let mut runs = 0;
        loop {
            let picks = plan_ids(&all, st.as_ref(), 10);
            if picks.is_empty() {
                break;
            }
            assert!(picks.len() <= 10);
            runs += 1;
            let f: HashMap<String, Option<i32>> = picks.iter().map(|p| (p.clone(), Some(60))).collect();
            let (obs, ns) = xbox::diff(&all, &f, st.as_ref(), t0());
            assert_eq!(obs.len(), picks.len());
            for p in picks {
                assert!(seen.insert(p));
            }
            st = Some(ns);
        }
        assert_eq!(runs, 3);
        assert_eq!(seen.len(), 25);
        assert_eq!(plan_ids(&all, None, 10)[0], "G25"); // newest first
    }

    #[test]
    fn moved_titles_beat_backfill() {
        let (_, st) = xbox::diff(
            &[title("OLD", 1_700_000_000)],
            &fetched(&[("OLD", Some(10))]),
            None,
            t0(),
        );
        let all = [
            title("OLD", 1_700_500_000),
            title("NEW1", 1_790_000_000),
            title("NEW2", 1_790_000_001),
        ];
        assert_eq!(plan_ids(&all, Some(&st), 2), ["OLD", "NEW2"]);
    }

    #[test]
    fn unfetched_titles_keep_state_so_rate_limited_runs_retry() {
        let (_, st) = xbox::diff(&[title("A", 1_800_000_000)], &fetched(&[("A", Some(100))]), None, t0());
        let moved = [title("A", 1_800_100_000), title("B", 1_800_000_500)];
        let (obs, st2) = xbox::diff(&moved, &HashMap::new(), Some(&st), t0()); // stopped before any call
        assert!(obs.is_empty());
        assert_eq!(plan_ids(&moved, Some(&st2), 10), ["A", "B"]);
    }

    #[test]
    fn pc_only_title_emits_platform_pc() {
        let f = fetched(&[("1000000003", Some(90)), ("1000000001", Some(5))]);
        let (obs, _) = xbox::diff(&titles(), &f, None, t0());
        assert_eq!(
            obs.iter().find(|o| id(o) == "1000000003").unwrap().platform.as_deref(),
            Some("pc")
        );
        assert_eq!(
            obs.iter().find(|o| id(o) == "1000000001").unwrap().platform.as_deref(),
            Some("xbox")
        );
    }
}

mod xbox_edition_test {
    use super::*;
    use playd_core::sources::xbox::{self, XboxEdition};

    #[test]
    fn existing_xbox_titles_pick_up_edition_without_new_play_or_stats() {
        let titles = xbox::parse_titles(
            r#"{"content":{"titles":[
            {"type":"Game","titleId":"1","name":"Racer","devices":["Xbox360","XboxOne","XboxSeries"],"titleHistory":{"lastTimePlayed":"2012-10-23T12:00:00Z"}},
            {"type":"Game","titleId":"2","name":"Shooter (PC)","devices":["Xbox360"],"titleHistory":{"lastTimePlayed":"2012-07-17T12:00:00Z"}},
            {"type":"Game","titleId":"3","name":"Arcade","mediaItemType":"XboxArcadeGame","titleHistory":{"lastTimePlayed":"2012-07-17T12:00:00Z"}}
        ]}}"#,
        )
        .unwrap();
        let t: JsonObject = titles
            .iter()
            .map(|x| {
                (
                    x.id.clone(),
                    Value::Object([("l".to_string(), x.last_played.into())].into_iter().collect()),
                )
            })
            .collect();
        let old: JsonObject = [("t".to_string(), Value::Object(t))].into_iter().collect();
        let (observations, state) = xbox::diff(&titles, &HashMap::new(), Some(&old), at("2026-12-21T12:00:00Z"));
        assert!(observations.is_empty());
        assert!(xbox::plan(&titles, Some(&state), 5).is_empty());
        let editions = sub(&state, &["editions"]);
        assert_eq!(
            titles
                .iter()
                .map(|t| editions.opt_int(t.id.as_str()))
                .collect::<Vec<_>>(),
            [12, 6, 12]
        );
        assert!(titles[1].legacy360); // the achievement endpoint is independent of the edition
        let r = XboxEdition::resolve(None, "2", Some(editions), || panic!("unexpected fallback"));
        assert_eq!(r, Some(XboxEdition::Windows));
    }

    #[test]
    fn ambiguous_device_lists_and_releases_stay_generic() {
        let devices = ["PC", "XboxOne", "XboxSeries"].map(String::from).into_iter().collect();
        assert_eq!(XboxEdition::from_history(Some("Game"), &devices, "Application"), None);
        assert_eq!(
            XboxEdition::resolve(Some("Game"), "1", Some(&json(r#"{"1":0}"#)), || vec![12]),
            None
        );
        assert_eq!(
            XboxEdition::resolve(Some("Game"), "1", None, || vec![12, 49, 169]),
            None
        );
        assert_eq!(XboxEdition::resolve(Some("Game"), "1", None, Vec::new), None);
    }

    /// The edition half of `legacyCardsAndDetailsUseTheSameEditionAndKeepUnknownPlaytime` (the cards and pages are R3's).
    #[test]
    fn legacy_cards_and_details_use_the_same_edition() {
        assert_eq!(
            XboxEdition::resolve(Some("Mass Effect™ 3"), "1", None, || vec![6, 12, 9]),
            Some(XboxEdition::X360)
        );
        assert_eq!(
            XboxEdition::resolve(Some("Halo 2 (PC)"), "1", None, || vec![11, 6, 49]),
            Some(XboxEdition::Windows)
        );
        assert_eq!(XboxEdition::X360.platform_id(), 12);
        assert_eq!(XboxEdition::Windows.label(), "Windows");
    }
}

mod xbox_unknown_test {
    use super::*;
    use playd_core::sources::xbox;

    /// The parser half of `xuidAndDeviceFlagsComeFromTheTitleHistory` (`XboxHandoff` is R2c's).
    #[test]
    fn xuid_and_device_flags_come_from_the_title_history() {
        let body = fixture("xbox/titlehistory.json");
        assert_eq!(xbox::parse_xuid(&body).as_deref(), Some("0000000000000001"));
        assert_eq!(xbox::parse_xuid(r#"{"content":{"xuid":"abc"}}"#), None);
        let titles = xbox::parse_titles(&body).unwrap();
        let t = |id: &str| titles.iter().find(|t| t.id == id).unwrap();
        assert!(t("1000000002").legacy360 && !t("1000000002").modern_devices);
        assert!(!t("1000000001").legacy360 && t("1000000001").modern_devices);
    }
}

mod nintendo_parse_test {
    use super::*;
    use playd_core::sources::nintendo::{self, NintendoDevicePlays, NintendoPlay};

    fn t0() -> Instant {
        at("2026-12-15T10:00:00Z")
    }

    fn dev_on(platform: &str, plays: Vec<NintendoPlay>) -> Vec<NintendoDevicePlays> {
        vec![NintendoDevicePlays {
            platform: platform.into(),
            plays,
        }]
    }

    fn dev(plays: Vec<NintendoPlay>) -> Vec<NintendoDevicePlays> {
        dev_on("switch2", plays)
    }

    fn play(id: &str, date: &str, s: i64) -> NintendoPlay {
        NintendoPlay {
            application_id: id.into(),
            title: Some(format!("T {id}")),
            date: date.into(),
            seconds: s,
            image_uri: None,
        }
    }

    #[test]
    fn multi_player_sum_and_unit_and_sub_minute() {
        let plays = nintendo::parse_daily(&fixture("nintendo/daily.json")).unwrap();
        let g = plays
            .iter()
            .find(|p| p.application_id == "0100AAAA00000001" && p.date == "2026-12-14")
            .unwrap();
        assert_eq!(g.seconds, 40 + 30); // two players summed
        assert_eq!(g.title.as_deref(), Some("Game One"));
        let (obs, _) = nintendo::diff(&dev(plays), None, t0());
        // Today's misc-only entry has no game; the 0-minute game-day is skipped.
        assert_eq!(obs.len(), 2);
        let one = obs.iter().find(|o| id(o) == "0100AAAA00000001").unwrap();
        assert_eq!(mins(one), 70);
        assert_eq!(one.payload.opt_string("date"), "2026-12-14");
        assert_eq!(one.kind, Kind::Daily);
        assert_eq!(one.source, "nintendo");
        assert_eq!(one.platform.as_deref(), Some("switch2"));
        assert_eq!(
            one.dedupe_key.as_deref(),
            Some("nintendo:0100AAAA00000001:2026-12-14:70")
        );
        assert_eq!(mins(obs.iter().find(|o| id(o) == "0100BBBB00000002").unwrap()), 20);
    }

    #[test]
    fn same_minutes_nothing_growth_re_emits_decrease_nothing() {
        let (o1, s1) = nintendo::diff(&dev(vec![play("G", "2026-12-14", 10)]), None, t0());
        assert_eq!(o1.len(), 1);
        let (o2, s2) = nintendo::diff(&dev(vec![play("G", "2026-12-14", 10)]), Some(&s1), t0()); // same minutes
        assert!(o2.is_empty());
        let (o3, s3) = nintendo::diff(&dev(vec![play("G", "2026-12-14", 25)]), Some(&s2), t0());
        assert_eq!(o3.len(), 1);
        assert_eq!(mins(&o3[0]), 25);
        assert_eq!(o3[0].dedupe_key.as_deref(), Some("nintendo:G:2026-12-14:25"));
        let (o4, s4) = nintendo::diff(&dev(vec![play("G", "2026-12-14", 5)]), Some(&s3), t0()); // fell
        assert!(o4.is_empty());
        let (o5, _) = nintendo::diff(&dev(vec![play("G", "2026-12-14", 25)]), Some(&s4), t0()); // back to the old value
        assert!(o5.is_empty());
    }

    #[test]
    fn new_day_and_game_emit_only_the_new_ones() {
        let (_, s1) = nintendo::diff(&dev(vec![play("G", "2026-12-14", 10)]), None, t0());
        let plays = vec![
            play("G", "2026-12-14", 10),
            play("G", "2026-12-15", 15),
            play("H", "2026-12-15", 2),
        ];
        let (o, _) = nintendo::diff(&dev(plays), Some(&s1), t0());
        let mut got: Vec<String> = o
            .iter()
            .map(|o| format!("{}:{}:{}", id(o), o.payload.opt_string("date"), mins(o)))
            .collect();
        got.sort();
        assert_eq!(got, ["G:2026-12-15:15", "H:2026-12-15:2"]);
    }

    #[test]
    fn two_consoles_of_one_platform_add() {
        let d = vec![
            NintendoDevicePlays {
                platform: "switch2".into(),
                plays: vec![play("G", "2026-12-14", 10)],
            },
            NintendoDevicePlays {
                platform: "switch2".into(),
                plays: vec![play("G", "2026-12-14", 20)],
            },
        ];
        let (o, _) = nintendo::diff(&d, None, t0());
        assert_eq!(o.len(), 1);
        assert_eq!(mins(&o[0]), 30);
    }

    #[test]
    fn platform_mapping() {
        assert_eq!(nintendo::platform_of(Some("P01")), "switch2");
        assert_eq!(nintendo::platform_of(Some("P00")), "switch");
        assert_eq!(nintendo::platform_of(None), "switch");
        assert_eq!(nintendo::platform_of(Some("weird")), "switch");
        let devs = nintendo::parse_devices(
            r#"{"ownedDevices":[{"device":{"id":"d1","platformGeneration":"P01"}},{"device":{"id":"d2","platformGeneration":"P00"}},{"device":{}}]}"#,
        )
        .unwrap();
        assert_eq!(devs, [("d1".to_string(), "switch2"), ("d2".to_string(), "switch")]);
        let (o, _) = nintendo::diff(&dev_on("switch", vec![play("G", "2026-12-14", 10)]), None, t0());
        assert_eq!(o.len(), 1);
        assert_eq!(o[0].platform.as_deref(), Some("switch"));
    }

    #[test]
    fn legacy_shape_and_bad_input() {
        let old = nintendo::parse_daily(
            r#"{"items":[{"date":"2026-12-10","devicePlayers":[{"playedApps":[{"applicationId":"X","title":"Old","playingTime":120}]}]}]}"#,
        )
        .unwrap();
        assert_eq!(
            old,
            [NintendoPlay {
                application_id: "X".into(),
                title: Some("Old".into()),
                date: "2026-12-10".into(),
                seconds: 120,
                image_uri: None,
            }]
        );
        assert!(
            nintendo::parse_daily(r#"{"dailySummaries":[{"date":"nope","players":[]}]}"#)
                .unwrap()
                .is_empty()
        );
        assert!(nintendo::parse_daily("{}").is_err());
        assert!(nintendo::parse_devices("x").is_err());
    }

    /// The parser half of `errorMappingAndFixes` (`Fixes` is the report's, R3).
    #[test]
    fn error_mapping() {
        assert!(nintendo::is_update_required(Some(
            r#"{"errorCode":"update_required","title":"UpdateRequiredException"}"#
        )));
        assert!(!nintendo::is_update_required(Some(r#"{"errorCode":"other"}"#)));
        assert!(!nintendo::is_update_required(None));
    }
}

/// A scripted HTTP: the answers in order, and every request kept.
struct Script {
    results: Vec<HttpResult>,
    reqs: Vec<HttpRequest>,
}

impl Script {
    fn new(results: Vec<HttpResult>) -> Script {
        Script {
            results,
            reqs: Vec::new(),
        }
    }

    /// The GraphQL query of request `i`, decoded.
    fn query(&self, i: usize) -> String {
        let url = &self.reqs[i].url;
        let q = url.split_once("?query=").unwrap().1;
        playd_core::http::url_decode(q).unwrap()
    }
}

impl Http for Script {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        self.reqs.push(req.clone());
        self.results[self.reqs.len() - 1].clone()
    }
}

fn ok(rel: &str) -> HttpResult {
    HttpResult::ok(fixture(rel))
}

fn ok_with_cookies(rel: &str, cookies: &[&str]) -> HttpResult {
    HttpResult::Ok {
        status: 200,
        body: fixture(rel),
        headers: Default::default(),
        set_cookies: cookies.iter().map(|c| c.to_string()).collect(),
    }
}

mod ea_source_test {
    use super::*;
    use playd_core::model::SourceException;
    use playd_core::sources::ea;

    const JAR: &str = r#"{"sid":"SID1","remid":"REM1","_nx_mpcid":"MP1"}"#;

    fn t0() -> Instant {
        at("2026-12-15T10:00:00Z")
    }

    fn me(rel: &str) -> JsonObject {
        sub(&json(&fixture(rel)), &["data", "me"]).clone()
    }

    struct Store {
        value: Option<String>,
        puts: usize,
    }

    impl Store {
        fn new(value: Option<&str>) -> Store {
            Store {
                value: value.map(str::to_string),
                puts: 0,
            }
        }
    }

    impl Secrets for Store {
        fn get(&self, key: &str) -> Option<String> {
            (key == ea::KEY).then(|| self.value.clone()).flatten()
        }

        fn put(&mut self, key: &str, value: &str) {
            assert_eq!(key, ea::KEY);
            self.value = Some(value.to_string());
            self.puts += 1;
        }
    }

    fn collect(
        http: &mut Script,
        store: &mut Store,
        now: Instant,
        state: Option<&JsonObject>,
    ) -> Result<(Vec<Observation>, JsonObject), SourceException> {
        let clock = move || now;
        let mut io = ea::Io {
            http,
            secrets: store,
            now: &clock,
            cancelled: &|| false,
        };
        ea::collect(&mut io, state)
    }

    #[test]
    fn library_keeps_ea_base_games_once_and_leaves_out_steam_copies_and_extras() {
        let games = ea::parse_library(&me("ea/library.json")).unwrap();
        let expected = [
            ("star-wars-jedi-fallen-order", "STAR WARS Jedi: Fallen Order"),
            ("unravel-two", "Unravel Two"),
            ("mass-effect-legendary-edition", "Mass Effect Legendary Edition"),
        ]
        .map(|(a, b)| (a.to_string(), b.to_string()));
        assert_eq!(games, expected);
    }

    #[test]
    fn recent_drops_unasked_rows_placeholder_dates_and_rows_that_say_nothing() {
        let slugs = [
            "star-wars-jedi-fallen-order",
            "unravel-two",
            "mass-effect-legendary-edition",
        ]
        .map(String::from);
        let rows = ea::parse_recent(&me("ea/recent.json"), &slugs).unwrap();
        assert_eq!(
            rows.iter().map(|r| r.slug.as_str()).collect::<Vec<_>>(),
            ["star-wars-jedi-fallen-order", "mass-effect-legendary-edition"]
        );
        assert_eq!(rows[0].minutes, 210);
        assert_eq!(rows[0].last_played.as_deref(), Some("2025-04-22T18:44:17Z"));
        assert_eq!(rows[1].minutes, 0);
        assert_eq!(rows[1].last_played.as_deref(), Some("2024-01-02T03:04:05Z"));
    }

    #[test]
    fn cookie_header_needs_sid_or_remid_and_rejects_odd_values() {
        let h = |j: &str| ea::cookie_header(&json(j));
        assert_eq!(
            h(r#"{"_nx_mpcid":"c","remid":"b","sid":"a","other":"x"}"#).as_deref(),
            Some("sid=a; remid=b; _nx_mpcid=c")
        );
        assert_eq!(h(r#"{"remid":"b"}"#).as_deref(), Some("remid=b"));
        assert_eq!(h(r#"{"_nx_mpcid":"c"}"#), None);
        assert_eq!(h(r#"{"sid":"a\r\nX-Evil: 1"}"#), None);
        assert_eq!(h(r#"{"sid":"a; remid=z"}"#), None);
    }

    #[test]
    fn set_cookies_rotate_only_our_cookies_and_ignore_deletions() {
        let lines = [
            "remid=REM2; Domain=.ea.com; Path=/; Secure; HttpOnly; Max-Age=31536000",
            "sid=; Path=/",
            "_nx_mpcid=gone; Max-Age=0",
            "sid=gone; Expires=Thu, 01 Jan 1970 00:00:00 GMT",
            "tracking=abc",
        ]
        .map(String::from);
        let next = ea::apply_set_cookies(&json(JAR), &lines, t0());
        assert_eq!(next, json(r#"{"sid":"SID1","remid":"REM2","_nx_mpcid":"MP1"}"#));
    }

    #[test]
    fn first_run_saves_rotated_cookies_then_emits_totals_and_skips_unchanged_later() {
        let mut store = Store::new(Some(JAR));
        let mut http = Script::new(vec![
            ok_with_cookies("ea/token.json", &["remid=REM2; Max-Age=100"]),
            ok("ea/library.json"),
            ok("ea/recent.json"),
        ]);
        let (o1, s1) = collect(&mut http, &mut store, t0(), None).unwrap();

        assert_eq!(http.reqs[0].url, ea::AUTH_URL);
        assert_eq!(
            http.reqs[0].header("Cookie"),
            Some("sid=SID1; remid=REM1; _nx_mpcid=MP1")
        );
        assert!(!http.reqs[0].follow_redirects);
        assert_eq!(json(store.value.as_deref().unwrap()).opt_string("remid"), "REM2");
        assert_eq!(store.puts, 1);
        assert_eq!(http.reqs[1].header("Authorization"), Some("Bearer FAKE-ACCESS-TOKEN"));
        let q1 = http.query(1);
        assert!(
            q1.contains("ea:ownedGameProducts(storefronts:[EA]")
                && q1.contains("steam:ownedGameProducts(storefronts:[STEAM]")
        );
        assert!(http.query(2).contains(
            r#"recentGames(gameSlugs:["star-wars-jedi-fallen-order","unravel-two","mass-effect-legendary-edition"])"#
        ));
        assert!(http.reqs.iter().all(|r| r.min_spacing_ms >= 1000));

        assert_eq!(
            o1.iter().map(id).collect::<Vec<_>>(),
            ["star-wars-jedi-fallen-order", "mass-effect-legendary-edition"]
        );
        let jedi = &o1[0];
        assert_eq!(jedi.source, "ea");
        assert_eq!(jedi.platform.as_deref(), Some("ea"));
        assert_eq!(jedi.kind, Kind::Total);
        assert_eq!(jedi.title.as_deref(), Some("STAR WARS Jedi: Fallen Order"));
        assert_eq!(jedi.observed_at, t0().iso());
        assert_eq!(mins(jedi), 210);
        assert_eq!(jedi.payload.opt_string("last_played"), "2025-04-22T18:44:17Z");
        assert_eq!(jedi.dedupe_key.as_deref(), Some("ea:star-wars-jedi-fallen-order:210"));
        assert_eq!(s1.opt_string("owned_at"), t0().iso());
        let text = org_json_string(&Value::Object(s1.clone()));
        assert!(!text.contains("REM") && !text.contains("TOKEN"));

        // An hour later: no library fetch (cached for a day), only the playtime query; only the game whose time grew.
        let mut http2 = Script::new(vec![ok("ea/token.json"), ok("ea/recent-later.json")]);
        let (o2, s2) = collect(&mut http2, &mut store, plus(t0(), 3600), Some(&s1)).unwrap();
        assert_eq!(http2.reqs.len(), 2);
        assert!(http2.query(1).starts_with("query{me{recentGames"));
        assert_eq!(store.puts, 1);
        assert_eq!(
            o2.iter().map(|o| (id(o), mins(o))).collect::<Vec<_>>(),
            [("star-wars-jedi-fallen-order", 270)]
        );
        assert_eq!(s2.opt_string("owned_at"), t0().iso());

        // A day after the library fetch it is fetched again.
        let now = plus(t0(), 24 * 3600);
        let mut http3 = Script::new(vec![
            ok("ea/token.json"),
            ok("ea/library.json"),
            ok("ea/recent-later.json"),
        ]);
        let (o3, s3) = collect(&mut http3, &mut store, now, Some(&s2)).unwrap();
        assert!(o3.is_empty());
        assert_eq!(s3.opt_string("owned_at"), now.iso());
        assert_eq!(sub(&s3, &["minutes"]).opt_int("star-wars-jedi-fallen-order"), 270);
    }

    #[test]
    fn many_games_are_asked_for_forty_at_a_time() {
        let items: Vec<String> = (1..=85)
            .map(|i| {
                format!(r#"{{"product":{{"gameSlug":"g{i}","name":"G{i}","baseItem":{{"gameType":"BASE_GAME","title":"G{i}"}}}}}}"#)
            })
            .collect();
        let lib = HttpResult::ok(format!(
            r#"{{"data":{{"me":{{"ea":{{"items":[{}]}},"steam":{{"items":[]}}}}}}}}"#,
            items.join(",")
        ));
        let empty = HttpResult::ok(r#"{"data":{"me":{"recentGames":{"items":[]}}}}"#);
        let mut http = Script::new(vec![ok("ea/token.json"), lib, empty.clone(), empty.clone(), empty]);
        collect(&mut http, &mut Store::new(Some(JAR)), t0(), None).unwrap();
        assert_eq!(http.reqs.len(), 5);
        let q = http.query(4);
        assert!(q.contains("\"g81\"") && q.contains("\"g85\"") && !q.contains("\"g80\""));
    }

    #[test]
    fn errors_are_safe_and_never_carry_the_secrets() {
        let msg = |store: Option<&str>, results: Vec<HttpResult>| match collect(
            &mut Script::new(results),
            &mut Store::new(store),
            t0(),
            None,
        ) {
            Ok(_) => "no error".to_string(),
            Err(e) => e.0,
        };
        let net = |w: &str| HttpResult::NetworkError { what: w.into() };
        assert_eq!(msg(None, vec![]), "ea.session not set");
        assert_eq!(msg(Some("not json"), vec![]), ea::LOGIN);
        assert_eq!(msg(Some(r#"{"_nx_mpcid":"MP1"}"#), vec![]), ea::LOGIN);
        assert_eq!(msg(Some(JAR), vec![ok("ea/login-required.json")]), ea::LOGIN);
        let redirect = HttpResult::Failure {
            status: 302,
            body: String::new(),
            headers: [("location".to_string(), "https://signin.ea.com/x".to_string())]
                .into_iter()
                .collect(),
        };
        assert_eq!(msg(Some(JAR), vec![redirect]), ea::LOGIN);
        assert_eq!(
            msg(Some(JAR), vec![ok("ea/token.json"), ok("ea/unauthenticated.json")]),
            ea::LOGIN
        );
        assert_eq!(
            msg(
                Some(JAR),
                vec![ok("ea/token.json"), HttpResult::failure(401, "FAKE-ACCESS-TOKEN")]
            ),
            ea::LOGIN
        );
        assert_eq!(
            msg(Some(JAR), vec![ok("ea/token.json"), HttpResult::failure(503, "SID1")]),
            "EA HTTP 503"
        );
        let limited = HttpResult::RateLimited {
            retry_after_seconds: Some(5),
        };
        assert_eq!(
            msg(Some(JAR), vec![ok("ea/token.json"), limited]),
            "EA rate limited (429)"
        );
        assert_eq!(
            msg(Some(JAR), vec![net("SocketTimeoutException")]),
            "EA network error (SocketTimeoutException)"
        );
        assert_eq!(
            msg(Some(JAR), vec![ok("ea/token.json"), HttpResult::ok("<html>")]),
            "EA response not understood"
        );
        assert_eq!(
            msg(
                Some(JAR),
                vec![ok("ea/token.json"), HttpResult::ok(r#"{"errors":[{"message":"bad"}]}"#)]
            ),
            "EA refused a query"
        );
    }

    /// `Thread.currentThread().isInterrupted` before a request: the run gives up.
    #[test]
    fn a_cancelled_run_stops_before_the_next_request() {
        let mut http = Script::new(vec![ok("ea/token.json")]);
        let mut store = Store::new(Some(JAR));
        let clock = || t0();
        let mut io = ea::Io {
            http: &mut http,
            secrets: &mut store,
            now: &clock,
            cancelled: &|| true,
        };
        assert_eq!(ea::collect(&mut io, None).unwrap_err().0, "EA cancelled");
        assert!(http.reqs.is_empty());
    }
}

mod ea_sign_in_test {
    use super::*;
    use playd_core::sources::ea::{self, SignInError};

    const JAR: &str = r#"{"sid":"SID1","remid":"REM1","_nx_mpcid":"MP1"}"#;

    fn accept(body: &str, results: Vec<HttpResult>) -> (Result<JsonObject, SignInError>, Script) {
        let mut http = Script::new(results);
        let now = || at("2026-12-21T10:00:00Z");
        let r = ea::sign_in_accept(body, &mut http, &now, &|| false);
        (r, http)
    }

    #[test]
    fn parse_takes_only_the_three_cookies_as_strings() {
        assert_eq!(ea::sign_in_parse(JAR).unwrap(), json(JAR));
        assert_eq!(
            ea::sign_in_parse(r#"{"remid":"R","sid":""}"#).unwrap(),
            json(r#"{"remid":"R"}"#)
        );
        for bad in [
            "[]",
            "nope",
            r#"{"remid":1}"#,
            r#"{"remid":"R","other":"x"}"#,
            r#"{"_nx_mpcid":"M"}"#,
            r#"{"sid":"a;b"}"#,
            "{}",
        ] {
            let e = ea::sign_in_parse(bad).expect_err(bad);
            assert!(!e.0.contains("a;b"));
        }
    }

    #[test]
    fn accept_tries_the_cookies_with_ea_and_keeps_its_rotation() {
        let (r, http) = accept(
            JAR,
            vec![ok_with_cookies("ea/token.json", &["remid=REM2; Max-Age=100"])],
        );
        let stored = r.unwrap();
        assert_eq!(stored.opt_string("remid"), "REM2");
        assert_eq!(stored.opt_string("sid"), "SID1");
        assert_eq!(http.reqs.len(), 1);
        assert_eq!(http.reqs[0].url, ea::AUTH_URL);
        assert_eq!(
            http.reqs[0].header("Cookie"),
            Some("sid=SID1; remid=REM1; _nx_mpcid=MP1")
        );
        let Err(SignInError::Source(e)) = accept(JAR, vec![ok("ea/login-required.json")]).0 else {
            panic!("expected a refusal")
        };
        assert_eq!(
            ea::sign_in_refusal(&e),
            (422, r#"{"error":"EA did not accept this sign-in"}"#.to_string())
        );
        let net = HttpResult::NetworkError {
            what: "UnknownHostException".into(),
        };
        let Err(SignInError::Source(e)) = accept(JAR, vec![net]).0 else {
            panic!("expected a refusal")
        };
        let (status, body) = ea::sign_in_refusal(&e);
        assert_eq!(status, 502);
        assert!(!body.contains("SID1"));
    }
}

mod http_and_fake_test {
    use super::*;
    use playd_core::sources::fake;

    #[test]
    fn fake_source_emits_one_unique_observation_per_run() {
        let now = at("2026-12-15T10:00:00Z");
        let (a, s1) = fake::collect(now, None);
        let (b, s2) = fake::collect(now, Some(&s1));
        assert_eq!(a.len(), 1);
        assert_eq!(b.len(), 1);
        assert_eq!(a[0].dedupe_key.as_deref(), Some("fake:1"));
        assert_eq!(b[0].dedupe_key.as_deref(), Some("fake:2"));
        assert_eq!(s2.opt_int("runs"), 2);
        // Same clock, still distinct keys; and the observation is valid on the wire.
        round_trips(&a[0]);
        assert_eq!(a[0].payload.opt_string("date"), "2026-12-15");
    }
}
