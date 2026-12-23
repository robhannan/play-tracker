//! `AchSteam.kt`: Steam's `GetPlayerAchievements` answer ([`parse`]), which games to ask about ([`plan`]) and the address
//! ([`player_url`]). The fetch loop (`SteamAch.run`) is [`super::runs::steam_ach`] (R5c).

use super::contains_ignore_case;
use super::items::{self, AchItem};
use crate::json::{JsonObject, OrgJson};
use crate::zone::Instant;
use serde_json::Value;

pub const SOURCE: &str = "steam";
pub const STATE: &str = "ach:steam";
/// A key that keeps failing for another reason (not "no stats") is left alone after this many tries, until its play changes.
pub const MAX_FAILURES: i32 = 3;
pub const GAP_MS: u64 = 250;

/// `SteamAch.Reply`.
#[derive(Clone, Debug, PartialEq)]
pub enum Reply {
    Ok {
        earned: i32,
        total: i32,
        last_unlock: Option<i64>,
        items: Vec<AchItem>,
    },
    NoStats,
    Private,
    Failed(i32),
}

impl Reply {
    /// The Kotlin class's simple name (`Ok`, `NoStats`, `Private`, `Failed`).
    pub fn kind(&self) -> &'static str {
        match self {
            Reply::Ok { .. } => "Ok",
            Reply::NoStats => "NoStats",
            Reply::Private => "Private",
            Reply::Failed(_) => "Failed",
        }
    }
}

/// `SteamAch.parse`: `status` is the HTTP status (the error answers are 4xx with a body that still says why). Items are
/// read only when `app_id` is given, each stamped `at`.
pub fn parse(status: i32, body: &str, app_id: Option<&str>, at: &str) -> Reply {
    let ps = super::parse_object(body).and_then(|o| o.opt_object("playerstats").cloned());
    let err = ps.as_ref().map(|p| p.opt_string_or("error", "")).unwrap_or_default();
    if contains_ignore_case(&err, "no stats") {
        return Reply::NoStats;
    }
    if contains_ignore_case(&err, "not public") {
        return Reply::Private;
    }
    let Some(ps) = ps.filter(|_| (200..=299).contains(&status)) else {
        return Reply::Failed(status);
    };
    if !ps.opt_boolean_or("success", true) {
        return Reply::Failed(status);
    }
    let Some(arr) = ps.opt_array("achievements") else {
        return Reply::NoStats;
    };
    if arr.is_empty() {
        return Reply::NoStats;
    }
    let mut earned = 0;
    let mut last = 0i64;
    let mut out = Vec::new();
    for a in arr.iter().filter_map(Value::as_object) {
        let done = a.opt_int_or("achieved", 0) == 1;
        if done {
            earned += 1;
            last = last.max(a.opt_long_or("unlocktime", 0));
        }
        if let Some(app_id) = app_id {
            let id = a.opt_string_or("apiname", "");
            if id.is_empty() {
                continue;
            }
            let desc = items::desc(Some(&a.opt_string_or("description", "")));
            let t = a.opt_long_or("unlocktime", 0);
            // Steam leaves the description empty for a hidden achievement until it is earned.
            let hidden = desc.is_none();
            let mut item = AchItem::new(
                SOURCE,
                app_id,
                &id,
                &items::name(Some(&a.opt_string_or("name", ""))).unwrap_or_else(|| id.clone()),
                desc.as_deref(),
                done,
                (done && t > 0).then(|| Instant { second: t, nano: 0 }.iso()).as_deref(),
                None,
                hidden,
            );
            item.fetched_at = at.to_string();
            out.push(item);
        }
    }
    Reply::Ok {
        earned,
        total: arr.len() as i32,
        last_unlock: (last > 0).then_some(last),
        items: out,
    }
}

pub(crate) struct Play {
    pub(crate) appid: i64,
    pub(crate) minutes: i32,
    pub(crate) lp: i64,
}

pub(crate) fn plays(play_state: Option<&JsonObject>) -> Vec<Play> {
    let Some(g) = play_state.and_then(|s| s.opt_object("games")) else {
        return Vec::new();
    };
    g.iter()
        .filter_map(|(k, v)| {
            let id = super::to_long(k)?;
            let p = v.as_object()?;
            Some(Play {
                appid: id,
                minutes: p.opt_int_or("steam", 0) + p.opt_int_or("deck", 0) + p.opt_int_or("mac", 0),
                lp: p.opt_long_or("lp", 0),
            })
        })
        .collect()
}

/// `SteamAch.plan`: the re-checks, then dirty games (play changed since their entry), then failures under [`MAX_FAILURES`],
/// then the seed (never asked, most recently played first); at most `max`. Games with no play are never asked.
pub fn plan(play_state: Option<&JsonObject>, state: Option<&JsonObject>, max: usize) -> Vec<i64> {
    let g = state.and_then(|s| s.opt_object("g"));
    // associateBy: the last play of an id wins (two keys can parse to the same number, "7" and "07").
    let mut by_id: Vec<Play> = Vec::new();
    for p in plays(play_state).into_iter().filter(|p| p.minutes > 0) {
        match by_id.iter_mut().find(|q| q.appid == p.appid) {
            Some(q) => *q = p,
            None => by_id.push(p),
        }
    }
    let (mut recheck, mut dirty, mut retry, mut seed) = (vec![], vec![], vec![], vec![]);
    for p in by_id {
        match g.and_then(|g| g.opt_object(&p.appid.to_string())) {
            None => seed.push(p),
            Some(e) if e.opt_int_or("m", -1) != p.minutes || e.opt_long_or("lp", -1) != p.lp => dirty.push(p),
            Some(e) if e.opt_int_or("r", 0) == 1 => recheck.push(p),
            Some(e) if e.opt_string("s") == "err" && e.opt_int_or("f", 0) < MAX_FAILURES => retry.push(p),
            Some(_) => {}
        }
    }
    let newest_first = |a: &Play, b: &Play| {
        b.lp.cmp(&a.lp)
            .then(b.minutes.cmp(&a.minutes))
            .then(a.appid.cmp(&b.appid))
    };
    for v in [&mut recheck, &mut dirty, &mut retry, &mut seed] {
        v.sort_by(newest_first);
    }
    recheck
        .into_iter()
        .chain(dirty)
        .chain(retry)
        .chain(seed)
        .map(|p| p.appid)
        .take(max)
        .collect()
}

/// `SteamAch.playerUrl`: `l=english` makes the answer carry each achievement's name and description.
pub fn player_url(key: &str, steam_id: &str, app_id: i64) -> String {
    format!(
        "https://api.steampowered.com/ISteamUserStats/GetPlayerAchievements/v1/?key={}&steamid={}&appid={app_id}&l=english&format=json",
        items::url_encode(key),
        items::url_encode(steam_id)
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn play(g: &[(i64, i32, i64)]) -> JsonObject {
        let games: JsonObject = g
            .iter()
            .map(|(id, m, lp)| (id.to_string(), json!({"steam": m, "deck": 0, "mac": 0, "lp": lp})))
            .collect();
        json!({ "games": games }).as_object().cloned().unwrap()
    }

    fn entry(s: &str, m: i32, lp: i64, r: i32, f: i32) -> Value {
        let mut e = json!({"s": s, "m": m, "lp": lp, "t": 1});
        if r == 1 {
            e["r"] = json!(1);
        }
        if f > 0 {
            e["f"] = json!(f);
        }
        e
    }

    fn st(e: &[(i64, Value)]) -> JsonObject {
        let g: JsonObject = e.iter().map(|(id, j)| (id.to_string(), j.clone())).collect();
        json!({ "g": g }).as_object().cloned().unwrap()
    }

    // AchTest.steamParsesTheThreeAnswers
    #[test]
    fn steam_parses_the_three_answers() {
        let ok = parse(
            200,
            r#"{"playerstats":{"steamID":"1","gameName":"G","achievements":[{"apiname":"A","achieved":1,"unlocktime":1700000100},{"apiname":"B","achieved":0,"unlocktime":0},{"apiname":"C","achieved":1,"unlocktime":1700000900}],"success":true}}"#,
            None,
            "",
        );
        let Reply::Ok {
            earned,
            total,
            last_unlock,
            ..
        } = ok
        else {
            panic!("{ok:?}")
        };
        assert_eq!((earned, total, last_unlock), (2, 3, Some(1_700_000_900)));
        assert_eq!(
            parse(
                400,
                r#"{"playerstats":{"error":"Requested app has no stats","success":false}}"#,
                None,
                ""
            ),
            Reply::NoStats
        );
        assert_eq!(
            parse(
                200,
                r#"{"playerstats":{"steamID":"1","gameName":"G","success":true}}"#,
                None,
                ""
            ),
            Reply::NoStats
        );
        assert_eq!(
            parse(
                403,
                r#"{"playerstats":{"error":"Profile is not public","success":false}}"#,
                None,
                ""
            ),
            Reply::Private
        );
        assert_eq!(parse(500, "oops", None, ""), Reply::Failed(500));
        let none = parse(
            200,
            r#"{"playerstats":{"achievements":[{"apiname":"A","achieved":0,"unlocktime":0}],"success":true}}"#,
            None,
            "",
        );
        assert!(matches!(
            none,
            Reply::Ok {
                earned: 0,
                last_unlock: None,
                ..
            }
        ));
    }

    // AchTest.steamSeedsMostRecentFirstWithinTheCap
    #[test]
    fn steam_seeds_most_recent_first_within_the_cap() {
        let mut games: Vec<(i64, i32, i64)> = (1..=15).map(|i| (i, 60, 1_700_000_000 + i)).collect();
        games.push((99, 0, 1_800_000_000)); // no play: never asked
        assert_eq!(
            plan(Some(&play(&games)), None, 10),
            (6..=15).rev().collect::<Vec<i64>>()
        );
    }

    // AchTest.steamOrderIsRecheckThenChangedThenRetryThenSeed
    #[test]
    fn steam_order_is_recheck_then_changed_then_retry_then_seed() {
        let p = play(&[
            (1, 100, 10),
            (2, 200, 20),
            (3, 300, 30),
            (4, 400, 40),
            (5, 500, 50),
            (6, 600, 60),
        ]);
        let s = st(&[
            (1, entry("ok", 100, 10, 1, 0)),
            (2, entry("ok", 150, 20, 0, 0)),
            (3, entry("none", 300, 30, 0, 0)),
            (4, entry("err", 400, 40, 0, 1)),
            (5, entry("err", 500, 50, 0, 3)),
        ]);
        assert_eq!(plan(Some(&p), Some(&s), 10), [1, 2, 4, 6]);
        assert_eq!(plan(Some(&p), Some(&s), 2), [1, 2]);
        assert_eq!(
            plan(
                Some(&play(&[(3, 330, 31)])),
                Some(&st(&[(3, entry("none", 300, 30, 0, 0))])),
                10
            ),
            [3]
        );
    }

    #[test]
    fn the_player_address_encodes_the_key() {
        assert_eq!(
            player_url("a b", "765", 480),
            "https://api.steampowered.com/ISteamUserStats/GetPlayerAchievements/v1/?key=a+b&steamid=765&appid=480&l=english&format=json"
        );
    }
}
