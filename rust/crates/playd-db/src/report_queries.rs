//! `db/ReportQueries.kt` (WP16 R3): the report's reads, SQL in and `playd_core::report` data out, plus the view reads
//! of `Db.kt` the report needs (`prefsByKey`, `droppedKeys`, `playedGames`, `wantedGames`, `artRows`, `igdbMatches`,
//! `savedArtAll`) and `PhoneIconRows.packages`. Reads only.
//!
//! Game detail reads live in `game`. Replay, TV status and saved artwork reads live in `replay`.
//!
//! Kotlin reads the local zone from `LocalZone.current`; here it is a parameter. Maps the pages walk keep the Kotlin
//! order: `LinkedHashMap`s become ordered vectors, and the dense game-id `HashMap`s become `BTreeMap`s (see
//! `report_data`'s note).

mod plays;
mod replay;
pub use plays::load_plays;
pub use replay::{load_replay, load_status, saved_art};

use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};

use playd_core::ach::dlc;
use playd_core::ach::row::AchRow;
use playd_core::ach::story_override;
use playd_core::ach::story_results::{StoryResult, StoryState};
use playd_core::art::image_choice::ImageChoices;
use playd_core::art::{ArtOrigin, ArtRole, ArtShape, ArtStatus};
use playd_core::derive::{self, session_sql};
use playd_core::goals::{self, GoalSheet};
use playd_core::igdb::meta as igdb_meta;
use playd_core::json::{JsonObject, OrgJson, Value};
use playd_core::model::{GameKey, Observation};
use playd_core::prefs::{self, GamePrefs, StoredPref};
use playd_core::report::art_view::{ArtRef, ArtRow, GameArt, SgdbMatchInfo, apply_choices, art_pick, igdb_cover};
use playd_core::report::continue_playing;
use playd_core::report::heatmap::{self, HourRow, WINDOW_DAYS};
use playd_core::report::html::MergeChoice;
use playd_core::report::igdb_view::IgdbMatchInfo;
use playd_core::report::played_choice::{self, PlayedChoice};
use playd_core::report::rating_prompt::start_of_day;
use playd_core::report::report_data::{
    HeatPlay, HeatUnk, HiddenGame, KeyRef, ReportCandidate, ReportData, ReportDay, ReportFact, ReportGame, ReportItem,
    ReportKey, ReportSession, ReportSource, ReportTotal, StoryBrief, fmt, weeks,
};
use playd_core::report::want_to_play::{self, WantToPlay};
use playd_core::sources::xbox::XboxEdition;
use playd_core::text::{cmp_utf16, lowercase};
use playd_core::zone::{Instant, LocalDate, Zone};
use rusqlite::Connection;

use crate::story::DbStoryStore;
use crate::{Result, Row, art, query};

fn text(r: &Row, i: usize) -> String {
    r.string(i).unwrap_or_default()
}

fn opt_int(r: &Row, i: usize) -> Option<i32> {
    (!r.is_null(i)).then(|| r.int(i))
}

fn opt_long(r: &Row, i: usize) -> Option<i64> {
    (!r.is_null(i)).then(|| r.long(i))
}

fn object(text: Option<String>) -> Option<JsonObject> {
    match serde_json::from_str::<Value>(&text?) {
        Ok(Value::Object(o)) => Some(o),
        _ => None,
    }
}

/// Everything the report page shows (`ReportQueries.load`). `expected` sources are listed as "not run yet" until they
/// have a run; `zone` is the local zone of the dates.
pub fn load(conn: &Connection, now: Instant, zone: &Zone, expected: &[&str]) -> Result<ReportData> {
    let today = weeks::today(now, zone);
    let since = weeks::monday(today).plus_days(-7).to_string();
    let games = load_games(conn)?;
    let days = load_days(conn, &since)?;
    let heat = load_heat(conn, today)?;
    let prefs_by_key = prefs_by_key(conn)?;
    let game_prefs: BTreeMap<i32, GamePrefs> = games
        .iter()
        .filter_map(|game| {
            let decisions: Vec<StoredPref> = game
                .keys
                .iter()
                .flat_map(|k| prefs_by_key.get(&k.key_ref()).cloned().unwrap_or_default())
                .collect();
            (!decisions.is_empty()).then(|| (game.id, prefs::current(&decisions)))
        })
        .collect();
    let picks = image_choices(conn)?;
    let wanted = wanted_games(conn)?;
    let played: Vec<PlayedChoice> = played_games(conn)?.into_iter().map(|(_, p)| p).collect();
    let played_sgdb = saved_art_all(
        conn,
        &played.iter().map(|p| p.artwork_entry().page_key()).collect::<Vec<_>>(),
    )?;
    let store = DbStoryStore::new(conn);
    let recent_since = start_of_day(today.plus_days(-1), zone).to_string();
    let played_completions = if played.is_empty() {
        HashMap::new()
    } else {
        store
            .played_completions()?
            .into_iter()
            .map(|(k, r)| (k, StoryBrief::new(r.state, r.finished_at, true)))
            .collect()
    };
    Ok(ReportData {
        now,
        days,
        sessions: load_sessions(conn, &since)?,
        totals: load_totals(conn, None)?,
        sources: load_sources(conn, expected)?,
        items: load_items(conn)?,
        art: load_art(conn, None, &picks)?,
        ach: with_goals(load_ach(conn, None)?, load_goals(conn, None)?),
        daily: Some(heat.daily),
        tracked_since: load_tracked_since(conn, zone)?,
        imported_daily: heat.imported,
        igdb: art::igdb_briefs(conn)?.into_iter().collect(),
        day_games: Some(heat.games),
        unknown_days: load_unknown_days(conn, today, zone)?,
        story: load_story(conn)?,
        reported_last: load_reported_last(conn, zone)?,
        hidden_games: hidden_games(conn)?,
        seen_at: load_seen_at(conn, &since)?,
        saved_posters: saved_posters(conn, &picks)?,
        dropped_keys: dropped_keys(conn)?,
        game_prefs,
        want_releases: want_releases(conn, &wanted)?,
        wanted_games: wanted,
        played_igdb: art::played_briefs(conn, &played.iter().map(|p| p.igdb_id).collect::<Vec<_>>())?,
        page_sgdb_linked: page_sgdb_linked(conn)?,
        played_art: played
            .iter()
            .filter_map(|p| {
                let art = played_sgdb.get(&p.artwork_entry().page_key())?;
                Some((p.page_key(), apply_choices(&picks, art.clone())))
            })
            .collect(),
        older_play_dates: heat.older,
        recent_manual_finishes: store.recent_manual_finishes(&recent_since)?,
        played_prefs: played
            .iter()
            .map(|p| {
                (
                    p.page_key(),
                    prefs::current(prefs_by_key.get(&p.page_key()).map_or(&[][..], Vec::as_slice)),
                )
            })
            .collect(),
        played_completions,
        played_games: played,
        games,
    })
}

/// `hiddenGames`: one restore entry per winning hide decision (its keys in the order they were hidden), by name.
pub fn hidden_games(conn: &Connection) -> Result<Vec<HiddenGame>> {
    let mut groups: Vec<(Observation, Vec<KeyRef>)> = Vec::new();
    for (key, decision) in derive::hidden_games_in_order(&derive_visibility(conn)?) {
        match groups.iter_mut().find(|(d, _)| *d == decision) {
            Some((_, keys)) => keys.push(key),
            None => groups.push((decision, vec![key])),
        }
    }
    let mut out: Vec<HiddenGame> = groups
        .into_iter()
        .map(|(decision, keys)| HiddenGame {
            name: decision.title.clone().unwrap_or_else(|| keys[0].source_game_id.clone()),
            keys,
        })
        .collect();
    out.sort_by(|a, b| cmp_utf16(&lowercase(&a.name), &lowercase(&b.name)));
    Ok(out)
}

fn derive_visibility(conn: &Connection) -> Result<Vec<Observation>> {
    crate::derive::visibility_decisions(conn)
}

/// `loadSeenAt`: when each game's day-only play was last seen per platform since `since`.
fn load_seen_at(conn: &Connection, since: &str) -> Result<HashMap<(i32, String), Instant>> {
    let mut out: HashMap<(i32, String), Instant> = HashMap::new();
    for r in query(
        conn,
        "SELECT g.game_id, o.platform, MAX(o.observed_at) FROM observations o JOIN game_aliases g ON g.source = o.source AND g.source_game_id = o.source_game_id \
         WHERE o.kind IN ('daily', 'total') AND o.source NOT LIKE 'import:%' AND o.platform IS NOT NULL AND o.observed_at >= ? GROUP BY g.game_id, o.platform",
        &[since],
    )? {
        let Some(at) = r.string(2).as_deref().and_then(Instant::parse) else {
            continue;
        };
        let e = out.entry((r.int(0), text(&r, 1))).or_insert(at);
        if at > *e {
            *e = at;
        }
    }
    Ok(out)
}

/// `loadReportedLast`: the latest reported last-played day per game, from each alias's newest total per platform.
fn load_reported_last(conn: &Connection, zone: &Zone) -> Result<BTreeMap<i32, LocalDate>> {
    let mut out: BTreeMap<i32, LocalDate> = BTreeMap::new();
    for r in query(
        conn,
        "SELECT g.game_id, o.payload FROM observations o JOIN game_aliases g ON g.source = o.source AND g.source_game_id = o.source_game_id \
         WHERE o.id IN (SELECT MAX(id) FROM observations WHERE kind = 'total' GROUP BY source, source_game_id, platform)",
        &[],
    )? {
        let Some(day) = ReportFact::last_played_day(&text(&r, 1), zone) else {
            continue;
        };
        let e = out.entry(r.int(0)).or_insert(day);
        if day > *e {
            *e = day;
        }
    }
    Ok(out)
}

struct Heat {
    daily: BTreeMap<LocalDate, i32>,
    imported: BTreeMap<LocalDate, i32>,
    games: BTreeMap<LocalDate, Vec<HeatPlay>>,
    older: BTreeMap<i32, LocalDate>,
}

/// `loadHeat`: the year heatmap's play data in one grouped query over the window (and the spotlight's same calendar
/// dates before it).
fn load_heat(conn: &Connection, today: LocalDate) -> Result<Heat> {
    let since = today.plus_days(-(WINDOW_DAYS - 1));
    let mut heat = Heat {
        daily: BTreeMap::new(),
        imported: BTreeMap::new(),
        games: BTreeMap::new(),
        older: BTreeMap::new(),
    };
    let day = today.to_string();
    for r in query(
        conn,
        "SELECT date, game_id, basis = 'import', SUM(minutes), MAX(minutes_known), platform FROM play_days WHERE date >= ? OR substr(date, 6) = ? GROUP BY date, game_id, platform, basis = 'import'",
        &[&since.to_string(), &day[5..]],
    )? {
        let Some(date) = r.string(0).as_deref().and_then(fmt::parse_date) else {
            continue;
        };
        if date < since {
            let e = heat.older.entry(r.int(1)).or_insert(date);
            if date > *e {
                *e = date;
            }
            continue;
        }
        let imported = r.int(2) == 1;
        let m = r.int(3);
        *(if imported { &mut heat.imported } else { &mut heat.daily })
            .entry(date)
            .or_insert(0) += m;
        heat.games.entry(date).or_default().push(HeatPlay {
            game_id: r.int(1),
            minutes: m,
            known: r.int(4) == 1,
            imported,
            platform: text(&r, 5),
        });
    }
    Ok(heat)
}

/// `loadUnknownDays`: evidence of play without time per game and local day (earned achievements, reported last-played
/// times), from two aggregate queries by game and UTC hour.
fn load_unknown_days(conn: &Connection, today: LocalDate, zone: &Zone) -> Result<BTreeMap<LocalDate, Vec<HeatUnk>>> {
    let since = today.plus_days(-WINDOW_DAYS).to_string();
    let ach: Vec<HourRow> = query(
        conn,
        "SELECT g.game_id, substr(a.earned_at, 1, 13), COUNT(*) FROM ach_items a JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id \
         WHERE a.earned = 1 AND a.earned_at >= ? AND a.source IN ('steam', 'psn', 'xbox', 'android') GROUP BY g.game_id, substr(a.earned_at, 1, 13)",
        &[&since],
    )?
    .iter()
    .map(|r| HourRow {
        game_id: r.int(0),
        hour: text(r, 1),
        count: r.int(2),
    })
    .collect();
    let last = last_hours(conn, &since, None)?;
    Ok(heatmap::unknown_days(&ach, &last, zone))
}

fn last_hours(conn: &Connection, since: &str, until: Option<&str>) -> Result<Vec<HourRow>> {
    let tag = "\"last_played\":\"";
    let mut sql = format!(
        "SELECT g.game_id, substr(o.payload, instr(o.payload, ?) + {}, 13) AS h FROM observations o JOIN game_aliases g ON g.source = o.source AND g.source_game_id = o.source_game_id \
         WHERE o.kind = 'total' AND o.source IN ('steam', 'psn', 'xbox', 'android') AND instr(o.payload, ?) > 0 GROUP BY g.game_id, h HAVING h >= ?",
        tag.len()
    );
    let mut args = vec![tag, tag, since];
    if let Some(end) = until {
        sql.push_str(" AND h < ?");
        args.push(end);
    }
    let last: Vec<HourRow> = query(conn, &sql, &args)?
        .iter()
        .map(|r| HourRow {
            game_id: r.int(0),
            hour: text(r, 1),
            count: 1,
        })
        .collect();
    Ok(last)
}

/// `loadStory`: the stored story answer of every game; only collections and DLC need their members here.
fn load_story(conn: &Connection) -> Result<BTreeMap<i32, StoryBrief>> {
    let mut out = BTreeMap::new();
    for r in query(
        conn,
        "SELECT game_id, state, finished_at, manual, CASE WHEN instr(members, '\"campaign\"') > 0 OR instr(members, '\"dlc\"') > 0 THEN members END FROM story_result",
        &[],
    )? {
        let Some(state) = StoryState::parse(&text(&r, 1)) else {
            continue;
        };
        let members = r.string(4);
        let campaigns = match &members {
            None => Vec::new(),
            Some(m) => StoryResult::parse_members(Some(m))
                .1
                .into_iter()
                .filter(|m| m.campaign.is_some())
                .collect(),
        };
        out.insert(
            r.int(0),
            StoryBrief {
                state,
                finished_at: r.string(2),
                manual: r.int(3) == 1,
                campaigns,
                dlc: dlc::decode(members.as_deref()),
            },
        );
    }
    Ok(out)
}

/// `loadTrackedSince`: the local date of the first run of any source; `None` when nothing has run.
fn load_tracked_since(conn: &Connection, zone: &Zone) -> Result<Option<String>> {
    let rows = query(conn, "SELECT MIN(started_at) FROM runs", &[])?;
    Ok(rows
        .first()
        .and_then(|r| r.string(0))
        .and_then(|s| Instant::parse(&s))
        .map(|i| i.date(zone).to_string()))
}

/// `imageChoices`: every stored image choice, in observation order.
pub fn image_choices(conn: &Connection) -> Result<ImageChoices> {
    let mut picks = ImageChoices::default();
    for r in query(
        conn,
        "SELECT payload FROM observations WHERE kind = 'art' ORDER BY observed_at, id",
        &[],
    )? {
        if let Some(payload) = object(r.string(0)) {
            picks.add(&payload);
        }
    }
    Ok(picks)
}

/// `wantReleases`: the first release date of each wanted game's IGDB id; details that are `{}` or don't parse are left out.
fn want_releases(conn: &Connection, wanted: &[WantToPlay]) -> Result<HashMap<i64, Option<i64>>> {
    let mut ids: Vec<i64> = Vec::new();
    for id in wanted.iter().filter_map(|w| w.igdb_id) {
        if !ids.contains(&id) {
            ids.push(id);
        }
    }
    let mut out = HashMap::new();
    for chunk in ids.chunks(500) {
        let args: Vec<String> = chunk.iter().map(i64::to_string).collect();
        let args: Vec<&str> = args.iter().map(String::as_str).collect();
        let sql = format!(
            "SELECT id, json FROM igdb_meta WHERE id IN ({})",
            vec!["?"; chunk.len()].join(",")
        );
        for r in query(conn, &sql, &args)? {
            if let Some(info) = igdb_meta::parse(r.string(1).as_deref()) {
                out.insert(r.long(0), info.released);
            }
        }
    }
    Ok(out)
}

/// `pageSgdbLinked`: Start Playing and played-game keys linked to SteamGridDB (a match in use, or platform art chosen).
fn page_sgdb_linked(conn: &Connection) -> Result<HashSet<KeyRef>> {
    Ok(query(
        conn,
        "SELECT source_game_id FROM sgdb_game WHERE source = ? AND (status = 'cleared' OR (status = 'ok' AND sgdb_id IS NOT NULL))",
        &[want_to_play::PAGE_SOURCE],
    )?
    .iter()
    .map(|r| GameKey::new(want_to_play::PAGE_SOURCE, text(r, 0)))
    .collect())
}

fn saved_posters(conn: &Connection, picks: &ImageChoices) -> Result<HashMap<KeyRef, ArtRef>> {
    let mut out = HashMap::new();
    for r in query(
        conn,
        "SELECT source_game_id, sgdb_id FROM sgdb_game WHERE source = ? AND status = 'ok'",
        &[want_to_play::PAGE_SOURCE],
    )? {
        let key = GameKey::new(want_to_play::PAGE_SOURCE, text(&r, 0));
        if let Some(p) = picks.poster(&key, r.long(1)) {
            let p = p.clone();
            out.insert(key, p);
        }
    }
    Ok(out)
}

/// `loadArt`: the artwork of every game (or of `game_id` only), chosen per game from all its keys, with the user's
/// image choices over it; games with nothing are left out.
pub fn load_art(conn: &Connection, game_id: Option<i32>, picks: &ImageChoices) -> Result<BTreeMap<i32, GameArt>> {
    let (rows, matches) = art_rows(conn, game_id)?;
    let igdb = igdb_matches(conn, game_id)?;
    let icons = phone_icon_packages(conn, game_id)?;
    let ids: std::collections::BTreeSet<i32> = rows
        .keys()
        .chain(matches.keys())
        .chain(igdb.keys())
        .chain(icons.keys())
        .copied()
        .collect();
    let empty = GameArt::default();
    let mut out = BTreeMap::new();
    for id in ids {
        let art = art_pick::choose(
            rows.get(&id).map_or(&[][..], Vec::as_slice),
            matches.get(&id).map_or(&[][..], Vec::as_slice),
            igdb.get(&id).map_or(&[][..], Vec::as_slice),
        )
        .with_phone_icon(icons.get(&id).map(String::as_str));
        let art = apply_choices(picks, art);
        if art != empty {
            out.insert(id, art);
        }
    }
    Ok(out)
}

/// `loadGoals`: each game's goal sheet, from every stored goal decision grouped by the game its key belongs to now.
pub fn load_goals(conn: &Connection, game_id: Option<i32>) -> Result<BTreeMap<i32, GoalSheet>> {
    let all = art::goal_decisions(conn)?;
    let mut out = BTreeMap::new();
    if all.is_empty() {
        return Ok(out);
    }
    let mut owner: HashMap<GameKey, Option<i32>> = HashMap::new();
    let mut groups: BTreeMap<i32, Vec<goals::StoredGoal>> = BTreeMap::new();
    for d in all {
        let k = d.decision.game().clone();
        let id = match owner.get(&k) {
            Some(id) => *id,
            None => {
                let id = query(
                    conn,
                    "SELECT game_id FROM game_aliases WHERE source = ? AND source_game_id = ?",
                    &[&k.source, &k.source_game_id],
                )?
                .first()
                .map(|r| r.int(0));
                owner.insert(k, id);
                id
            }
        };
        let Some(id) = id else { continue };
        if game_id.is_some_and(|g| g != id) {
            continue;
        }
        groups.entry(id).or_default().push(d);
    }
    for (id, ds) in groups {
        if let Some(s) = goals::sheet(&ds) {
            out.insert(id, s);
        }
    }
    Ok(out)
}

/// `loadPrefs`: the rating, favourite and bookmark of the game that has `keys` now.
pub fn load_prefs(conn: &Connection, keys: &[KeyRef]) -> Result<GamePrefs> {
    let prefs = prefs_by_key(conn)?;
    let all: Vec<StoredPref> = keys
        .iter()
        .flat_map(|k| prefs.get(k).cloned().unwrap_or_default())
        .collect();
    Ok(prefs::current(&all))
}

/// `withGoals`: the achievement rows with each goal sheet added as one more list (source `goals`).
pub fn with_goals(
    mut ach: BTreeMap<i32, Vec<AchRow>>,
    goal_sheets: BTreeMap<i32, GoalSheet>,
) -> BTreeMap<i32, Vec<AchRow>> {
    for (id, s) in goal_sheets {
        let g = goals::ach_row(&s, &GameKey::new("game", id.to_string()));
        let mut row = AchRow::new(g.source, &g.source_game_id, g.earned as i32, Some(g.total as i32));
        row.last_unlock = g.last_unlock;
        ach.entry(id).or_default().push(row);
    }
    ach
}

/// `loadAch`: the achievement rows (status ok) of every game, or of `game_id` only, through `game_aliases`.
pub fn load_ach(conn: &Connection, game_id: Option<i32>) -> Result<BTreeMap<i32, Vec<AchRow>>> {
    let filter = game_id.map_or(String::new(), |id| format!(" AND g.game_id = {id}"));
    let sql = format!(
        "SELECT g.game_id, a.source, a.source_game_id, a.earned, a.total, a.points_earned, a.points_total, \
         CASE WHEN a.source = 'psn' AND a.earned < a.total THEN (\
         SELECT COUNT(*) = a.total AND SUM(i.earned) = a.earned AND COUNT(i.grp) BETWEEN 1 AND COUNT(*) - 1 \
         AND MIN(CASE WHEN i.grp IS NULL THEN i.earned ELSE 1 END) = 1 \
         FROM ach_items i WHERE i.source = a.source AND i.source_game_id = a.source_game_id) END, \
         a.last_unlock, a.detail_json, a.fetched_at, \
         d.first_unlock, d.last_unlock, d.unlock_days \
         FROM achievements a JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id \
         LEFT JOIN ach_dates d ON d.source = a.source AND d.source_game_id = a.source_game_id AND d.status = 'ok' WHERE a.status = 'ok'{filter} ORDER BY a.source, a.source_game_id"
    );
    let mut out: BTreeMap<i32, Vec<AchRow>> = BTreeMap::new();
    for r in query(conn, &sql, &[])? {
        let mut detail = object(r.string(9));
        if r.int(7) == 1
            && let Some(d) = detail.as_mut()
        {
            d.insert("base_done".into(), Value::from(1));
        }
        let mut row = AchRow::new(&text(&r, 1), &text(&r, 2), r.int(3), opt_int(&r, 4));
        row.points_earned = opt_int(&r, 5);
        row.points_total = opt_int(&r, 6);
        row.last_unlock = r.string(8).or_else(|| r.string(12));
        row.detail = detail;
        row.fetched_at = text(&r, 10);
        row.first_unlock = r.string(11);
        row.unlock_days = opt_int(&r, 13);
        out.entry(r.int(0)).or_default().push(row);
    }
    Ok(out)
}

/// `xboxEditions`: each game's Xbox editions, from the Xbox alias's own match (not another edition merged into it).
fn xbox_editions(conn: &Connection, game_id: Option<i32>) -> Result<HashMap<i32, Vec<XboxEdition>>> {
    let hints = query(conn, "SELECT state FROM source_state WHERE source = 'xbox'", &[])?
        .first()
        .and_then(|r| object(r.string(0)))
        .and_then(|o| o.opt_object("editions").cloned());
    let filter = game_id.map_or(String::new(), |id| format!(" AND a.game_id = {id}"));
    let sql = format!(
        "SELECT a.game_id, a.source_game_id, o.title, m.json FROM game_aliases a \
         JOIN observations o ON o.source = a.source AND o.source_game_id = a.source_game_id \
         AND o.id IN (SELECT MAX(id) FROM observations WHERE source = 'xbox' AND platform = 'xbox' AND kind = 'total' GROUP BY source_game_id) \
         LEFT JOIN igdb_game i ON i.source = a.source AND i.source_game_id = a.source_game_id AND i.status = 'ok' \
         LEFT JOIN igdb_meta m ON m.id = i.igdb_id WHERE a.source = 'xbox'{filter}"
    );
    let mut out: HashMap<i32, Vec<XboxEdition>> = HashMap::new();
    for r in query(conn, &sql, &[])? {
        let json = r.string(3);
        let edition = XboxEdition::resolve(r.string(2).as_deref(), &text(&r, 1), hints.as_ref(), || {
            igdb_meta::parse(json.as_deref())
                .map(|i| i.releases.iter().map(|(p, _)| *p).collect())
                .unwrap_or_default()
        });
        if let Some(e) = edition {
            let list = out.entry(r.int(0)).or_default();
            if !list.contains(&e) {
                list.push(e);
            }
        }
    }
    Ok(out)
}

/// `loadGames(db, null)`: every game, by id, with its keys, hand-perfect mark and Xbox editions.
fn load_games(conn: &Connection) -> Result<Vec<ReportGame>> {
    let names: Vec<(i32, String)> = query(conn, "SELECT id, name FROM games ORDER BY id", &[])?
        .iter()
        .map(|r| (r.int(0), text(r, 1)))
        .collect();
    let mut keys: HashMap<i32, Vec<ReportKey>> = HashMap::new();
    for r in query(
        conn,
        "SELECT game_id, source, source_game_id, how FROM game_aliases ORDER BY game_id, source, source_game_id",
        &[],
    )? {
        keys.entry(r.int(0))
            .or_default()
            .push(ReportKey::new(&text(&r, 1), &text(&r, 2), &text(&r, 3)));
    }
    let trophies = DbStoryStore::new(conn).trophies()?;
    let mut editions = xbox_editions(conn, None)?;
    Ok(names
        .into_iter()
        .map(|(id, name)| {
            let aliases = keys.remove(&id).unwrap_or_default();
            let refs: Vec<GameKey> = aliases.iter().map(ReportKey::key_ref).collect();
            let mut g = ReportGame::new(id, &name, aliases);
            g.manual_perfect = !trophies.is_empty() && story_override::manual_perfect(&trophies, &refs);
            g.xbox_editions = editions.remove(&id).unwrap_or_default();
            g
        })
        .collect())
}

/// `loadDays`: tracked play days since `since` (no order: SQLite's table order).
fn load_days(conn: &Connection, since: &str) -> Result<Vec<ReportDay>> {
    Ok(query(
        conn,
        "SELECT game_id, platform, date, minutes, minutes_known FROM play_days WHERE date >= ? AND basis <> 'import'",
        &[since],
    )?
    .iter()
    .map(|r| ReportDay {
        game_id: r.int(0),
        platform: text(r, 1),
        date: text(r, 2),
        minutes: r.int(3),
        known: r.int(4) == 1,
        basis: String::new(),
    })
    .collect())
}

fn load_sessions(conn: &Connection, since: &str) -> Result<Vec<ReportSession>> {
    Ok(query(conn, session_sql::REPORT_SELECT, &[since])?
        .iter()
        .map(|r| ReportSession {
            game_id: opt_int(r, 0),
            platform: text(r, 1),
            start: text(r, 2),
            end: r.string(3),
            basis: text(r, 4),
        })
        .collect())
}

#[derive(Default)]
struct Acc {
    life: Option<i32>,
    at_least: bool,
    first: Option<String>,
    tracked: i32,
    since: Option<String>,
    last: Option<String>,
    days: i32,
    known: bool,
}

/// `loadTotals`: lifetime and tracked totals per game and platform, lifetime rows first (a `LinkedHashMap`).
fn load_totals(conn: &Connection, game_id: Option<i32>) -> Result<Vec<ReportTotal>> {
    let filter = game_id.map_or(String::new(), |id| format!(" WHERE game_id = {id}"));
    let tracked_filter = if game_id.is_none() {
        " WHERE basis <> 'import'".to_string()
    } else {
        format!("{filter} AND basis <> 'import'")
    };
    let mut order: Vec<(i32, String)> = Vec::new();
    let mut m: HashMap<(i32, String), Acc> = HashMap::new();
    for r in query(
        conn,
        &format!("SELECT game_id, platform, minutes, first_played, at_least FROM lifetime_totals{filter}"),
        &[],
    )? {
        let key = (r.int(0), text(&r, 1));
        if !m.contains_key(&key) {
            order.push(key.clone());
        }
        let a = m.entry(key).or_default();
        a.life = opt_int(&r, 2);
        a.first = r.string(3);
        a.at_least = r.int(4) == 1;
    }
    let tracked = query(
        conn,
        &format!(
            "SELECT game_id, platform, SUM(minutes), MIN(date), MAX(date), COUNT(*), MAX(minutes_known) FROM play_days{tracked_filter} GROUP BY game_id, platform"
        ),
        &[],
    )?;
    for r in tracked {
        let key = (r.int(0), text(&r, 1));
        if !m.contains_key(&key) {
            order.push(key.clone());
        }
        let a = m.entry(key).or_default();
        a.tracked = r.int(2);
        a.since = r.string(3);
        a.last = r.string(4);
        a.days = r.int(5);
        a.known = r.int(6) == 1;
    }
    // Imported days (the 3DS's history, Sony's data report) aren't tracked time, but they are play: the last one counts.
    let import_filter = if game_id.is_none() {
        " WHERE basis = 'import'".to_string()
    } else {
        format!("{filter} AND basis = 'import'")
    };
    for r in query(
        conn,
        &format!("SELECT game_id, platform, MAX(date) FROM play_days{import_filter} GROUP BY game_id, platform"),
        &[],
    )? {
        let key = (r.int(0), text(&r, 1));
        let Some(a) = m.get_mut(&key) else { continue };
        if let Some(d) = r.string(2)
            && a.last.as_ref().is_none_or(|l| d > *l)
        {
            a.last = Some(d);
        }
    }
    Ok(order
        .into_iter()
        .map(|k| {
            let a = m.remove(&k).expect("entry");
            ReportTotal {
                game_id: k.0,
                platform: k.1,
                lifetime_minutes: a.life,
                tracked_minutes: a.tracked,
                first_played: a.first,
                last_played: a.last,
                tracked_since: a.since,
                lifetime_at_least: a.at_least,
                tracked_days: a.days,
                tracked_known: a.known,
            }
        })
        .collect())
}

/// `loadSources`: each source's latest run and last good run, with `expected` ones that never ran, by name.
fn load_sources(conn: &Connection, expected: &[&str]) -> Result<Vec<ReportSource>> {
    let last_ok: HashMap<String, Option<String>> = query(
        conn,
        "SELECT source, MAX(started_at) FROM runs WHERE ok = 1 GROUP BY source",
        &[],
    )?
    .iter()
    .map(|r| (text(r, 0), r.string(1)))
    .collect();
    let mut out: Vec<ReportSource> = Vec::new();
    for r in query(
        conn,
        "SELECT source, started_at, ok, error, count FROM runs r WHERE rowid = \
         (SELECT rowid FROM runs WHERE source = r.source ORDER BY started_at DESC, rowid DESC LIMIT 1) ORDER BY source",
        &[],
    )? {
        let s = text(&r, 0);
        let source = ReportSource {
            last_ok: last_ok.get(&s).cloned().flatten(),
            last_run_at: r.string(1),
            last_run_ok: Some(r.int(2) == 1),
            error: r.string(3),
            last_count: opt_int(&r, 4),
            name: s.clone(),
        };
        match out.iter_mut().find(|o| o.name == s) {
            Some(o) => *o = source,
            None => out.push(source),
        }
    }
    for e in expected {
        if !out.iter().any(|o| o.name == *e) {
            out.push(ReportSource {
                name: e.to_string(),
                last_ok: None,
                last_run_at: None,
                last_run_ok: None,
                error: None,
                last_count: None,
            });
        }
    }
    out.sort_by(|a, b| cmp_utf16(&a.name, &b.name));
    Ok(out)
}

/// `loadItems`: the newest unknown-game intervals, each with the games played that day on that platform.
fn load_items(conn: &Connection) -> Result<Vec<ReportItem>> {
    let rows = query(
        conn,
        "SELECT platform, start, end FROM sessions WHERE basis = 'unknown_game' AND game_id IS NULL ORDER BY start DESC LIMIT 50",
        &[],
    )?;
    let mut out = Vec::new();
    for r in rows {
        let platform = text(&r, 0);
        let start = text(&r, 1);
        let day: String = start.chars().take(10).collect();
        let candidates = query(
            conn,
            "SELECT g.name, a.source, a.source_game_id FROM play_days p JOIN games g ON g.id = p.game_id JOIN game_aliases a ON a.game_id = g.id \
             WHERE p.platform = ? AND p.date = ? AND p.basis <> 'import' GROUP BY g.id ORDER BY g.name",
            &[&platform, &day],
        )?
        .iter()
        .map(|c| ReportCandidate {
            game_name: text(c, 0),
            key: GameKey::new(text(c, 1), text(c, 2)),
        })
        .collect();
        out.push(ReportItem {
            device: platform,
            start,
            end: r.string(2),
            candidates,
        });
    }
    Ok(out)
}

/// `isKnownKey`.
pub fn is_known_key(conn: &Connection, k: &KeyRef) -> Result<bool> {
    Ok(!query(
        conn,
        "SELECT 1 FROM game_aliases WHERE source = ? AND source_game_id = ?",
        &[&k.source, &k.source_game_id],
    )?
    .is_empty())
}

/// `gameName`.
pub fn game_name(conn: &Connection, k: &KeyRef) -> Result<Option<String>> {
    Ok(query(
        conn,
        "SELECT name FROM games JOIN game_aliases ON games.id = game_aliases.game_id WHERE source = ? AND source_game_id = ?",
        &[&k.source, &k.source_game_id],
    )?
    .first()
    .and_then(|r| r.string(0)))
}

/// `lastDecisionAt`: the latest `observed_at` among stored report decisions.
pub fn last_decision_at(conn: &Connection) -> Result<Option<String>> {
    Ok(query(
        conn,
        "SELECT MAX(observed_at) FROM observations WHERE kind IN ('alias', 'assign', 'visibility')",
        &[],
    )?
    .first()
    .and_then(|r| r.string(0)))
}

// --- Db.kt's view reads ---

/// `Db.prefsByKey`: the stored preferences grouped by key. A played page's decisions also count for the library keys
/// matched to the same IGDB id; those of a game no longer marked played are dropped.
pub fn prefs_by_key(conn: &Connection) -> Result<HashMap<KeyRef, Vec<StoredPref>>> {
    let mut groups: HashMap<KeyRef, Vec<StoredPref>> = HashMap::new();
    for p in art::pref_decisions(conn)? {
        groups.entry(p.decision.game.clone()).or_default().push(p);
    }
    if !groups.keys().any(|k| k.source == played_choice::PAGE_SOURCE) {
        return Ok(groups);
    }
    let active: HashMap<KeyRef, PlayedChoice> = played_games(conn)?
        .into_iter()
        .map(|(_, p)| (p.page_key(), p))
        .collect();
    groups.retain(|k, _| k.source != played_choice::PAGE_SOURCE || active.contains_key(k));
    let mut ids: Vec<(i64, KeyRef)> = Vec::new();
    for (key, p) in &active {
        if groups.contains_key(key) {
            match ids.iter_mut().find(|(id, _)| *id == p.igdb_id) {
                Some(e) => e.1 = key.clone(),
                None => ids.push((p.igdb_id, key.clone())),
            }
        }
    }
    if ids.is_empty() {
        return Ok(groups);
    }
    let list: Vec<String> = ids.iter().map(|(id, _)| id.to_string()).collect();
    let sql = format!(
        "SELECT source, source_game_id, igdb_id FROM igdb_game WHERE status='ok' AND igdb_id IN ({})",
        list.join(",")
    );
    for r in query(conn, &sql, &[])? {
        let key = GameKey::new(text(&r, 0), text(&r, 1));
        let Some((_, page)) = ids.iter().find(|(id, _)| *id == r.long(2)) else {
            continue;
        };
        let extra = groups.get(page).cloned().unwrap_or_default();
        groups.entry(key).or_default().extend(extra);
    }
    Ok(groups)
}

/// `Db.readKinds` of the report's decision kinds.
fn read_kinds(conn: &Connection, kinds_sql: &str) -> Result<Vec<Observation>> {
    crate::derive::read_kinds(conn, kinds_sql)
}

/// `Db.droppedKeys`: the games dropped from Continue Playing.
pub fn dropped_keys(conn: &Connection) -> Result<HashMap<KeyRef, Instant>> {
    Ok(continue_playing::dropped(&read_kinds(conn, "'drop'")?))
}

/// `Db.playedGames`: the games marked played, by IGDB id, in the order first marked.
pub fn played_games(conn: &Connection) -> Result<Vec<(i64, PlayedChoice)>> {
    Ok(played_choice::entries(&read_kinds(conn, "'played'")?))
}

/// The games a game page's "Merge with another game" offers for the game `current` belongs to: every other tracked game
/// by name with its first key (as the report lists them) and its tile art, then the games added by hand with the poster
/// their report card shows.
pub fn merge_candidates(conn: &Connection, current: &KeyRef) -> Result<Vec<MergeChoice>> {
    let own = query(
        conn,
        "SELECT game_id FROM game_aliases WHERE source=? AND source_game_id=?",
        &[&current.source, &current.source_game_id],
    )?
    .first()
    .map(|r| r.int(0));
    let picks = image_choices(conn)?;
    let art = load_art(conn, None, &picks)?;
    let mut seen = HashSet::new();
    let mut out: Vec<MergeChoice> = query(
        conn,
        "SELECT g.id, g.name, a.source, a.source_game_id FROM games g JOIN game_aliases a ON a.game_id = g.id \
         ORDER BY g.id, a.source, a.source_game_id",
        &[],
    )?
    .iter()
    .filter(|r| Some(r.int(0)) != own && seen.insert(r.int(0)))
    .map(|r| MergeChoice {
        name: text(r, 1),
        key: KeyRef::new(text(r, 2), text(r, 3)),
        art: art.get(&r.int(0)).and_then(|a| a.tile()).cloned(),
        played: false,
    })
    .collect();
    let posters = saved_posters(conn, &picks)?;
    out.extend(
        played_games(conn)?
            .into_iter()
            .map(|(_, p)| p)
            .filter(|p| p.page_key() != *current)
            .map(|p| MergeChoice {
                art: posters
                    .get(&p.artwork_entry().page_key())
                    .cloned()
                    .or_else(|| p.cover_id.as_deref().map(igdb_cover::art_ref)),
                key: p.page_key(),
                name: p.title,
                played: true,
            }),
    );
    Ok(out)
}

/// `Db.wantedGames`: the Start Playing list.
pub fn wanted_games(conn: &Connection) -> Result<Vec<WantToPlay>> {
    Ok(want_to_play::entries(&read_kinds(conn, "'want'")?))
}

/// `Db.artRows`: the stored image addresses (status ok) and SteamGridDB matches of every game, or of `game_id` only.
#[allow(clippy::type_complexity)]
pub fn art_rows(
    conn: &Connection,
    game_id: Option<i32>,
) -> Result<(HashMap<i32, Vec<ArtRow>>, HashMap<i32, Vec<SgdbMatchInfo>>)> {
    let filter = game_id.map_or(String::new(), |id| format!(" WHERE g.game_id = {id}"));
    let joined = if filter.is_empty() {
        " WHERE".to_string()
    } else {
        format!("{filter} AND")
    };
    let mut rows: HashMap<i32, Vec<ArtRow>> = HashMap::new();
    for r in query(
        conn,
        &format!(
            "SELECT g.game_id, a.source, a.source_game_id, a.role, a.origin, a.url, a.shape, a.w, a.h, a.full_url FROM art a \
             JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id{joined} a.status = 'ok' AND a.url <> ''"
        ),
        &[],
    )? {
        let Some(role) = ArtRole::parse(&text(&r, 3)) else {
            continue;
        };
        rows.entry(r.int(0)).or_default().push(ArtRow {
            source: text(&r, 1),
            source_game_id: text(&r, 2),
            role,
            origin: ArtOrigin::parse(r.string(4).as_deref()),
            url: text(&r, 5),
            shape: ArtShape::parse(r.string(6).as_deref()).unwrap_or(ArtShape::Square),
            width: opt_int(&r, 7).unwrap_or(0),
            height: opt_int(&r, 8).unwrap_or(0),
            full: r.string(9).filter(|s| !s.is_empty()),
        });
    }
    let mut matches: HashMap<i32, Vec<SgdbMatchInfo>> = HashMap::new();
    for r in query(
        conn,
        &format!(
            "SELECT g.game_id, m.source, m.source_game_id, m.status, m.sgdb_id, m.name, m.how FROM sgdb_game m \
             JOIN game_aliases g ON g.source = m.source AND g.source_game_id = m.source_game_id{filter}"
        ),
        &[],
    )? {
        matches.entry(r.int(0)).or_default().push(SgdbMatchInfo {
            source: text(&r, 1),
            source_game_id: text(&r, 2),
            status: ArtStatus::parse(r.string(3).as_deref()),
            sgdb_id: opt_long(&r, 4),
            name: r.string(5),
            how: r.string(6),
        });
    }
    Ok((rows, matches))
}

/// `Db.igdbMatches`: the stored IGDB matches of every game (or of `game_id` only), with an Android match's cover id.
pub fn igdb_matches(conn: &Connection, game_id: Option<i32>) -> Result<HashMap<i32, Vec<IgdbMatchInfo>>> {
    let filter = game_id.map_or(String::new(), |id| format!(" WHERE g.game_id = {id}"));
    let mut out: HashMap<i32, Vec<IgdbMatchInfo>> = HashMap::new();
    for r in query(
        conn,
        &format!(
            "SELECT g.game_id, m.source, m.source_game_id, m.status, m.igdb_id, m.name, m.how, i.cover_id FROM igdb_game m \
             LEFT JOIN igdb_meta i ON i.id = m.igdb_id AND m.source = 'android' \
             JOIN game_aliases g ON g.source = m.source AND g.source_game_id = m.source_game_id{filter}"
        ),
        &[],
    )? {
        out.entry(r.int(0)).or_default().push(IgdbMatchInfo {
            source: text(&r, 1),
            source_game_id: text(&r, 2),
            status: ArtStatus::parse(r.string(3).as_deref()),
            igdb_id: opt_long(&r, 4),
            name: r.string(5),
            how: r.string(6),
            cover_id: r.string(7),
        });
    }
    Ok(out)
}

/// `PhoneIconRows.packages`: the cached phone icon (smallest package name) of each game, or of `game_id` only.
pub fn phone_icon_packages(conn: &Connection, game_id: Option<i32>) -> Result<HashMap<i32, String>> {
    let filter = game_id.map_or(String::new(), |id| format!(" AND a.game_id = {id}"));
    Ok(query(
        conn,
        &format!(
            "SELECT a.game_id, MIN(i.package) FROM android_icons i JOIN game_aliases a ON a.source_game_id = i.package \
             WHERE a.source = 'android'{filter} GROUP BY a.game_id"
        ),
        &[],
    )?
    .iter()
    .map(|r| (r.int(0), text(r, 1)))
    .collect())
}

/// `Db.savedArtAll`: SteamGridDB art for saved-page keys (Start Playing and played games), picked as one game's is;
/// keys with no match row are left out.
pub fn saved_art_all(conn: &Connection, keys: &[KeyRef]) -> Result<HashMap<KeyRef, GameArt>> {
    let wanted: HashSet<&KeyRef> = keys.iter().collect();
    if wanted.is_empty() {
        return Ok(HashMap::new());
    }
    let source = want_to_play::PAGE_SOURCE;
    let mut infos: HashMap<KeyRef, SgdbMatchInfo> = HashMap::new();
    for r in query(
        conn,
        "SELECT source_game_id, status, sgdb_id, name, how FROM sgdb_game WHERE source = ?",
        &[source],
    )? {
        let key = GameKey::new(source, text(&r, 0));
        if wanted.contains(&key) {
            infos.insert(
                key.clone(),
                SgdbMatchInfo {
                    source: source.to_string(),
                    source_game_id: key.source_game_id.clone(),
                    status: ArtStatus::parse(r.string(1).as_deref()),
                    sgdb_id: opt_long(&r, 2),
                    name: r.string(3),
                    how: r.string(4),
                },
            );
        }
    }
    if infos.is_empty() {
        return Ok(HashMap::new());
    }
    let mut rows: HashMap<KeyRef, Vec<ArtRow>> = HashMap::new();
    for r in query(
        conn,
        "SELECT source_game_id, role, url, shape, w, h, full_url FROM art WHERE source = ? AND origin = 'sgdb' AND status = 'ok'",
        &[source],
    )? {
        let key = GameKey::new(source, text(&r, 0));
        if !infos.contains_key(&key) {
            continue;
        }
        let Some(role) = ArtRole::parse(&text(&r, 1)) else {
            continue;
        };
        let Some(shape) = ArtShape::parse(r.string(3).as_deref()) else {
            continue;
        };
        rows.entry(key.clone()).or_default().push(ArtRow {
            source: source.to_string(),
            source_game_id: key.source_game_id.clone(),
            role,
            origin: ArtOrigin::Sgdb,
            url: text(&r, 2),
            shape,
            width: r.int(4),
            height: r.int(5),
            full: r.string(6).filter(|s| !s.is_empty()),
        });
    }
    Ok(infos
        .into_iter()
        .map(|(key, info)| {
            let art = art_pick::choose(
                rows.get(&key).map_or(&[][..], Vec::as_slice),
                std::slice::from_ref(&info),
                &[],
            );
            (key, art)
        })
        .collect())
}

mod game;
pub use game::{igdb_detail, library_keys, load_game, saved_igdb_detail};
