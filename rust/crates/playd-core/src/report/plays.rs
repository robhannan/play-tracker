//! `GET /v1/plays` (PLAN.md 4.4): the play of a range of local days as JSON, for clients on the TV (the Rewind
//! screensaver's games mode, a "last played" rating card). Games are ordered as the report's banner picks its game
//! ([`super::hero::last_played`]): by last day, then the latest moment of play known that day, then minutes, so the
//! first game is the one played last. Reads only; the card rates a game through `POST /v1/prefs` with the `game` given.

use std::cmp::Ordering;
use std::collections::{BTreeMap, BTreeSet, HashMap};

use serde_json::{Value, json};

use super::art_view::{ArtRef, GameArt};
use super::game_key;
use super::report_data::{ReportDay, ReportGame, ReportSession, fmt};
use crate::prefs::GamePrefs;
use crate::text::cmp_utf16;
use crate::zone::{Instant, LocalDate, Zone};

/// The longest range one request may ask for, in days (a year, leap day included).
pub const MAX_DAYS: i64 = 366;

/// An inclusive range of local days.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Range {
    pub from: LocalDate,
    pub to: LocalDate,
}

impl Range {
    /// `from` and `to` as `YYYY-MM-DD`. `to` defaults to `today`, `from` to `to`; `from` after `to`, or more than
    /// [`MAX_DAYS`] days, is refused.
    pub fn parse(from: Option<&str>, to: Option<&str>, today: LocalDate) -> Result<Range, &'static str> {
        let date = |s: &str| LocalDate::parse(s).filter(|d| d.to_string() == s);
        let to = match to {
            None => today,
            Some(s) => date(s).ok_or("bad to")?,
        };
        let from = match from {
            None => to,
            Some(s) => date(s).ok_or("bad from")?,
        };
        if from > to {
            return Err("from is after to");
        }
        if to.epoch_day() - from.epoch_day() >= MAX_DAYS {
            return Err("range over 366 days");
        }
        Ok(Range { from, to })
    }

    fn contains(&self, d: LocalDate) -> bool {
        self.from <= d && d <= self.to
    }

    /// The UTC instants to read sessions between: a day of room on each side for the zone's offset.
    pub fn session_bounds(&self) -> (String, String) {
        (self.from.plus_days(-1).to_string(), self.to.plus_days(2).to_string())
    }
}

/// What the answer is made from: the play days and closed sessions read around the range, and the games, art and
/// prefs of the games played in it.
#[derive(Default)]
pub struct PlaysInput {
    pub games: Vec<ReportGame>,
    pub days: Vec<ReportDay>,
    pub sessions: Vec<ReportSession>,
    /// `ReportData.seen_at`: when a day-only source's latest play of a game on a platform arrived.
    pub seen_at: HashMap<(i32, String), Instant>,
    pub art: BTreeMap<i32, GameArt>,
    pub prefs: BTreeMap<i32, GamePrefs>,
}

#[derive(Default)]
struct Platform {
    minutes: i64,
    known: bool,
    dates: BTreeSet<LocalDate>,
}

struct Game<'a> {
    game: &'a ReportGame,
    platforms: BTreeMap<String, Platform>,
    last_day: LocalDate,
    /// The latest moment of play known on `last_day`, if any.
    last_moment: Option<Instant>,
    /// Minutes on `last_day`, the last tie-break.
    last_day_minutes: i64,
}

/// The answer's JSON: `{from, to, today, zone, games, days, sessions}`.
pub fn json(range: Range, today: LocalDate, zone: &Zone, input: &PlaysInput) -> Value {
    let known: HashMap<i32, &ReportGame> = input.games.iter().map(|g| (g.id, g)).collect();
    let mut days: Vec<(&ReportDay, LocalDate)> = input
        .days
        .iter()
        .filter(|d| known.contains_key(&d.game_id))
        .filter_map(|d| Some((d, LocalDate::parse(&d.date).filter(|x| range.contains(*x))?)))
        .collect();
    let mut sessions: Vec<(&ReportSession, i32, Instant, Instant)> = input
        .sessions
        .iter()
        .filter_map(|s| {
            let id = s.game_id.filter(|id| known.contains_key(id))?;
            let start = Instant::parse(&s.start)?;
            let end = s.end.as_deref().and_then(Instant::parse).filter(|e| *e >= start)?;
            range.contains(start.date(zone)).then_some((s, id, start, end))
        })
        .collect();

    let mut games: BTreeMap<i32, Game> = BTreeMap::new();
    for (d, date) in &days {
        let g = games.entry(d.game_id).or_insert_with(|| Game {
            game: known[&d.game_id],
            platforms: BTreeMap::new(),
            last_day: *date,
            last_moment: None,
            last_day_minutes: 0,
        });
        let p = g.platforms.entry(d.platform.clone()).or_default();
        p.minutes += i64::from(d.minutes);
        p.known |= d.known;
        p.dates.insert(*date);
        match date.cmp(&g.last_day) {
            Ordering::Greater => {
                g.last_day = *date;
                g.last_day_minutes = i64::from(d.minutes);
            }
            Ordering::Equal => g.last_day_minutes += i64::from(d.minutes),
            Ordering::Less => {}
        }
    }
    // The latest moment of the last day: a session's end, else (no session that day) when a day-only source's play was
    // seen, if that was on the day or the next (as the banner does: PLAN.md section 8, "Report: hero last played").
    for (_, id, start, end) in &sessions {
        if let Some(g) = games.get_mut(id)
            && start.date(zone) == g.last_day
            && g.last_moment.is_none_or(|m| *end > m)
        {
            g.last_moment = Some(*end);
        }
    }
    for g in games.values_mut().filter(|g| g.last_moment.is_none()) {
        g.last_moment = g
            .platforms
            .iter()
            .filter(|(_, p)| p.dates.contains(&g.last_day))
            .filter_map(|(platform, _)| input.seen_at.get(&(g.game.id, platform.clone())).copied())
            .filter(|at| {
                let day = at.date(zone);
                day == g.last_day || day == g.last_day.plus_days(1)
            })
            .max();
    }
    let mut ordered: Vec<&Game> = games.values().collect();
    ordered.sort_by(|a, b| {
        b.last_day
            .cmp(&a.last_day)
            .then_with(|| b.last_moment.cmp(&a.last_moment))
            .then_with(|| b.last_day_minutes.cmp(&a.last_day_minutes))
            .then_with(|| a.game.id.cmp(&b.game.id))
    });

    let key_of = |g: &ReportGame| game_key::link_key(g).map(|k| format!("{}|{}", k.source, k.source_game_id));
    let keys: HashMap<i32, Option<String>> = ordered.iter().map(|g| (g.game.id, key_of(g.game))).collect();
    days.sort_by(|(a, da), (b, db)| {
        db.cmp(da)
            .then_with(|| a.game_id.cmp(&b.game_id))
            .then_with(|| cmp_utf16(&a.platform, &b.platform))
    });
    sessions.sort_by(|a, b| b.2.cmp(&a.2).then_with(|| a.1.cmp(&b.1)));

    json!({
        "from": range.from.to_string(),
        "to": range.to.to_string(),
        "today": today.to_string(),
        "zone": zone.id(),
        "games": ordered.iter().map(|g| game_json(g, input)).collect::<Vec<_>>(),
        "days": days.iter().map(|(d, date)| json!({
            "date": date.to_string(),
            "key": keys[&d.game_id],
            "platform": d.platform,
            "minutes": if d.known { Some(d.minutes) } else { None },
            "approx": d.basis == "import",
        })).collect::<Vec<_>>(),
        "sessions": sessions.iter().map(|(s, id, start, end)| json!({
            "key": keys[id],
            "platform": s.platform,
            "start": start.iso(),
            "end": end.iso(),
        })).collect::<Vec<_>>(),
    })
}

fn game_json(g: &Game, input: &PlaysInput) -> Value {
    let link = game_key::link_key(g.game);
    let dates: BTreeSet<LocalDate> = g.platforms.values().flat_map(|p| p.dates.iter().copied()).collect();
    let pc_both = fmt::pc_both(g.platforms.keys().map(String::as_str));
    let known = g.platforms.values().any(|p| p.known);
    let art = input.art.get(&g.game.id);
    let image = |pick: fn(&GameArt) -> Option<&ArtRef>| {
        art.and_then(pick)
            .map(|a| a.large.clone().unwrap_or_else(|| a.src.clone()))
    };
    let prefs = input.prefs.get(&g.game.id).cloned().unwrap_or_default();
    // Continue Playing's lead image (`GameArt::wide_images`): the user's own thumbnail pick, else the landscape art
    // (SteamGridDB's horizontal grids). Its later fallbacks, the backdrops, are `backdrop`'s, so they are not repeated here.
    let landscape = art.and_then(|a| match a.thumbnail.as_str() {
        "auto" => a
            .landscape
            .as_ref()
            .filter(|r| r.width > r.height)
            .map(|r| r.large.clone().unwrap_or_else(|| r.src.clone())),
        // the user chose the backdrop for Continue Playing: that is `backdrop`
        "backdrop" => None,
        pick => Some(pick.to_string()),
    });
    json!({
        "key": link.as_ref().map(|k| format!("{}|{}", k.source, k.source_game_id)),
        "game": link.as_ref().map(|k| json!({"source": k.source, "source_game_id": k.source_game_id})),
        "url": game_key::game_href(g.game),
        "name": g.game.name,
        "minutes": known.then(|| g.platforms.values().filter(|p| p.known).map(|p| p.minutes).sum::<i64>()),
        "days": dates.len(),
        "first_day": dates.first().map(ToString::to_string),
        "last_day": g.last_day.to_string(),
        "last_played": g.last_moment.map(|m| m.iso()),
        "platforms": g.platforms.iter().map(|(id, p)| json!({
            "id": id,
            "label": fmt::platform(id, pc_both),
            "minutes": p.known.then_some(p.minutes),
            "days": p.dates.len(),
        })).collect::<Vec<_>>(),
        "art": {
            "poster": image(|a| a.poster.as_ref()),
            "backdrop": image(|a| a.backdrop.as_ref().or(a.landscape.as_ref())),
            "logo": image(|a| a.logo.as_ref()),
            "icon": image(|a| a.icon.as_ref()),
            "landscape": landscape,
        },
        "rating": (prefs.rating > 0).then_some(prefs.rating),
        "favourite": prefs.favourite,
        "bookmark": prefs.bookmark,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::report::report_data::ReportKey;

    fn d(s: &str) -> LocalDate {
        LocalDate::parse(s).unwrap()
    }

    fn day(game_id: i32, platform: &str, date: &str, minutes: i32) -> ReportDay {
        ReportDay {
            game_id,
            platform: platform.into(),
            date: date.into(),
            minutes,
            known: true,
            basis: "delta".into(),
        }
    }

    fn game(id: i32, name: &str, source: &str, sgid: &str) -> ReportGame {
        ReportGame::new(id, name, vec![ReportKey::new(source, sgid, "exact")])
    }

    #[test]
    fn ranges_default_to_today_and_are_checked() {
        let today = d("2026-12-26");
        let r = |f: Option<&str>, t: Option<&str>| Range::parse(f, t, today);
        assert_eq!(r(None, None), Ok(Range { from: today, to: today }));
        assert_eq!(
            r(Some("2026-12-01"), None),
            Ok(Range {
                from: d("2026-12-01"),
                to: today
            })
        );
        assert_eq!(
            r(None, Some("2026-01-05")),
            Ok(Range {
                from: d("2026-01-05"),
                to: d("2026-01-05")
            })
        );
        assert!(r(Some("2025-12-26"), None).is_ok(), "366 days");
        assert_eq!(r(Some("2025-12-25"), None), Err("range over 366 days"));
        assert_eq!(r(Some("2026-12-27"), None), Err("from is after to"));
        for bad in [
            "",
            "2026-13-01",
            "2026-02-30",
            "2026-1-01",
            "26-12-01",
            "2026-12-01T00:00:00Z",
        ] {
            assert_eq!(r(Some(bad), None), Err("bad from"), "{bad}");
            assert_eq!(r(None, Some(bad)), Err("bad to"), "{bad}");
        }
    }

    #[test]
    fn games_come_last_played_first_with_their_days_platforms_and_prefs() {
        let zone = Zone::london();
        let prefs = GamePrefs {
            rating: 4,
            favourite: true,
            ..GamePrefs::default()
        };
        let art = GameArt {
            poster: Some(ArtRef::new(
                "https://img.test/p.jpg",
                600,
                900,
                Some("https://img.test/p-l.jpg".into()),
            )),
            landscape: Some(ArtRef::new("https://img.test/l.jpg", 920, 430, None)),
            ..GameArt::default()
        };
        let input = PlaysInput {
            games: vec![
                game(1, "Early Riser", "steam", "10"),
                game(2, "Night Owl", "psn", "CUSA1"),
                game(3, "Not Played", "xbox", "9"),
                game(4, "Old Times", "import:3ds", "3ds:1"),
            ],
            days: vec![
                day(1, "deck", "2026-12-20", 30),
                day(1, "steam", "2026-12-20", 15),
                day(2, "ps5", "2026-12-19", 120),
                day(2, "ps5", "2026-12-20", 45),
                // Outside the range, and a game with no row (hidden or merged away).
                day(3, "xbox", "2026-12-10", 60),
                day(9, "xbox", "2026-12-20", 60),
                ReportDay {
                    known: false,
                    basis: "import".into(),
                    ..day(4, "nintendo3ds", "2026-12-18", 0)
                },
            ],
            sessions: vec![ReportSession {
                game_id: Some(1),
                platform: "deck".into(),
                start: "2026-12-20T08:00:00Z".into(),
                end: Some("2026-12-20T08:30:00Z".into()),
                basis: "exact".into(),
            }],
            // Seen late on the 20th: played after the Deck session.
            seen_at: HashMap::from([((2, "ps5".to_string()), Instant::parse("2026-12-20T23:10:00Z").unwrap())]),
            art: BTreeMap::from([(2, art)]),
            prefs: BTreeMap::from([(2, prefs)]),
        };
        let range = Range::parse(Some("2026-12-15"), Some("2026-12-21"), d("2026-12-26")).unwrap();
        let out = json(range, d("2026-12-26"), &zone, &input);
        let names: Vec<&str> = out["games"]
            .as_array()
            .unwrap()
            .iter()
            .map(|g| g["name"].as_str().unwrap())
            .collect();
        assert_eq!(names, ["Night Owl", "Early Riser", "Old Times"]);
        assert_eq!(
            out["games"][0],
            json!({
                "key": "psn|CUSA1", "game": {"source": "psn", "source_game_id": "CUSA1"}, "url": "/game/psn%7CCUSA1",
                "name": "Night Owl", "minutes": 165, "days": 2, "first_day": "2026-12-19", "last_day": "2026-12-20",
                "last_played": "2026-12-20T23:10:00Z",
                "platforms": [{"id": "ps5", "label": "PS5", "minutes": 165, "days": 2}],
                "art": {"poster": "https://img.test/p-l.jpg", "backdrop": "https://img.test/l.jpg", "logo": null, "icon": null, "landscape": "https://img.test/l.jpg"},
                "rating": 4, "favourite": true, "bookmark": false,
            })
        );
        let early = &out["games"][1];
        assert_eq!(early["last_played"], "2026-12-20T08:30:00Z");
        assert_eq!(early["minutes"], 45);
        assert_eq!(early["rating"], Value::Null);
        assert_eq!(
            early["platforms"],
            json!([
                {"id": "deck", "label": "Steam Deck", "minutes": 30, "days": 1},
                {"id": "steam", "label": "PC", "minutes": 15, "days": 1},
            ])
        );
        let old = &out["games"][2];
        assert_eq!(
            (old["minutes"].clone(), old["last_played"].clone()),
            (Value::Null, Value::Null)
        );
        assert_eq!(
            out["days"][4],
            json!({"date": "2026-12-18", "key": "import:3ds|3ds:1", "platform": "nintendo3ds", "minutes": null, "approx": true})
        );
        assert_eq!(out["days"].as_array().unwrap().len(), 5);
        assert_eq!(out["days"][0]["date"], "2026-12-20");
        assert_eq!(
            out["sessions"],
            json!([{"key": "steam|10", "platform": "deck", "start": "2026-12-20T08:00:00Z", "end": "2026-12-20T08:30:00Z"}])
        );
        assert_eq!(
            (&out["from"], &out["to"], &out["today"], &out["zone"]),
            (
                &json!("2026-12-15"),
                &json!("2026-12-21"),
                &json!("2026-12-26"),
                &json!("Europe/London")
            )
        );
    }

    #[test]
    fn a_session_counts_on_its_local_day_and_ties_go_to_minutes() {
        let zone = Zone::london();
        let input = PlaysInput {
            games: vec![game(1, "A", "mac", "a"), game(2, "B", "mac", "b")],
            days: vec![day(1, "mac", "2026-07-01", 10), day(2, "mac", "2026-07-01", 20)],
            // 23:30 UTC on 30 June is 00:30 on 1 July in London (BST): inside the range.
            sessions: vec![ReportSession {
                game_id: Some(1),
                platform: "mac".into(),
                start: "2026-06-30T23:30:00Z".into(),
                end: Some("2026-06-30T23:40:00Z".into()),
                basis: "exact".into(),
            }],
            ..PlaysInput::default()
        };
        let range = Range::parse(Some("2026-07-01"), Some("2026-07-01"), d("2026-07-02")).unwrap();
        let out = json(range, d("2026-07-02"), &zone, &input);
        assert_eq!(out["sessions"].as_array().unwrap().len(), 1);
        // A has a moment of play and B has none: A goes first despite fewer minutes.
        assert_eq!(out["games"][0]["name"], "A");
        let no_sessions = PlaysInput {
            sessions: vec![],
            ..input
        };
        let out = json(range, d("2026-07-02"), &zone, &no_sessions);
        assert_eq!(out["games"][0]["name"], "B");
    }

    #[test]
    fn landscape_art_is_continue_playings_lead_image() {
        let zone = Zone::london();
        let landscape = |thumbnail: &str, landscape: Option<ArtRef>| {
            let input = PlaysInput {
                games: vec![game(1, "A", "steam", "1")],
                days: vec![day(1, "steam", "2026-12-20", 30)],
                sessions: vec![],
                seen_at: HashMap::new(),
                art: BTreeMap::from([(
                    1,
                    GameArt {
                        backdrop: Some(ArtRef::new("https://img.test/hero.jpg", 1920, 620, None)),
                        landscape,
                        thumbnail: thumbnail.into(),
                        ..GameArt::default()
                    },
                )]),
                prefs: BTreeMap::new(),
            };
            let range = Range::parse(Some("2026-12-20"), Some("2026-12-20"), d("2026-12-26")).unwrap();
            json(range, d("2026-12-26"), &zone, &input)["games"][0]["art"]["landscape"].clone()
        };
        let grid = || {
            Some(ArtRef::new(
                "https://img.test/t.jpg",
                460,
                215,
                Some("https://img.test/g.png".into()),
            ))
        };
        // the large size, as for the other roles
        assert_eq!(landscape("auto", grid()), "https://img.test/g.png");
        // the user's pick for Continue Playing comes first
        assert_eq!(
            landscape("https://img.test/pick.jpg", grid()),
            "https://img.test/pick.jpg"
        );
        // never the hero: none chosen, or the backdrop chosen, gives null (the backdrop is in `backdrop`)
        assert_eq!(landscape("auto", None), Value::Null);
        assert_eq!(landscape("backdrop", grid()), Value::Null);
        // a "landscape" image that is not wider than tall is not one
        assert_eq!(
            landscape("auto", Some(ArtRef::new("https://img.test/sq.jpg", 300, 300, None))),
            Value::Null
        );
    }
}
