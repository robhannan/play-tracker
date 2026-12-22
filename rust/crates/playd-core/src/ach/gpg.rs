//! `AchGpg.kt`: Google Play Games achievements as the Mac pushes them to `POST /v1/gpg` (WP14 part B), keyed
//! `('android', <package>)`. Writing the result (`Db.commitGpg`) and the route are R4's and R5's.

use super::items::{self, AchItem};
use super::kt_take;
use super::row::AchRow;
use crate::art::urls;
use crate::json::{JNum, JsonObject};
use crate::model::{InvalidObservation, Kind, MAX_FIELD, Observation};
use crate::text::{is_kt_whitespace, kt_trim};
use crate::zone::Instant;
use serde_json::{Value, json};
use std::collections::HashMap;

/// The key's source and platform (the phone app's).
pub const SOURCE: &str = "android";
/// The `runs` row's source: the Sources card's "Google Play Games".
pub const RUN_SOURCE: &str = "gpg";
pub const MAX_GAMES: usize = 2000;
pub const MAX_ACHIEVEMENTS: usize = 20000;
/// Short enough that `gpg:<package>:<time>` stays within `Observation.MAX_KEY`.
const MAX_PACKAGE: usize = 200;
const MAX_ACH_ID: usize = 128;

/// What a payload holds (see the Kotlin): rows per game with achievements, the unlocked items, the `total` observations,
/// and the counts accepted and skipped.
#[derive(Clone, Debug, PartialEq)]
pub struct Parsed {
    pub rows: Vec<AchRow>,
    pub items: Vec<AchItem>,
    pub totals: Vec<Observation>,
    pub games: usize,
    pub achievements: usize,
    pub skipped: usize,
}

/// `[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+`, the whole text.
fn is_package(s: &str) -> bool {
    let parts: Vec<&str> = s.split('.').collect();
    parts.len() >= 2
        && parts.iter().all(|p| {
            let mut c = p.chars();
            c.next().is_some_and(|f| f.is_ascii_alphabetic()) && c.all(|x| x.is_ascii_alphanumeric() || x == '_')
        })
}

/// `AchGpg.packageOf`.
pub fn package_of(v: Option<&Value>) -> Option<String> {
    let s = kt_trim(v?.as_str()?);
    (super::kt_len(s) <= MAX_PACKAGE && is_package(s)).then(|| s.to_string())
}

fn str_of<'a>(o: &'a JsonObject, k: &str) -> Option<&'a str> {
    o.get(k)
        .and_then(Value::as_str)
        .filter(|s| !s.chars().all(is_kt_whitespace))
}

/// A count given as a number or a numeric string; `None` otherwise or when negative.
fn count(v: Option<&Value>) -> Option<i32> {
    match v? {
        Value::Number(n) => {
            let d = JNum::of(n).double_value();
            (!d.is_nan() && d >= 0.0 && d <= f64::from(i32::MAX)).then_some(d as i32)
        }
        Value::String(s) => super::to_int(kt_trim(s)).filter(|&n| n >= 0),
        _ => None,
    }
}

/// `AchGpg.time`: an ISO time as whole-second UTC, or `None` when absent or not a time.
pub fn time(v: Option<&Value>) -> Option<String> {
    let s = kt_trim(v?.as_str()?);
    if s.is_empty() {
        return None;
    }
    Instant::parse(s).map(|i| i.iso())
}

fn clip(s: Option<&str>, n: usize) -> Option<String> {
    let t = kt_trim(s?);
    (!t.is_empty()).then(|| kt_take(t, n).to_string())
}

fn app_id(v: Option<&Value>) -> Option<String> {
    match v? {
        Value::String(s) => Some(s.clone()),
        Value::Number(n) => Some(JNum::of(n).long_value().to_string()),
        _ => None,
    }
}

fn array<'a>(root: &'a JsonObject, k: &str, what: &str) -> Result<&'a [Value], InvalidObservation> {
    match root.get(k) {
        None | Some(Value::Null) => Ok(&[]),
        Some(Value::Array(a)) => Ok(a),
        Some(_) => Err(InvalidObservation(format!("{what} must be an array"))),
    }
}

struct Game {
    pkg: String,
    name: Option<String>,
    last_played: Option<String>,
    unlocked: Option<i32>,
    total: Option<i32>,
}

/// `AchGpg.parse`. `Err` (a safe message, no values) for a body that is not the payload or is over the caps.
pub fn parse(body: &str, now: Instant) -> Result<Parsed, InvalidObservation> {
    let root = super::parse_object(body).ok_or_else(|| InvalidObservation("body is not a JSON object".into()))?;
    let games = array(&root, "games", "games")?;
    let achs = array(&root, "achievements", "achievements")?;
    if games.len() > MAX_GAMES {
        return Err(InvalidObservation("too many games".into()));
    }
    if achs.len() > MAX_ACHIEVEMENTS {
        return Err(InvalidObservation("too many achievements".into()));
    }
    let fetched_at = time(root.get("fetched_at")).unwrap_or_else(|| now.iso());
    let at = now.iso();
    let mut skipped = 0;

    let mut by_pkg: Vec<Game> = Vec::new();
    let mut pkg_of_app: HashMap<String, String> = HashMap::new();
    for g in games {
        let g = g.as_object();
        let pkg = g.and_then(|g| package_of(g.get("package")));
        let (Some(g), Some(pkg)) = (g, pkg) else {
            skipped += 1;
            continue;
        };
        if by_pkg.iter().any(|x| x.pkg == pkg) {
            skipped += 1;
            continue;
        }
        if let Some(app) = app_id(g.get("app_id"))
            .map(|a| kt_trim(&a).to_string())
            .filter(|a| !a.is_empty())
        {
            pkg_of_app.entry(app).or_insert_with(|| pkg.clone());
        }
        by_pkg.push(Game {
            name: clip(str_of(g, "name"), MAX_FIELD),
            last_played: time(g.get("last_played")),
            unlocked: count(g.get("unlocked")),
            total: count(g.get("total")),
            pkg,
        });
    }

    let mut items: Vec<AchItem> = Vec::new();
    let mut xp: HashMap<String, i64> = HashMap::new();
    let mut last_unlock: HashMap<String, String> = HashMap::new();
    for a in achs {
        let Some(a) = a.as_object() else {
            skipped += 1;
            continue;
        };
        let app = app_id(a.get("app_id")).map(|s| kt_trim(&s).to_string());
        let pkg = package_of(a.get("package")).or_else(|| app.and_then(|app| pkg_of_app.get(&app).cloned()));
        let id = str_of(a, "id")
            .map(kt_trim)
            .filter(|id| super::kt_len(id) <= MAX_ACH_ID);
        let name = items::name(a.get("name").and_then(Value::as_str));
        let (Some(pkg), Some(id), Some(name)) = (pkg, id, name) else {
            skipped += 1;
            continue;
        };
        if items.iter().any(|i| i.source_game_id == pkg && i.ach_id == id) {
            skipped += 1;
            continue;
        }
        let unlocked_at = time(a.get("unlocked_at"));
        items.push(AchItem {
            fetched_at: at.clone(),
            icon: urls::icon(a.get("icon").and_then(Value::as_str), None),
            ..AchItem::new(
                SOURCE,
                &pkg,
                id,
                &name,
                items::desc(a.get("description").and_then(Value::as_str)).as_deref(),
                true,
                unlocked_at.as_deref(),
                items::percent(a.get("rarity")),
                false,
            )
        });
        if let Some(x) = count(a.get("xp")) {
            *xp.entry(pkg.clone()).or_insert(0) += i64::from(x);
        }
        if let Some(u) = unlocked_at {
            let e = last_unlock.entry(pkg).or_insert_with(|| u.clone());
            if u > *e {
                *e = u;
            }
        }
    }

    let mut rows = Vec::new();
    let mut totals = Vec::new();
    for g in &by_pkg {
        let listed = items.iter().filter(|i| i.source_game_id == g.pkg).count() as i32;
        let earned = g.unlocked.unwrap_or(listed);
        let total = g.total.filter(|&t| t > 0 && t >= earned);
        if total.is_some() || earned > 0 {
            let detail = xp.get(&g.pkg).map(|x| {
                let mut d = JsonObject::new();
                d.insert("xp".into(), json!(x));
                d
            });
            rows.push(AchRow {
                last_unlock: last_unlock.get(&g.pkg).cloned(),
                detail,
                fetched_at: at.clone(),
                ..AchRow::new(SOURCE, &g.pkg, earned, total)
            });
        }
        if let Some(o) = total_observation(&g.pkg, g.name.as_deref(), g.last_played.as_deref(), &fetched_at) {
            totals.push(o);
        }
    }
    let (games, achievements) = (by_pkg.len(), items.len());
    Ok(Parsed {
        rows,
        items,
        totals,
        games,
        achievements,
        skipped,
    })
}

/// `AchGpg.totalObservation`: "played on `last_played`", minutes unknown (decision 7), dedupe key
/// `gpg:<package>:<last_played>`.
pub fn total_observation(
    pkg: &str,
    name: Option<&str>,
    last_played: Option<&str>,
    observed_at: &str,
) -> Option<Observation> {
    let lp = last_played?;
    let mut payload = JsonObject::new();
    payload.insert("minutes".into(), Value::Null);
    payload.insert("last_played".into(), json!(lp));
    payload.insert("first_played".into(), Value::Null);
    Some(Observation {
        source: SOURCE.into(),
        kind: Kind::Total,
        observed_at: observed_at.into(),
        source_game_id: Some(pkg.into()),
        title: name.map(str::to_string),
        platform: Some(SOURCE.into()),
        payload,
        dedupe_key: Some(format!("gpg:{pkg}:{lp}")),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::json::OrgJson;

    fn now() -> Instant {
        Instant::parse("2026-12-17T12:00:00Z").unwrap()
    }

    const PAYLOAD: &str = r#"
        {"player_id":"g000","gamer_tag":"Someone","fetched_at":"2026-12-17T11:59:30.123Z",
         "games":[
          {"app_id":"111","package":"com.example.cards","name":"Card Game","last_played":"2026-12-17T11:58:07.332Z","unlocked":2,"total":3,"icon":"https://lh3.googleusercontent.com/game1"},
          {"app_id":"222","package":"com.example.done","name":"Finished Game","last_played":"2026-12-10T09:00:00Z","unlocked":1,"total":1,"icon":null},
          {"app_id":"333","package":null,"name":"PC Only Game","last_played":"2026-12-01T10:00:00Z","unlocked":4,"total":10,"icon":null},
          {"app_id":"444","package":"com.example.noach","name":"No Achievements","last_played":"2026-12-12T20:00:00Z","unlocked":0,"total":0,"icon":null},
          {"app_id":"555","package":"com.example.nolast","name":"Never Dated","last_played":null,"unlocked":null,"total":null,"icon":null}
         ],
         "achievements":[
          {"app_id":"111","package":"com.example.cards","id":"CgkAAA1","unlocked_at":"2026-12-15T20:00:00.500Z","xp":"1000","name":"First  win","description":"Win\n once","icon":"https://lh3.googleusercontent.com/a1","rarity":21.21},
          {"app_id":"111","package":null,"id":"CgkAAA2","unlocked_at":"2026-12-17T11:50:00Z","xp":"500","name":"Second","description":null,"icon":"http://lh5.ggpht.com/a2","rarity":"3.5"},
          {"app_id":"222","package":"com.example.done","id":"CgkBBB1","unlocked_at":"2026-12-10T08:59:00Z","xp":null,"name":"The End","description":"Finish the story","icon":"https://evil.example.com/x.png","rarity":null},
          {"app_id":"333","package":null,"id":"CgkCCC1","unlocked_at":"2026-12-01T10:00:00Z","xp":"100","name":"Unmapped","description":null,"icon":null,"rarity":null},
          {"app_id":"111","package":"com.example.cards","id":"CgkAAA3","unlocked_at":null,"xp":"x","name":null,"description":null,"icon":null,"rarity":null},
          {"app_id":"111","package":"com.example.cards","id":"CgkAAA1","unlocked_at":"2026-12-15T20:00:00Z","xp":"1000","name":"First win","description":null,"icon":null,"rarity":null},
          null
         ]}"#;

    // GpgTest.parsesGamesAchievementsAndLastPlayed
    #[test]
    fn parses_games_achievements_and_last_played() {
        let p = parse(PAYLOAD, now()).unwrap();
        assert_eq!((p.games, p.achievements, p.skipped), (4, 3, 5));
        let row = |id: &str| p.rows.iter().find(|r| r.source_game_id == id).unwrap();
        assert_eq!(p.rows.len(), 2);
        let cards = row("com.example.cards");
        assert_eq!(cards.source, "android");
        assert_eq!((cards.earned, cards.total, cards.completed()), (2, Some(3), false));
        assert_eq!(cards.last_unlock.as_deref(), Some("2026-12-17T11:50:00Z"));
        assert_eq!(cards.detail.as_ref().unwrap().opt_long("xp"), 1500);
        assert_eq!(cards.percent(), 66);
        let done = row("com.example.done");
        assert!(done.completed());
        assert_eq!(done.percent(), 100);
        assert_eq!(done.detail, None);

        let item = |id: &str| p.items.iter().find(|i| i.ach_id == id).unwrap();
        assert_eq!(
            p.items.iter().map(|i| i.ach_id.as_str()).collect::<Vec<_>>(),
            ["CgkAAA1", "CgkAAA2", "CgkBBB1"]
        );
        let a1 = item("CgkAAA1");
        assert_eq!(
            (a1.source.as_str(), a1.source_game_id.as_str()),
            ("android", "com.example.cards")
        );
        assert!(a1.earned);
        assert_eq!(a1.earned_at.as_deref(), Some("2026-12-15T20:00:00Z"));
        assert_eq!(
            (a1.name.as_str(), a1.description.as_deref()),
            ("First win", Some("Win once"))
        );
        assert_eq!(a1.rarity, Some(21.21));
        assert_eq!(a1.icon.as_deref(), Some("https://lh3.googleusercontent.com/a1"));
        let a2 = item("CgkAAA2");
        assert_eq!(
            a2.source_game_id, "com.example.cards",
            "package from its game's app_id in the same payload"
        );
        assert_eq!(a2.icon.as_deref(), Some("https://lh5.ggpht.com/a2"));
        assert_eq!(a2.rarity, Some(3.5));
        assert_eq!(item("CgkBBB1").icon, None);

        let ids: Vec<&str> = p.totals.iter().filter_map(|t| t.source_game_id.as_deref()).collect();
        assert_eq!(ids, ["com.example.cards", "com.example.done", "com.example.noach"]);
        let t = &p.totals[0];
        assert_eq!(
            (t.source.as_str(), t.platform.as_deref(), t.kind),
            ("android", Some("android"), Kind::Total)
        );
        assert_eq!(t.title.as_deref(), Some("Card Game"));
        assert_eq!(t.observed_at, "2026-12-17T11:59:30Z");
        assert_eq!(
            t.dedupe_key.as_deref(),
            Some("gpg:com.example.cards:2026-12-17T11:58:07Z")
        );
        assert_eq!(
            Value::Object(t.payload.clone()),
            json!({"minutes": null, "last_played": "2026-12-17T11:58:07Z", "first_played": null})
        );
    }

    // GpgTest.nothingWithoutAPackageIsStored
    #[test]
    fn nothing_without_a_package_is_stored() {
        let body = r#"{"games":[{"app_id":"1","package":null,"name":"A","last_played":"2026-12-01T00:00:00Z","unlocked":1,"total":2},
            {"app_id":"2","package":"not a package","name":"B","last_played":"2026-12-01T00:00:00Z","unlocked":1,"total":2},
            {"app_id":"3","package":"nodots","name":"C","last_played":"2026-12-01T00:00:00Z","unlocked":1,"total":2}],
            "achievements":[{"app_id":"1","package":null,"id":"x","unlocked_at":"2026-12-01T00:00:00Z","name":"N"}]}"#;
        let p = parse(body, now()).unwrap();
        assert_eq!((p.games, p.achievements, p.skipped), (0, 0, 4));
        assert!(p.rows.is_empty() && p.items.is_empty() && p.totals.is_empty());
    }

    // GpgTest.lenientOnMissingPartsStrictOnShapeAndSize
    #[test]
    fn lenient_on_missing_parts_strict_on_shape_and_size() {
        let empty = parse(r#"{"fetched_at":null}"#, now()).unwrap();
        assert_eq!((empty.games, empty.skipped), (0, 0));
        for bad in ["[]", "nope", r#"{"games":{}}"#, r#"{"achievements":"x"}"#] {
            let e = parse(bad, now()).unwrap_err();
            assert!(!e.0.contains("x\""), "{bad}");
        }
        let many = json!({ "games": vec![json!({}); MAX_GAMES + 1] }).to_string();
        assert_eq!(parse(&many, now()).unwrap_err().0, "too many games");
        let lots = json!({ "achievements": vec![1; MAX_ACHIEVEMENTS + 1] }).to_string();
        assert_eq!(parse(&lots, now()).unwrap_err().0, "too many achievements");
        let p = parse(r#"{"fetched_at":"yesterday","games":[{"package":"a.b","last_played":"2026-12-01T00:00:00Z","unlocked":"2","total":"4"}]}"#, now()).unwrap();
        assert_eq!(p.totals[0].observed_at, now().iso());
        assert_eq!((p.rows[0].earned, p.rows[0].total), (2, Some(4)));
    }
}
