//! `SteamParse.kt`: Steam Web API parsing and diffing.
//!
//! Platforms: `deck` = playtime_deck_forever, `mac` = playtime_mac_forever, `steam` = playtime_forever - deck - mac, floored at
//! 0 (Deck play is counted inside linux, so linux is not a platform of its own).
//!
//! State: `{"owned_at": iso?, "games": {"<appid>": {"steam": m, "deck": m, "mac": m, "lp": epochSeconds?}}}`. Games with no
//! playtime and no last-played are not stored.

use super::art_hint::{ArtCand, ArtHint, ArtSet, ArtShape};
use super::{BadResponse, Diff, bad, non_empty, obj, parse_object, str_or_null};
use crate::json::{JsonObject, OrgJson, Value};
use crate::model::{Kind, Observation};
use crate::zone::Instant;

pub const SOURCE: &str = "steam";
/// The [`parse_games`] error that is a `JSONException` in Kotlin (not caught by the source, so the run records the class).
pub const APPID_NOT_A_NUMBER: &str = "appid is not a number";

/// Steam reports 86400 (1970-01-02) for some old games never played with tracking; anything this early is unknown.
const MIN_VALID_LAST_PLAYED: i64 = 100_000;

/// `SteamGame`: one game as Steam reports it. `deck` and `mac` are `None` when the response has no such field.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SteamGame {
    pub appid: i64,
    pub name: Option<String>,
    pub forever: i32,
    pub deck: Option<i32>,
    pub mac: Option<i32>,
    pub last_played: Option<i64>,
}

/// `artOf`: Steam's public CDN by appid (poster `library_600x900.jpg`, backdrop `header.jpg`, logo `logo.png`).
pub fn art_of(appid: i64) -> ArtSet {
    let base = format!("https://cdn.cloudflare.steamstatic.com/steam/apps/{appid}/");
    ArtSet {
        poster: Some(ArtCand::new(format!("{base}library_600x900.jpg"), ArtShape::Portrait)),
        backdrop: Some(ArtCand::new(format!("{base}header.jpg"), ArtShape::Landscape)),
        logo: Some(format!("{base}logo.png")),
    }
}

/// `artHints`: games with play or a last-played time only.
pub fn art_hints(games: &[SteamGame]) -> Vec<ArtHint> {
    games
        .iter()
        .filter(|g| g.forever > 0 || g.last_played.unwrap_or(0) >= MIN_VALID_LAST_PLAYED)
        .flat_map(|g| art_of(g.appid).hints(SOURCE, &g.appid.to_string()))
        .collect()
}

/// `getLong`: a number's `longValue()`, or a string `Long.parseLong` reads; anything else throws (`JSONException`).
fn get_long(o: &JsonObject, k: &str) -> Option<i64> {
    match o.opt(k)? {
        Value::Number(_) => o.opt_number(k).map(|n| n.long_value()),
        Value::String(s) => s.parse().ok(),
        _ => None,
    }
}

/// `parseGames`: `response.games` of either endpoint; no `games` is an empty list (nothing played in two weeks, or a private
/// profile). Kotlin throws a `JSONException` (not caught by the source) for an `appid` that is not a long; that is an error
/// here too.
pub fn parse_games(body: &str) -> Result<Vec<SteamGame>, BadResponse> {
    let root = parse_object(body).ok_or_else(|| bad("not a Steam response"))?;
    let response = root.opt_object("response").ok_or_else(|| bad("not a Steam response"))?;
    let Some(arr) = response.opt_array("games") else {
        return Ok(Vec::new());
    };
    let mut out = Vec::with_capacity(arr.len());
    for v in arr {
        let Some(g) = v.as_object() else { continue };
        if !g.has("appid") {
            continue;
        }
        let appid = get_long(g, "appid").ok_or_else(|| bad(APPID_NOT_A_NUMBER))?;
        out.push(SteamGame {
            appid,
            name: non_empty(g.opt_string_or("name", "")),
            forever: g.opt_int_or("playtime_forever", 0).max(0),
            deck: g
                .has("playtime_deck_forever")
                .then(|| g.opt_int("playtime_deck_forever").max(0)),
            mac: g
                .has("playtime_mac_forever")
                .then(|| g.opt_int("playtime_mac_forever").max(0)),
            last_played: g.has("rtime_last_played").then(|| g.opt_long("rtime_last_played")),
        });
    }
    Ok(out)
}

/// `diff`: a total for each platform whose minutes rose (or first sight with play; a game with only a last-played gives one
/// `steam` total of 0), and the new state. A fall or a missing game is recorded in the state, never emitted. `owned_at` is
/// set after a full (owned-games) fetch.
pub fn diff(games: &[SteamGame], state: Option<&JsonObject>, observed_at: Instant, owned_at: Option<&str>) -> Diff {
    let prev_games = state.and_then(|s| s.opt_object("games"));
    let mut new_games = prev_games.cloned().unwrap_or_default();
    let mut out = Vec::new();
    let at = observed_at.iso();
    for g in games {
        let id = g.appid.to_string();
        let p = prev_games.and_then(|pg| pg.opt_object(&id));
        let deck = g.deck.or_else(|| p.map(|p| p.opt_int_or("deck", 0))).unwrap_or(0);
        let mac = g.mac.or_else(|| p.map(|p| p.opt_int_or("mac", 0))).unwrap_or(0);
        let steam = g.forever.wrapping_sub(deck).wrapping_sub(mac).max(0);
        let lp = g
            .last_played
            .filter(|&l| l >= MIN_VALID_LAST_PLAYED)
            .or_else(|| p.filter(|p| p.has("lp")).and_then(|p| get_long(p, "lp")));
        if p.is_none() && g.forever == 0 && lp.is_none() {
            continue;
        }
        let lp_iso = lp.map(|l| Instant::of_epoch_second(l).iso());
        for (platform, minutes) in [("steam", steam), ("deck", deck), ("mac", mac)] {
            let emit = match p {
                None => minutes > 0 || (platform == "steam" && lp.is_some() && g.forever == 0),
                Some(p) => minutes > p.opt_int_or(platform, 0),
            };
            if !emit {
                continue;
            }
            out.push(Observation {
                source: SOURCE.into(),
                kind: Kind::Total,
                observed_at: at.clone(),
                source_game_id: Some(id.clone()),
                title: g.name.clone(),
                platform: Some(platform.into()),
                payload: obj([
                    ("minutes", minutes.into()),
                    ("last_played", str_or_null(lp_iso.as_deref())),
                    ("first_played", Value::Null),
                ]),
                dedupe_key: Some(format!("steam:{id}:{platform}:{minutes}:{}", lp.unwrap_or(0))),
            });
        }
        let mut s = obj([("steam", steam.into()), ("deck", deck.into()), ("mac", mac.into())]);
        if let Some(l) = lp {
            s.insert("lp".into(), l.into());
        }
        new_games.insert(id, Value::Object(s));
    }
    let mut ns = obj([("games", Value::Object(new_games))]);
    let owned = owned_at
        .map(str::to_string)
        .or_else(|| state.and_then(|s| non_empty(s.opt_string_or("owned_at", ""))));
    if let Some(o) = owned {
        ns.insert("owned_at".into(), o.into());
    }
    (out, ns)
}
