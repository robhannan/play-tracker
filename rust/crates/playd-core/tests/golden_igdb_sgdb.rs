//! The IGDB and SteamGridDB parsers against the golden corpus (WP16 R2d): every file in `rust/golden/parsers/{igdb,sgdb}`.
//! Each case is parsed from its own `inputs` and compared whole with the reflected `parsed` value (Kotlin property names,
//! enum constants, a `Pair` as a two-item list) and its extras (`choose`, `pick`). A case this test does not know fails,
//! so a new case in the corpus fails until it is handled here.

use playd_core::art::sgdb::{self, SgdbGame, SgdbImage, SgdbMatchResult, SgdbStored};
use playd_core::igdb::parse as igdb;
use playd_core::igdb::run::parse_token;
use playd_core::json::Value;
use playd_core::zone::Instant;
use playd_golden::{assert_json, read_json};

/// `android/core/src/testFixtures/resources`, where the corpus's `inputs` are.
fn fixture(rel: &str) -> String {
    let p = playd_golden::dir()
        .join("../../android/core/src/testFixtures/resources")
        .join(rel);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

fn object(pairs: Vec<(&str, Value)>) -> Value {
    Value::Object(pairs.into_iter().map(|(k, v)| (k.to_string(), v)).collect())
}

fn opt<T: Into<Value>>(v: Option<T>) -> Value {
    v.map_or(Value::Null, Into::into)
}

fn list<T>(items: Option<Vec<T>>, f: impl Fn(&T) -> Value) -> Value {
    items.map_or(Value::Null, |v| Value::Array(v.iter().map(f).collect()))
}

fn game(g: &SgdbGame) -> Value {
    object(vec![
        ("id", g.id.into()),
        ("name", g.name.clone().into()),
        ("verified", g.verified.into()),
        ("year", opt(g.year)),
    ])
}

fn image(i: &SgdbImage) -> Value {
    object(vec![
        ("epilepsy", i.epilepsy.into()),
        ("height", i.height.into()),
        ("humor", i.humor.into()),
        ("mime", i.mime.clone().into()),
        ("nsfw", i.nsfw.into()),
        ("style", i.style.clone().into()),
        ("thumb", opt(i.thumb.clone())),
        ("url", i.url.clone().into()),
        ("width", i.width.into()),
    ])
}

fn stored(s: Option<SgdbStored>) -> Value {
    s.map_or(Value::Null, |s| {
        object(vec![
            ("full", opt(s.full)),
            ("height", s.height.into()),
            ("shape", s.shape.constant().into()),
            ("url", s.url.into()),
            ("width", s.width.into()),
        ])
    })
}

fn chosen(r: &SgdbMatchResult) -> Value {
    object(vec![
        ("confidence", r.confidence.name().into()),
        ("game", r.game.as_ref().map_or(Value::Null, game)),
    ])
}

fn igdb_case(name: &str, input: &str, case: &Value) -> Value {
    match name {
        "token" => {
            let at = Instant::parse(case["observed_at"].as_str().unwrap()).unwrap();
            parse_token(input, at).map_or(Value::Null, |(_, expires)| {
                Value::Array(vec!["<access token>".into(), expires.to_string().into()])
            })
        }
        "ext_psn" | "ext_steam" | "ext_x360" => list(igdb::external(input), |e| {
            object(vec![
                ("gameId", e.game_id.into()),
                ("name", opt(e.name.clone())),
                ("uid", e.uid.clone().into()),
            ])
        }),
        "games" => list(igdb::games(input), |o| Value::Object(o.clone())),
        "search_oot" => list(igdb::search(input), |c| {
            object(vec![
                ("coverId", opt(c.cover_id.clone())),
                ("dated", c.dated.into()),
                ("id", c.id.into()),
                ("name", c.name.clone().into()),
                (
                    "platforms",
                    Value::Array(c.platforms.iter().map(|p| (*p).into()).collect()),
                ),
                ("type", c.type_.into()),
                ("year", opt(c.year)),
            ])
        }),
        "slug" => igdb::slug(input).map_or(Value::Null, |(id, name)| Value::Array(vec![id.into(), opt(name)])),
        "ttb" => igdb::time_to_beat(input).map_or(Value::Null, |m| {
            Value::Object(
                m.iter()
                    .map(|(id, t)| {
                        let v = object(vec![
                            ("completely", opt(t.completely)),
                            ("count", opt(t.count)),
                            ("hastily", opt(t.hastily)),
                            ("normally", opt(t.normally)),
                        ]);
                        (id.to_string(), v)
                    })
                    .collect(),
            )
        }),
        _ => panic!("igdb/{name}: a case this test does not know"),
    }
}

fn sgdb_case(name: &str, input: &str, case: &Value) {
    let what = format!("sgdb/{name}");
    match name {
        "game-portal2" | "notfound" => {
            let parsed = sgdb::parse::game(input).as_ref().map_or(Value::Null, game);
            assert_json(&what, &parsed, &case["parsed"]);
        }
        _ if name.starts_with("search-") => {
            let found = sgdb::parse::search(input);
            assert_json(&what, &list(found.clone(), game), &case["parsed"]);
            let choose = &case["choose"];
            let title = choose["name"].as_str().unwrap();
            let r = sgdb::matching::choose(title, None, &found.unwrap_or_default());
            assert_json(&format!("{what} choose"), &chosen(&r), &choose["result"]);
        }
        _ => {
            let (kind, _) = name.split_once('-').unwrap();
            let images = sgdb::parse::images(input);
            assert_json(&what, &list(images.clone(), image), &case["parsed"]);
            let pick = images.map(|i| match kind {
                "grids" => sgdb::pick::poster(&i),
                "heroes" => sgdb::pick::backdrop(&i),
                "logos" => sgdb::pick::logo(&i),
                "icons" => sgdb::pick::icon(&i),
                _ => panic!("{what}: a case this test does not know"),
            });
            assert_json(&format!("{what} pick"), &stored(pick.flatten()), &case["pick"]);
        }
    }
}

fn cases(source: &str) -> Vec<(String, Value)> {
    let dir = playd_golden::path(&format!("parsers/{source}"));
    let mut names: Vec<String> = std::fs::read_dir(&dir)
        .unwrap_or_else(|e| panic!("{}: {e}", dir.display()))
        .map(|e| e.unwrap().file_name().into_string().unwrap())
        .filter(|n| n.ends_with(".json"))
        .collect();
    names.sort();
    assert!(!names.is_empty(), "no {source} cases");
    names
        .into_iter()
        .map(|n| {
            let case = read_json(&format!("parsers/{source}/{n}"));
            (n.trim_end_matches(".json").to_string(), case)
        })
        .collect()
}

fn input(case: &Value) -> String {
    let inputs = case["inputs"].as_array().unwrap();
    assert_eq!(inputs.len(), 1, "one input a case");
    fixture(inputs[0].as_str().unwrap())
}

#[test]
fn igdb_cases_match_the_corpus() {
    for (name, case) in cases("igdb") {
        assert_eq!(case["case"], Value::from(name.clone()));
        assert_eq!(case["observations"], Value::Array(vec![]));
        let parsed = igdb_case(&name, &input(&case), &case);
        assert_json(&format!("igdb/{name}"), &parsed, &case["parsed"]);
    }
}

#[test]
fn sgdb_cases_match_the_corpus() {
    for (name, case) in cases("sgdb") {
        assert_eq!(case["case"], Value::from(name.clone()));
        assert_eq!(case["observations"], Value::Array(vec![]));
        sgdb_case(&name, &input(&case), &case);
    }
}
