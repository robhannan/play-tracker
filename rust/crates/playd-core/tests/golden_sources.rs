//! The source parsers against the golden corpus (WP16 R2b): every file in `rust/golden/parsers/{steam,psn,xbox,nintendo,ea}`.
//! Each case is run from its own `inputs` and `state_in` and compared whole: the observations and `state_out` (the contract)
//! and the reflected `parsed` value and extras, mapped from the Rust types to the Kotlin property names. A case this test does
//! not know fails, so a new case in the corpus fails until it is handled here.

use std::collections::HashMap;
use std::path::PathBuf;

use playd_core::http::{Http, HttpRequest, HttpResult};
use playd_core::json::{JsonObject, Value};
use playd_core::model::Observation;
use playd_core::sources::art_hint::{ArtCand, ArtHint, ArtSet};
use playd_core::sources::{Secrets, ea, nintendo, psn, steam, xbox};
use playd_core::zone::Instant;
use playd_golden::{assert_json, read_json};

const SOURCES: [&str; 5] = ["steam", "psn", "xbox", "nintendo", "ea"];

/// `android/core/src/testFixtures/resources`, where the corpus's `inputs` are.
fn fixture(rel: &str) -> String {
    let p = playd_golden::dir()
        .join("../../android/core/src/testFixtures/resources")
        .join(rel);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

fn s(v: impl Into<String>) -> Value {
    Value::String(v.into())
}

fn opt_s(v: &Option<String>) -> Value {
    v.clone().map_or(Value::Null, Value::String)
}

fn opt_n<T: Into<Value> + Copy>(v: Option<T>) -> Value {
    v.map_or(Value::Null, Into::into)
}

fn object(pairs: Vec<(&str, Value)>) -> Value {
    Value::Object(pairs.into_iter().map(|(k, v)| (k.to_string(), v)).collect())
}

fn cand(c: &Option<ArtCand>) -> Value {
    c.as_ref().map_or(Value::Null, |c| {
        object(vec![("url", s(&c.url)), ("shape", s(c.shape.constant()))])
    })
}

fn art_set(a: &ArtSet) -> Value {
    object(vec![
        ("poster", cand(&a.poster)),
        ("backdrop", cand(&a.backdrop)),
        ("logo", opt_s(&a.logo)),
    ])
}

fn hints(h: &[ArtHint]) -> Value {
    Value::Array(
        h.iter()
            .map(|h| {
                object(vec![
                    ("source", s(&h.source)),
                    ("sourceGameId", s(&h.source_game_id)),
                    ("role", s(h.role.constant())),
                    ("url", s(&h.url)),
                    ("shape", s(h.shape.constant())),
                ])
            })
            .collect(),
    )
}

fn observations(obs: &[Observation]) -> Value {
    Value::Array(obs.iter().map(|o| Value::Object(o.to_json())).collect())
}

fn state(v: &Value) -> Option<&JsonObject> {
    v.as_object()
}

/// The parts of a case every source has, computed here; the rest of the file is copied in only when this test computes it too.
struct Case {
    expected: JsonObject,
    actual: JsonObject,
}

impl Case {
    fn new(expected: Value) -> Case {
        let expected = expected.as_object().expect("a case is an object").clone();
        let mut actual = JsonObject::new();
        for k in ["source", "case", "inputs", "observed_at", "state_in"] {
            actual.insert(k.into(), expected[k].clone());
        }
        Case { expected, actual }
    }

    fn str(&self, k: &str) -> &str {
        self.expected[k]
            .as_str()
            .unwrap_or_else(|| panic!("{k} is not a string"))
    }

    fn inputs(&self) -> Vec<String> {
        self.expected["inputs"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap().to_string())
            .collect()
    }

    fn at(&self) -> Instant {
        Instant::parse(self.str("observed_at")).unwrap()
    }

    fn state_in(&self) -> Option<&JsonObject> {
        state(&self.expected["state_in"])
    }

    fn set(&mut self, k: &str, v: Value) {
        self.actual.insert(k.into(), v);
    }

    fn check(self, what: &str) {
        assert_json(what, &Value::Object(self.actual), &Value::Object(self.expected));
    }
}

fn steam_case(c: &mut Case) {
    let inputs = c.inputs();
    let games = steam::parse_games(&fixture(&inputs[0])).unwrap();
    // 01 is the owned list (a full fetch sets owned_at), 02 the recent list.
    let at = c.at();
    let owned_at = (inputs[0] == "steam/owned.json").then(|| at.iso());
    let (obs, ns) = steam::diff(&games, c.state_in(), at, owned_at.as_deref());
    let parsed = games
        .iter()
        .map(|g| {
            object(vec![
                ("appid", g.appid.into()),
                ("name", opt_s(&g.name)),
                ("forever", g.forever.into()),
                ("deck", opt_n(g.deck)),
                ("mac", opt_n(g.mac)),
                ("lastPlayed", opt_n(g.last_played)),
            ])
        })
        .collect();
    c.set("parsed", Value::Array(parsed));
    c.set("observations", observations(&obs));
    c.set("state_out", Value::Object(ns));
    c.set("art_hints", hints(&steam::art_hints(&games)));
}

fn psn_case(c: &mut Case, first: bool) {
    let page = psn::parse_page(&fixture(&c.inputs()[0])).unwrap();
    let (obs, ns) = psn::diff(&page.titles, c.state_in(), c.at());
    let titles = page
        .titles
        .iter()
        .map(|t| {
            object(vec![
                ("titleId", s(&t.title_id)),
                ("name", opt_s(&t.name)),
                ("category", s(&t.category)),
                ("platform", s(&t.platform)),
                ("playCount", opt_n(t.play_count)),
                ("minutes", opt_n(t.minutes)),
                ("firstPlayed", opt_s(&t.first_played)),
                ("lastPlayed", opt_s(&t.last_played)),
                ("conceptId", opt_n(t.concept_id)),
                ("art", art_set(&t.art)),
            ])
        })
        .collect();
    c.set(
        "parsed",
        object(vec![
            ("titles", Value::Array(titles)),
            ("nextOffset", opt_n(page.next_offset)),
            ("total", opt_n(page.total)),
        ]),
    );
    c.set("observations", observations(&obs));
    c.set("state_out", Value::Object(ns));
    if first {
        c.set("art_hints", hints(&psn::art_hints(&page.titles)));
        c.set("next_offset_from_0", opt_n(psn::next_offset(&page, 0)));
    }
}

/// As `XboxSource.collect`: plan, then a stats answer per pick (the stats fixtures in turn), then the diff.
fn xbox_case(c: &mut Case) {
    let inputs = c.inputs();
    let body = fixture(&inputs[0]);
    let titles = xbox::parse_titles(&body).unwrap();
    let answers = &inputs[1..];
    let picks = xbox::plan(&titles, c.state_in(), 5);
    let mut fetched = HashMap::new();
    let mut fetched_json = JsonObject::new();
    let mut asked = Vec::new();
    for (i, t) in picks.iter().enumerate() {
        let f = &answers[i % answers.len()];
        let m = xbox::parse_minutes(&fixture(f)).unwrap();
        fetched.insert(t.id.clone(), m);
        fetched_json.insert(t.id.clone(), opt_n(m));
        asked.push(Value::Array(vec![s(&t.id), s(f)]));
    }
    let (obs, ns) = xbox::diff(&titles, &fetched, c.state_in(), c.at());
    let parsed = titles
        .iter()
        .map(|t| {
            let ach = t.ach.as_ref().map_or(Value::Null, |a| {
                object(vec![
                    ("current", a.current.into()),
                    ("total", a.total.into()),
                    ("currentScore", a.current_score.into()),
                    ("totalScore", a.total_score.into()),
                    ("percent", a.percent.into()),
                    ("baseCompleted", a.base_completed.into()),
                ])
            });
            object(vec![
                ("id", s(&t.id)),
                ("name", opt_s(&t.name)),
                ("lastPlayed", t.last_played.into()),
                ("platform", s(&t.platform)),
                ("art", art_set(&t.art)),
                ("ach", ach),
                ("legacy360", t.legacy360.into()),
                ("modernDevices", t.modern_devices.into()),
                ("edition", t.edition.map_or(Value::Null, |e| s(e.constant()))),
            ])
        })
        .collect();
    c.set("parsed", Value::Array(parsed));
    c.set("observations", observations(&obs));
    c.set("state_out", Value::Object(ns));
    c.set("xuid", opt_s(&xbox::parse_xuid(&body)));
    c.set("stats_answers", Value::Array(asked));
    c.set("fetched", Value::Object(fetched_json));
    c.set("art_hints", hints(&xbox::art_hints(&titles)));
    // `XboxAch.rows` (R2c): a row per title with an `achievement` block, reflected field by field (`detail` as its JSON).
    let rows = playd_core::ach::row::xbox_rows(&titles, c.at())
        .iter()
        .map(|r| {
            let n = |v: Option<i32>| v.map_or(Value::Null, Value::from);
            object(vec![
                ("source", s(&r.source)),
                ("sourceGameId", s(&r.source_game_id)),
                ("earned", r.earned.into()),
                ("total", n(r.total)),
                ("pointsEarned", n(r.points_earned)),
                ("pointsTotal", n(r.points_total)),
                ("lastUnlock", opt_s(&r.last_unlock)),
                ("detail", r.detail.clone().map_or(Value::Null, Value::Object)),
                ("fetchedAt", s(&r.fetched_at)),
                ("status", s(&r.status)),
                ("firstUnlock", opt_s(&r.first_unlock)),
                ("unlockDays", n(r.unlock_days)),
            ])
        })
        .collect();
    c.set("ach_rows", Value::Array(rows));
}

fn nintendo_case(c: &mut Case, first: bool) {
    let plays = nintendo::parse_daily(&fixture(&c.inputs()[0])).unwrap();
    let devices = vec![nintendo::NintendoDevicePlays {
        platform: nintendo::platform_of(Some("P01")).into(),
        plays,
    }];
    let (obs, ns) = nintendo::diff(&devices, c.state_in(), c.at());
    let parsed = devices
        .iter()
        .map(|d| {
            let plays = d
                .plays
                .iter()
                .map(|p| {
                    object(vec![
                        ("applicationId", s(&p.application_id)),
                        ("title", opt_s(&p.title)),
                        ("date", s(&p.date)),
                        ("seconds", p.seconds.into()),
                        ("imageUri", opt_s(&p.image_uri)),
                    ])
                })
                .collect();
            object(vec![("platform", s(&d.platform)), ("plays", Value::Array(plays))])
        })
        .collect();
    c.set("parsed", Value::Array(parsed));
    c.set("observations", observations(&obs));
    c.set("state_out", Value::Object(ns));
    if first {
        c.set("art_hints", hints(&nintendo::art_hints(&devices)));
    }
}

/// The fixtures in order, as `HttpResult.Ok`s.
struct Script {
    answers: Vec<HttpResult>,
    asked: usize,
}

impl Http for Script {
    fn request(&mut self, _req: &HttpRequest) -> HttpResult {
        self.asked += 1;
        self.answers[self.asked - 1].clone()
    }
}

struct Store(Option<String>);

impl Secrets for Store {
    fn get(&self, key: &str) -> Option<String> {
        (key == ea::KEY).then(|| self.0.clone()).flatten()
    }

    fn put(&mut self, _key: &str, value: &str) {
        self.0 = Some(value.to_string());
    }
}

/// The generator's made-up cookie jar and the rotation the first run's token answer carries (`GoldenParsers.ea`: neither is
/// in the corpus files).
const JAR: &str = r#"{"sid":"SID1","remid":"REM1","_nx_mpcid":"MP1"}"#;
const FIRST_COOKIES: &str = "remid=REM2; Max-Age=100";

fn ea_case(c: &mut Case, store: &mut Store) {
    let name = c.str("case").to_string();
    let answers = c
        .inputs()
        .iter()
        .enumerate()
        .map(|(i, f)| HttpResult::Ok {
            status: 200,
            body: fixture(f),
            headers: Default::default(),
            set_cookies: if i == 0 && name == "01-first-run" {
                vec![FIRST_COOKIES.into()]
            } else {
                vec![]
            },
        })
        .collect();
    let mut http = Script { answers, asked: 0 };
    let at = c.at();
    let now = move || at;
    let mut io = ea::Io {
        http: &mut http,
        secrets: store,
        now: &now,
        cancelled: &|| false,
    };
    let result = ea::collect(&mut io, c.state_in());
    c.set("parsed", Value::Null);
    match result {
        Ok((obs, ns)) => {
            c.set("observations", observations(&obs));
            c.set("state_out", Value::Object(ns));
            let jar: Value = serde_json::from_str(store.0.as_deref().unwrap()).unwrap();
            c.set("cookie_jar_after", jar);
        }
        Err(e) => {
            c.set("observations", Value::Array(Vec::new()));
            c.set("state_out", Value::Null);
            c.set("error", s(e.0));
        }
    }
    assert_eq!(
        http.asked,
        c.inputs().len(),
        "{name}: every scripted answer is asked for"
    );
}

/// The case files of one source, in name order (numbered cases run in order).
fn cases(source: &str) -> Vec<(String, Value)> {
    let dir: PathBuf = playd_golden::path(&format!("parsers/{source}"));
    let mut names: Vec<String> = std::fs::read_dir(&dir)
        .unwrap_or_else(|e| panic!("{}: {e}", dir.display()))
        .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
        .collect();
    names.sort();
    names
        .into_iter()
        .map(|n| {
            assert!(n.ends_with(".json"), "{source}/{n}: not a case file");
            let v = read_json(&format!("parsers/{source}/{n}"));
            (n, v)
        })
        .collect()
}

#[test]
fn every_source_case_in_the_corpus_matches() {
    let mut checked = 0;
    for source in SOURCES {
        let mut store = Store(Some(JAR.into()));
        for (file, v) in cases(source) {
            let mut c = Case::new(v);
            let what = format!("parsers/{source}/{file}");
            assert_eq!(c.str("source"), source, "{what}");
            match (source, c.str("case")) {
                ("steam", "01-owned-first-run" | "02-recent-after-owned") => steam_case(&mut c),
                ("psn", "01-titles-first-run") => psn_case(&mut c, true),
                ("psn", "02-titles-unchanged") => psn_case(&mut c, false),
                ("xbox", "01-first-run" | "02-second-run") => xbox_case(&mut c),
                ("nintendo", "01-daily-first-run") => nintendo_case(&mut c, true),
                ("nintendo", "02-daily-unchanged") => nintendo_case(&mut c, false),
                (
                    "ea",
                    "01-first-run" | "02-hour-later" | "03-day-later" | "04-login-required" | "05-unauthenticated",
                ) => ea_case(&mut c, &mut store),
                (_, case) => panic!("{what}: case {case} is not handled by this test"),
            }
            c.check(&what);
            checked += 1;
        }
    }
    assert_eq!(checked, 13, "the corpus has 13 source cases (R0)");
}

/// A numbered case's `state_in` is the previous case's `state_out` (the README's rule), so running each from its own file
/// also runs them in a chain.
#[test]
fn numbered_cases_chain_their_state() {
    for source in SOURCES {
        let mut prev: Option<Value> = None;
        for (file, v) in cases(source) {
            let state_out = v["state_out"].clone();
            if let Some(p) = prev.take()
                && !v["state_in"].is_null()
            {
                assert_eq!(v["state_in"], p, "parsers/{source}/{file}");
            }
            if !state_out.is_null() {
                prev = Some(state_out);
            }
        }
    }
}
