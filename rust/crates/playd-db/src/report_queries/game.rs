//! Game-specific reads for the detail page.
use super::{
    Connection, DbStoryStore, HashMap, Instant, KeyRef, ReportDay, ReportFact, ReportGame, ReportKey, ReportSession,
    Result, igdb_matches, igdb_meta, image_choices, load_ach, load_art, load_goals, load_prefs, load_totals, query,
    story_override, text, want_to_play, wanted_games, with_goals, xbox_editions,
};
use playd_core::ach::items::AchItem;
use playd_core::report::{
    igdb_view::{IgdbDetail, igdb_pick},
    report_data::GameDetail,
    story_view::StoryDetail,
};

/// Resolve the route key on each read so bookmarks survive merges and splits.
pub fn load_game(conn: &Connection, now: Instant, key: &KeyRef) -> Result<Option<GameDetail>> {
    let rows = query(
        conn,
        "SELECT g.id,g.name FROM games g JOIN game_aliases a ON g.id=a.game_id WHERE a.source=? AND a.source_game_id=?",
        &[&key.source, &key.source_game_id],
    )?;
    let Some(row) = rows.first() else { return Ok(None) };
    let id = row.int(0);
    let arg = id.to_string();
    let keys: Vec<_> = query(
        conn,
        "SELECT source, source_game_id, how FROM game_aliases WHERE game_id = ? ORDER BY source, source_game_id",
        &[&arg],
    )?
    .iter()
    .map(|r| ReportKey::new(&text(r, 0), &text(r, 1), &text(r, 2)))
    .collect();
    let refs: Vec<_> = keys.iter().map(ReportKey::key_ref).collect();
    let prefs = load_prefs(conn, &refs)?;
    let mut game = ReportGame::new(id, &text(row, 1), keys).with_overrides(Some(&prefs));
    game.manual_perfect = story_override::manual_perfect(&DbStoryStore::new(conn).trophies()?, &refs);
    if game.keys.iter().any(|k| k.source == "xbox") {
        game.xbox_editions = xbox_editions(conn, Some(id))?.remove(&id).unwrap_or_default();
    }
    let (imported_days, days) = query(
        conn,
        "SELECT platform,date,minutes,minutes_known,basis FROM play_days WHERE game_id=? ORDER BY date DESC",
        &[&arg],
    )?
    .iter()
    .map(|r| ReportDay {
        game_id: id,
        platform: text(r, 0),
        date: text(r, 1),
        minutes: r.int(2),
        known: r.int(3) == 1,
        basis: text(r, 4),
    })
    .partition(|day| day.basis == "import");
    let session_count = query(conn, "SELECT COUNT(*) FROM sessions WHERE game_id=?", &[&arg])?[0].int(0);
    let sessions = query(
        conn,
        "SELECT platform,start,end,basis FROM sessions WHERE game_id=? ORDER BY start DESC LIMIT ?",
        &[&arg, &GameDetail::MAX_SESSIONS.to_string()],
    )?
    .iter()
    .map(|r| ReportSession {
        game_id: Some(id),
        platform: text(r, 0),
        start: text(r, 1),
        end: r.string(2),
        basis: text(r, 3),
    })
    .collect();
    let mut facts = vec![];
    for k in &refs {
        for r in query(
            conn,
            "SELECT platform, title, observed_at, payload FROM observations WHERE id IN \
             (SELECT MAX(id) FROM observations WHERE source = ? AND source_game_id = ? AND kind = 'total' GROUP BY platform)",
            &[&k.source, &k.source_game_id],
        )? {
            facts.extend(ReportFact::parse(
                &k.source,
                &k.source_game_id,
                r.string(0).as_deref(),
                r.string(1).as_deref(),
                &text(&r, 2),
                &text(&r, 3),
            ));
        }
    }
    let sheets = load_goals(conn, Some(id))?;
    let goals = sheets.get(&id).cloned();
    let ach = with_goals(load_ach(conn, Some(id))?, sheets)
        .remove(&id)
        .unwrap_or_default();
    let achievement_items = load_items(conn, &refs)?;
    let story = crate::story::result(conn, id)?.map(|r| StoryDetail::new(r, &achievement_items));
    let art = load_art(conn, Some(id), &image_choices(conn)?)?.remove(&id);
    let wanted = want_to_play::match_(&wanted_games(conn)?, &game.name, art.as_ref().and_then(|a| a.igdb_id)).cloned();
    Ok(Some(GameDetail {
        now,
        game,
        totals: load_totals(conn, Some(id))?,
        days,
        sessions,
        session_count,
        facts,
        art,
        ach,
        imported_days,
        igdb: igdb_detail(conn, id)?,
        story,
        goals,
        achievement_items,
        prefs,
        wanted,
        historical: None,
    }))
}

/// Unlike the classifier read, the page needs icons and stable ordering within each alias.
fn load_items(conn: &Connection, keys: &[KeyRef]) -> Result<Vec<AchItem>> {
    let mut items = vec![];
    for k in keys {
        for r in query(
            conn,
            "SELECT ach_id, name, earned, icon, icon_locked, grp, description, earned_at, hidden, rarity FROM ach_items \
             WHERE source = ? AND source_game_id = ? ORDER BY name COLLATE NOCASE, ach_id",
            &[&k.source, &k.source_game_id],
        )? {
            items.push(AchItem {
                source: k.source.clone(),
                source_game_id: k.source_game_id.clone(),
                ach_id: text(&r, 0),
                name: text(&r, 1),
                earned: r.int(2) == 1,
                icon: r.string(3),
                icon_locked: r.string(4),
                group: r.string(5),
                description: r.string(6),
                earned_at: r.string(7),
                hidden: r.int(8) == 1,
                rarity: (!r.is_null(9)).then(|| r.double(9)),
                fetched_at: String::new(),
            });
        }
    }
    Ok(items)
}

pub fn igdb_detail(conn: &Connection, id: i32) -> Result<Option<IgdbDetail>> {
    let matches = igdb_matches(conn, Some(id))?.remove(&id).unwrap_or_default();
    let Some(selected) = igdb_pick::select(&matches).cloned() else {
        return Ok(None);
    };
    let mut detail = cached_detail(conn, selected.igdb_id, id)?;
    detail.selected = Some(selected);
    detail.matches = matches;
    Ok(Some(detail))
}

pub fn saved_igdb_detail(conn: &Connection, id: i64) -> Result<IgdbDetail> {
    cached_detail(conn, Some(id), 0)
}

fn cached_detail(conn: &Connection, id: Option<i64>, game: i32) -> Result<IgdbDetail> {
    let info = match id {
        Some(id) => query(conn, "SELECT json FROM igdb_meta WHERE id=?", &[&id.to_string()])?
            .first()
            .and_then(|r| igdb_meta::parse(r.string(0).as_deref())),
        None => None,
    };
    let ids: Vec<_> = info
        .iter()
        .flat_map(|i| i.similar.iter().chain(&i.addons))
        .map(|item| item.id)
        .collect();
    Ok(IgdbDetail {
        info,
        library: library_keys(conn, &ids, game)?,
        ..Default::default()
    })
}

/// For each matched IGDB id, link to the first alias outside the current game.
pub fn library_keys(conn: &Connection, ids: &[i64], game: i32) -> Result<HashMap<i64, KeyRef>> {
    let mut keys = HashMap::new();
    if !ids.is_empty() {
        let ids = ids.iter().map(i64::to_string).collect::<Vec<_>>().join(",");
        let sql = format!(
            "SELECT m.igdb_id, m.source, m.source_game_id FROM igdb_game m JOIN game_aliases a \
             ON a.source = m.source AND a.source_game_id = m.source_game_id \
             WHERE m.status = 'ok' AND a.game_id <> ? AND m.igdb_id IN ({ids}) ORDER BY m.source, m.source_game_id"
        );
        for r in query(conn, &sql, &[&game.to_string()])? {
            keys.entry(r.long(0))
                .or_insert_with(|| KeyRef::new(text(&r, 1), text(&r, 2)));
        }
    }
    Ok(keys)
}
