//! The Replay, TV and saved game queries from ReportQueries.kt and Db.kt.
use super::*;
use playd_core::art::sgdb::{SgdbGameIn, SgdbMatchRow};
use playd_core::report::replay::{ReplayInput, ReplayUnlock};

pub fn load_status(conn: &Connection, now: Instant, zone: &Zone, expected: &[&str]) -> Result<ReportData> {
    let since = weeks::monday(now.date(zone)).plus_days(-7).to_string();
    let games = query(
        conn,
        "SELECT id, name FROM games \
         WHERE id IN (SELECT game_id FROM play_days \
         WHERE date >= ? AND basis <> 'import') ORDER BY id",
        &[&since],
    )?
    .iter()
    .map(|r| ReportGame::new(r.int(0), &text(r, 1), vec![]))
    .collect();
    Ok(ReportData {
        now,
        games,
        days: load_days(conn, &since)?,
        sources: load_sources(conn, expected)?,
        ..Default::default()
    })
}

pub fn load_replay(conn: &Connection, now: Instant, year: i32, zone: &Zone) -> Result<ReplayInput> {
    // Day rows are local. Leave room on both sides of UTC timestamps for conversion in compute.
    let from = format!("{}-12-31", year - 1);
    let to = format!("{}-01-02", year + 1);
    let bounds = [from.as_str(), to.as_str()];
    let days = query(
        conn,
        "SELECT game_id, platform, date, minutes, minutes_known, basis FROM play_days WHERE date >= ? AND date <= ?",
        &[&format!("{year}-01-01"), &format!("{year}-12-31")],
    )?
    .iter()
    .map(|r| ReportDay {
        game_id: r.int(0),
        platform: text(r, 1),
        date: text(r, 2),
        minutes: r.int(3),
        known: r.int(4) == 1,
        basis: text(r, 5),
    })
    .collect();
    let sessions = query(
        conn,
        "SELECT game_id, platform, start, end, basis FROM sessions \
         WHERE game_id IS NOT NULL AND end IS NOT NULL AND start >= ? AND start < ?",
        &bounds,
    )?
    .iter()
    .map(|r| ReportSession {
        game_id: Some(r.int(0)),
        platform: text(r, 1),
        start: text(r, 2),
        end: r.string(3),
        basis: text(r, 4),
    })
    .collect();
    let mut unlocks = vec![];
    let mut hours = vec![];
    for r in query(
        conn,
        "SELECT g.game_id, i.name, i.earned_at, i.rarity, i.icon, i.source FROM ach_items i \
         JOIN game_aliases g ON g.source = i.source AND g.source_game_id = i.source_game_id \
         WHERE i.earned = 1 AND i.earned_at >= ? AND i.earned_at < ?",
        &bounds,
    )? {
        let earned_at = text(&r, 2);
        if let Some(hour) = earned_at.get(..13) {
            hours.push(HourRow {
                game_id: r.int(0),
                hour: hour.into(),
                count: 1,
            })
        }
        unlocks.push(ReplayUnlock {
            game_id: r.int(0),
            name: text(&r, 1),
            earned_at,
            rarity: (!r.is_null(3)).then(|| r.double(3)),
            icon: r.string(4),
            source: text(&r, 5),
        });
    }
    let last = last_hours(conn, &from, Some(&to))?;
    let in_year = |r: &Row| fmt::local_date(r.string(1).as_deref(), zone).filter(|d| d.year == year);
    let finished = query(
        conn,
        "SELECT game_id, finished_at FROM story_result WHERE state = 'finished' AND finished_at IS NOT NULL",
        &[],
    )?
    .iter()
    .filter_map(|r| Some((r.int(0), in_year(r)?)))
    .collect();
    let completed = query(
        conn,
        "SELECT g.game_id, a.last_unlock FROM achievements a \
         JOIN game_aliases g ON g.source = a.source AND g.source_game_id = a.source_game_id \
         WHERE a.status = 'ok' AND a.completed = 1 AND a.last_unlock >= ? AND a.last_unlock < ?",
        &bounds,
    )?
    .iter()
    .filter(|r| in_year(r).is_some())
    .map(|r| r.int(0))
    .collect();
    let mut years: Vec<i32> = query(
        conn,
        "SELECT substr(date, 1, 4) FROM play_days \
         UNION SELECT substr(earned_at, 1, 4) FROM ach_items \
         WHERE earned = 1 AND earned_at IS NOT NULL",
        &[],
    )?
    .iter()
    .filter_map(|r| text(r, 0).parse().ok())
    .collect();
    years.sort_unstable_by(|a, b| b.cmp(a));
    Ok(ReplayInput {
        now,
        year,
        games: load_games(conn)?,
        days,
        sessions,
        unlocks,
        evidence: heatmap::unknown_days(&hours, &last, zone),
        first_seen: first_seen(conn, zone)?,
        finished,
        completed,
        art: load_art(conn, None, &image_choices(conn)?)?,
        years,
        tracked_since: load_tracked_since(conn, zone)?.as_deref().and_then(fmt::parse_date),
    })
}

fn first_seen(conn: &Connection, zone: &Zone) -> Result<BTreeMap<i32, LocalDate>> {
    let mut dates = BTreeMap::<i32, LocalDate>::new();
    let mut put = |id, d: Option<LocalDate>| {
        if let Some(d) = d {
            dates.entry(id).and_modify(|old| *old = (*old).min(d)).or_insert(d);
        }
    };
    for r in query(conn, "SELECT game_id, MIN(date) FROM play_days GROUP BY game_id", &[])? {
        put(r.int(0), fmt::parse_date(&text(&r, 1)))
    }
    for r in query(
        conn,
        "SELECT game_id, first_played, minutes, at_least FROM lifetime_totals",
        &[],
    )? {
        // A lifetime with play but no start date predates tracking.
        let prior = r.is_null(2) || r.int(2) > 0 || r.int(3) == 1;
        put(
            r.int(0),
            fmt::local_date(r.string(1).as_deref(), zone).or_else(|| prior.then(|| LocalDate::of_epoch_day(0))),
        );
    }
    for r in query(
        conn,
        "SELECT g.game_id, MIN(i.earned_at) FROM ach_items i \
         JOIN game_aliases g ON g.source = i.source AND g.source_game_id = i.source_game_id \
         WHERE i.earned = 1 AND i.earned_at IS NOT NULL GROUP BY g.game_id",
        &[],
    )? {
        put(r.int(0), fmt::local_date(r.string(1).as_deref(), zone))
    }
    Ok(dates)
}

pub fn saved_art(conn: &Connection, entry: &WantToPlay, steam_url: Option<&str>) -> Result<(SgdbGameIn, GameArt)> {
    let key = entry.page_key();
    let args = [key.source.as_str(), key.source_game_id.as_str()];
    let matched = query(
        conn,
        "SELECT status, sgdb_id, name, tries, next_try, how FROM sgdb_game WHERE source = ? AND source_game_id = ?",
        &args,
    )?
    .first()
    .map(|r| SgdbMatchRow {
        status: ArtStatus::parse(r.string(0).as_deref()),
        sgdb_id: opt_long(r, 1),
        name: r.string(2),
        tries: r.int(3),
        next_try: r.string(4),
        how: r.string(5),
    });
    let mut roles = HashMap::new();
    let mut rows = vec![];
    for r in query(
        conn,
        "SELECT role, status, tries, next_try, url, shape, w, h, full_url FROM art \
         WHERE source = ? AND source_game_id = ? AND origin = 'sgdb'",
        &args,
    )? {
        let Some(role) = ArtRole::parse(&text(&r, 0)) else {
            continue;
        };
        let status = ArtStatus::parse(r.string(1).as_deref());
        roles.insert(
            role,
            art::sgdb_role_row(role, status, r.int(2), r.string(3), r.string(4), r.is_null(8)),
        );
        if status == ArtStatus::Ok
            && let Some(shape) = ArtShape::parse(r.string(5).as_deref())
        {
            rows.push(ArtRow {
                source: key.source.clone(),
                source_game_id: key.source_game_id.clone(),
                role,
                origin: ArtOrigin::Sgdb,
                url: text(&r, 4),
                shape,
                width: r.int(6),
                height: r.int(7),
                full: r.string(8).filter(|v| !v.is_empty()),
            });
        }
    }
    let info = matched.as_ref().map(|m| SgdbMatchInfo {
        source: key.source,
        source_game_id: key.source_game_id,
        status: m.status,
        sgdb_id: m.sgdb_id,
        name: m.name.clone(),
        how: m.how.clone(),
    });
    Ok((
        entry.artwork_input(steam_url, matched, roles),
        art_pick::choose(&rows, info.as_slice(), &[]),
    ))
}
