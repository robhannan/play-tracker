//! The collect run's phases after the sources (WP16 R5c): `AchPhase.run`, `SgdbPhase.run` and `IgdbPhase.run` with
//! `DiscoverStore.refresh`/`due`. [`crate::collect::run_with`] calls them in the Kotlin order, with the same time checks:
//! achievements (more than 12 s of the cap left), then derive and story, then SteamGridDB and IGDB (more than 8 s left
//! each). An `Err` is the Java exception class name to log ("achievements failed: …").
//!
//! The requests, budgets, pauses, journal lines, `runs` rows and table writes are the Kotlin ones; the spacing goes
//! through [`Host::sleep_ms`] and the budgets' clock is [`Host::elapsed_ms`], so the differential runs them on a fake
//! clock. SteamGridDB and IGDB share their lock with the report's requests ([`crate::server_host::LiveCatalogue`]).
use crate::Host;
use crate::collect::{HostSecrets, Phase};
use crate::journal;
use playd_core::ach::items::{self, AchItem, ItemCand};
use playd_core::ach::row::{AchBudget, AchLimits, AchRow};
use playd_core::ach::runs::{self, AchOutcome, ItemsOutcome, PsnHttpApi};
use playd_core::ach::sink::{PsnHandoff, XboxHandoff};
use playd_core::ach::xbox_dates::{self, PlanTitle};
use playd_core::ach::{items_psn, psn, steam, story};
use playd_core::art::sgdb::SgdbLimits;
use playd_core::art::sgdb_run::sgdb_run;
use playd_core::igdb::client::{self, DiscoverAsk};
use playd_core::igdb::discover;
use playd_core::igdb::run::{BATCH, IgdbCreds, IgdbLimits, IgdbPlan};
use playd_core::inbox::byte_delta;
use playd_core::json::{JsonObject, OrgJson};
use playd_core::sources::xbox::XboxTitle;
use playd_core::zone::{Instant, LocalDate, Zone};
use playd_db::collect::{RunRecord, record};
use playd_db::{ach as db_ach, art as db_art, lists, phases as db_phases};
use serde_json::json;
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex, MutexGuard, TryLockError};

/// `SgdbPhase.lock`: one SteamGridDB user at a time (the hourly run, the art picker, a saved game's page).
pub static SGDB_LOCK: Mutex<()> = Mutex::new(());
/// `IgdbPhase.lock`.
pub static IGDB_LOCK: Mutex<()> = Mutex::new(());

/// `ReentrantLock.tryLock`: `None` when another thread holds it. A poisoned lock is taken (Kotlin has no poisoning).
pub fn try_lock(m: &'static Mutex<()>) -> Option<MutexGuard<'static, ()>> {
    match m.try_lock() {
        Ok(g) => Some(g),
        Err(TryLockError::Poisoned(p)) => Some(p.into_inner()),
        Err(TryLockError::WouldBlock) => None,
    }
}

pub const SGDB_STATE: &str = "sgdb";
pub const IGDB_STATE: &str = "igdb";
pub const SGDB_KEY: &str = "steamgriddb.apikey";

/// The Java class name a database failure has on the JVM server.
pub(crate) fn class(e: &playd_db::Error) -> String {
    match e {
        playd_db::Error::Sqlite(_) => "SQLiteException".into(),
        _ => "Exception".into(),
    }
}

fn sql<T>(r: playd_db::Result<T>) -> Result<T, String> {
    r.map_err(|e| class(&e))
}

/// `secrets.get(k)?.trim().orEmpty()`.
pub(crate) fn secret(host: &dyn Host, key: &str) -> String {
    host.secrets()
        .get(key)
        .map(|v| playd_core::text::kt_trim(&v).to_string())
        .unwrap_or_default()
}

/// `blockedUntil(db)`: the stored pause of `state`, when it parses.
pub(crate) fn blocked_until(host: &dyn Host, state: &str) -> Result<Option<Instant>, String> {
    let st = sql(host.db().read(|c| db_art::get_state(c, state)))?;
    Ok(st
        .map(|s| s.opt_string("block_until"))
        .filter(|s| !s.is_empty())
        .and_then(|s| Instant::parse(&s)))
}

/// `putState(STATE, {"block_until": …})`.
pub(crate) fn put_block(host: &dyn Host, state: &str, until: &str) -> Result<(), String> {
    let mut o = JsonObject::new();
    o.insert("block_until".into(), json!(until));
    sql(host.db().write(|t| db_art::put_state(t, state, &o)))
}

/// `IgdbPhase.credentials`.
pub(crate) fn igdb_credentials(host: &dyn Host) -> Option<IgdbCreds> {
    let id = secret(host, "igdb.clientid");
    let s = secret(host, "igdb.secret");
    if id.is_empty() || s.is_empty() {
        None
    } else {
        Some(IgdbCreds::new(id, s))
    }
}

/// The run's meters (`Platform.cpuMs`, `rxBytes`, `txBytes`) at a phase's start.
struct Meters {
    started: Instant,
    cpu0: i64,
    rx0: i64,
    tx0: i64,
}

impl Meters {
    fn start(host: &dyn Host) -> Meters {
        Meters {
            started: host.now(),
            cpu0: host.cpu_ms(),
            rx0: host.rx_bytes(),
            tx0: host.tx_bytes(),
        }
    }

    /// `db.recordRun(source, startedAt, now, ok, error, count, cpu, rx, tx)`; a failure to record is dropped.
    fn record(&self, host: &dyn Host, source: &str, ok: bool, error: Option<&str>, count: i64) {
        let cpu = host.cpu_ms() - self.cpu0;
        let rx = byte_delta(self.rx0, host.rx_bytes());
        let tx = byte_delta(self.tx0, host.tx_bytes());
        let finished = host.now().iso();
        let _ = host.db().write(|t| {
            record(
                t,
                &RunRecord {
                    source,
                    started_at: &self.started.iso(),
                    finished_at: &finished,
                    ok,
                    error,
                    count: Some(count),
                    cpu_ms: Some(cpu),
                    rx_bytes: rx,
                    tx_bytes: tx,
                },
            )
        });
    }
}

fn elapsed_clock(host: &Arc<dyn Host>) -> Box<dyn Fn() -> i64 + Send> {
    let h = host.clone();
    Box::new(move || h.elapsed_ms())
}

fn suffix(error: &Option<String>, notes: &[String]) -> String {
    let mut s = error.as_ref().map(|e| format!(", stopped: {e}")).unwrap_or_default();
    if !notes.is_empty() {
        s.push_str(&format!(" ({})", notes.join("; ")));
    }
    s
}

/// `LinkedHashMap.put`.
fn put<V>(m: &mut Vec<(String, V)>, k: &str, v: V) {
    match m.iter_mut().find(|(x, _)| x == k) {
        Some(e) => e.1 = v,
        None => m.push((k.to_string(), v)),
    }
}

/// One achievement's icon URLs: its api name, then the earned and locked icons.
type IconUrls = (String, Option<String>, Option<String>);

/// `AchPhase.run`: Steam achievements and items, the PSN trophy titles and items (with the hand-over's token, or
/// `PsnItemsAuth`'s refresh), Xbox unlock dates (with the hand-over), icons and rarity, inside `AchBudget`. Returns the
/// number of games whose items are still to fetch (a catch-up run is booked when above 0).
pub fn achievements(p: &mut Phase<'_>, psn: Option<PsnHandoff>, xbox: Option<XboxHandoff>) -> Result<i32, String> {
    let host: &Arc<dyn Host> = p.host;
    let h: &dyn Host = &**host;
    let db = h.db();
    let now = p.now;
    let zone: Zone = h.zone();
    let budget = AchBudget::default();
    let clock = || h.elapsed_ms();
    let started = clock();
    let bytes_left = budget.left(p.rx_so_far);
    let steam_key = secret(h, "steam.apikey");
    let steam_id = crate::sources::steam_id(h);
    let steam_on = !steam_key.is_empty() && !steam_id.is_empty();
    let state = |name: &str| sql(db.read(|c| db_art::get_state(c, name)));
    let steam_plan = if steam_on {
        steam::plan(
            state("steam")?.as_ref(),
            state(steam::STATE)?.as_ref(),
            budget.steam_requests.max(0) as usize,
        )
    } else {
        Vec::new()
    };
    let xbox_key = if xbox.is_some() {
        secret(h, "xbox.openxbl")
    } else {
        String::new()
    };
    let plan_titles: Vec<PlanTitle> = xbox
        .as_ref()
        .map(|x| {
            x.titles
                .iter()
                .map(|t| PlanTitle {
                    id: t.id.clone(),
                    last_played: t.last_played,
                    earned: t.ach.as_ref().map(|a| a.current),
                })
                .collect()
        })
        .unwrap_or_default();
    let xbox_picks: Vec<String> = match &xbox {
        Some(x) if !xbox_key.is_empty() => {
            let stored = sql(db.read(db_ach::ach_dates_stored))?;
            xbox_dates::plan(
                &plan_titles,
                state("xbox")?.as_ref(),
                &stored,
                x.remaining,
                now,
                budget.xbox_item_requests.max(0) as usize,
            )
            .into_iter()
            .map(|t| t.id.clone())
            .collect()
        }
        _ => Vec::new(),
    };
    // Items (stage 1 of story completion): what each key still needs.
    let cands = sql(db.read(db_ach::ach_item_cands))?;
    let mut cand_by_key: HashMap<String, ItemCand> = HashMap::new();
    for c in &cands {
        cand_by_key.insert(c.key(), c.clone());
    }
    let mut item_state: Option<JsonObject> = state(items::STATE)?;
    let steam_item_picks = if steam_on {
        items::plan(
            &cands,
            item_state.as_ref(),
            "steam",
            now,
            budget.steam_requests.max(0) as usize,
            items::ICON_REFETCH_MAX,
        )
    } else {
        Vec::new()
    };
    let steam_rarity_picks = if steam_on {
        items::rarity_plan(item_state.as_ref(), "steam", 3)
    } else {
        Vec::new()
    };
    let psn_max = (budget.psn_item_requests / 2).max(0) as usize;
    let mut psn_item_picks = if psn.is_some() {
        items::plan(
            &cands,
            item_state.as_ref(),
            "psn",
            now,
            psn_max,
            items::ICON_REFETCH_MAX,
        )
    } else {
        items_psn::auth_plan(&cands, item_state.as_ref(), now, psn_max)
    };
    let mut psn_refresh = String::new();
    let mut psn_blocked = false;
    if psn.is_none() && !psn_item_picks.is_empty() {
        psn_refresh = secret(h, playd_core::sources::psn::REFRESH_KEY);
        let last = sql(db.read(|c| db_ach::last_run(c, "psn")))?;
        let why = runs::psn_blocked_reason(
            last.as_ref().map(|l| l.0),
            last.as_ref().and_then(|l| l.1.as_deref()),
            !psn_refresh.is_empty(),
            state("psn")?.as_ref(),
            state(runs::PSN_AUTH_STATE)?.as_ref(),
            now,
        );
        if let Some(why) = why {
            journal::log(&format!(
                "psn trophy items: {} game(s) waiting, no token request ({why})",
                psn_item_picks.len()
            ));
            psn_item_picks = Vec::new();
            psn_blocked = true;
        }
    }
    let xbox_ok = xbox
        .as_ref()
        .is_some_and(|x| !xbox_key.is_empty() && x.remaining.unwrap_or(-1) >= xbox_dates::MIN_REMAINING);
    let xbox_title_ids: HashSet<String> = xbox
        .as_ref()
        .map(|x| x.titles.iter().map(|t| t.id.clone()).collect())
        .unwrap_or_default();
    let xbox_cands: Vec<ItemCand> = cands
        .iter()
        .filter(|c| xbox_title_ids.contains(&c.id))
        .cloned()
        .collect();
    let xbox_item_picks = if xbox_ok {
        items::plan(
            &xbox_cands,
            item_state.as_ref(),
            "xbox",
            now,
            budget.xbox_item_requests.max(0) as usize,
            items::ICON_REFETCH_MAX,
        )
    } else {
        Vec::new()
    };
    let backlog = |st: Option<&JsonObject>| -> i32 {
        let mut n = 0;
        if steam_on {
            n += items::unfilled(&cands, st, "steam");
        }
        if !psn_blocked {
            n += items::unfilled(&cands, st, "psn");
        }
        if xbox_ok {
            n += items::unfilled(&xbox_cands, st, "xbox");
        }
        // the icon backfill also keeps the 10-minute catch-up runs going until it is done
        if steam_on {
            n += items::icon_unfilled(&cands, st, "steam");
        }
        if !psn_blocked {
            n += items::icon_unfilled(&cands, st, "psn");
        }
        if xbox_ok {
            n += items::icon_unfilled(&xbox_cands, st, "xbox");
        }
        n as i32
    };
    let steam_icon_picks = if steam_on {
        items::icon_plan(item_state.as_ref(), "steam", items::ICON_SCHEMA_MAX)
    } else {
        Vec::new()
    };
    if steam_plan.is_empty()
        && steam_icon_picks.is_empty()
        && psn.is_none()
        && psn_item_picks.is_empty()
        && xbox_picks.is_empty()
        && steam_item_picks.is_empty()
        && steam_rarity_picks.is_empty()
        && xbox_item_picks.is_empty()
    {
        return Ok(0); // nothing to ask this run: no request, no run row
    }
    let meters = Meters::start(h);
    let mut rows: Vec<AchRow> = Vec::new();
    let mut items_out: Vec<AchItem> = Vec::new();
    let mut states: Vec<(String, JsonObject)> = Vec::new();
    let mut errors: Vec<String> = Vec::new();
    let mut spent: i64 = 0;
    let mut icon_commits: Vec<(String, Vec<IconUrls>)> = Vec::new();
    let mut date_rows = 0usize;
    // a request already started may still take its own timeout
    let deadline = started + 36_000_i64.min(p.wall_left_ms - 8_000);
    let left = || deadline - clock() - 8_000;
    let mut sleep = |ms: u64| h.sleep_ms(ms);
    let http = &mut *p.http;

    let take = |name: &str,
                o: AchOutcome,
                st: &str,
                rows: &mut Vec<AchRow>,
                states: &mut Vec<(String, JsonObject)>,
                errors: &mut Vec<String>,
                spent: &mut i64| {
        journal::log(&format!(
            "{name}: {} request(s), {} row(s), {} bytes{}",
            o.requests,
            o.rows.len(),
            o.bytes,
            suffix(&o.error, &o.notes)
        ));
        rows.extend(o.rows);
        if let Some(s) = o.state {
            put(states, st, s);
        }
        if let Some(e) = o.error {
            errors.push(e);
        }
        *spent += o.bytes;
    };
    let note_items = |name: &str,
                      o: ItemsOutcome,
                      via: Option<&str>,
                      items_out: &mut Vec<AchItem>,
                      item_state: &mut Option<JsonObject>,
                      errors: &mut Vec<String>,
                      spent: &mut i64| {
        journal::log(&format!(
            "{name}: {} request(s), {} item(s) of {} game(s), {} bytes{}{}",
            o.requests,
            o.items.len(),
            o.results.len(),
            o.bytes,
            suffix(&o.error, &o.notes),
            via.map(|v| format!(" ({v})")).unwrap_or_default()
        ));
        items_out.extend(o.items);
        for r in &o.results {
            *item_state = Some(items::record(item_state.as_ref(), r, now));
        }
        if let Some(e) = o.error {
            errors.push(e);
        }
        *spent += o.bytes;
    };

    // Steam: one request cap for the summary fetch, the item fill and the rarity lists.
    if (!steam_plan.is_empty()
        || !steam_item_picks.is_empty()
        || !steam_rarity_picks.is_empty()
        || !steam_icon_picks.is_empty())
        && left() > 3_000
        && bytes_left > 0
    {
        let mut limits = AchLimits::new(
            budget.steam_requests,
            budget.steam_bytes.min(bytes_left),
            budget.steam_ms.min(left()),
            elapsed_clock(host),
        );
        if !steam_plan.is_empty() {
            let (play, st) = (state("steam")?, state(steam::STATE)?);
            let o = runs::steam_ach(
                http,
                &steam_key,
                &steam_id,
                play.as_ref(),
                st.as_ref(),
                &mut limits,
                now,
                &mut sleep,
            );
            let summary_items = o.items.clone();
            let ok_rows: Vec<AchRow> = o.rows.iter().filter(|r| r.status == "ok").cloned().collect();
            take(
                "steam achievements",
                o,
                steam::STATE,
                &mut rows,
                &mut states,
                &mut errors,
                &mut spent,
            );
            items_out.extend(summary_items.iter().cloned());
            // the summary request already carried the items: record them as fetched
            let mut by_summary: Vec<(String, AchRow)> = Vec::new();
            for r in ok_rows {
                put(&mut by_summary, &r.source_game_id.clone(), r);
            }
            for (id, row) in by_summary {
                let old = cand_by_key.get(&format!("steam:{id}"));
                let mine: Vec<AchItem> = summary_items
                    .iter()
                    .filter(|i| i.source_game_id == id)
                    .cloned()
                    .collect();
                let cand = ItemCand {
                    source: "steam".into(),
                    id: id.clone(),
                    last_played: old.and_then(|o| o.last_played.clone()),
                    earned: row.earned,
                    total: row.total,
                    extra: None,
                };
                let status = if mine.is_empty() { "none" } else { "ok" };
                let r = runs::result(&cand, status, story::has_candidate(&mine));
                item_state = Some(items::record(item_state.as_ref(), &r, now));
            }
        }
        let fetched_now: HashSet<String> = items_out
            .iter()
            .filter(|i| i.source == "steam")
            .map(|i| i.source_game_id.clone())
            .collect();
        let reserve = 2.min(steam_rarity_picks.len()) as i32;
        let room = 0.max(limits.max_requests - limits.requests() - reserve) as usize;
        let item_picks: Vec<ItemCand> = steam_item_picks
            .iter()
            .filter(|c| !fetched_now.contains(&c.id))
            .take(room)
            .cloned()
            .collect();
        if !item_picks.is_empty() {
            let o = runs::steam_items(http, &steam_key, &steam_id, &item_picks, &mut limits, now, &mut sleep);
            note_items(
                "steam items",
                o,
                None,
                &mut items_out,
                &mut item_state,
                &mut errors,
                &mut spent,
            );
        }
        let wanted = items::rarity_plan(item_state.as_ref(), "steam", 3);
        if !wanted.is_empty() && limits.allows() {
            let o = runs::steam_rarity(http, &wanted, &mut limits, &mut sleep);
            spent += o.bytes;
            if let Some(e) = &o.error {
                errors.push(e.clone());
            }
            for (id, m) in &o.by_app {
                item_state = Some(items::mark_rarity(item_state.as_ref(), "steam", id));
                if let Err(e) = db.write(|t| db_ach::commit_rarity(t, "steam", id, m, item_state.as_ref())) {
                    errors.push(format!("rarity not stored: {}", class(&e)));
                }
            }
            journal::log(&format!(
                "steam rarity: {} request(s), {} game(s), {} bytes",
                o.requests,
                o.by_app.len(),
                o.bytes
            ));
        }
        // Icons (one schema request per game, only for games whose items have none; asked once per game). Stored
        // after the items, which a fresh fetch only writes below.
        let icon_wanted = items::icon_plan(item_state.as_ref(), "steam", items::ICON_SCHEMA_MAX);
        if !icon_wanted.is_empty() && limits.allows() {
            let o = runs::steam_icons(http, &steam_key, &icon_wanted, &mut limits, &mut sleep);
            spent += o.bytes;
            if let Some(e) = &o.error {
                errors.push(e.clone());
            }
            for (id, m) in &o.by_app {
                item_state = Some(items::mark_icons(item_state.as_ref(), "steam", id));
                icon_commits.push((
                    id.clone(),
                    m.iter()
                        .map(|(k, v)| (k.clone(), v.icon.clone(), v.locked.clone()))
                        .collect(),
                ));
            }
            journal::log(&format!(
                "steam icons: {} request(s) in total this phase, {} game(s), {} bytes",
                o.requests,
                o.by_app.len(),
                o.bytes
            ));
        }
    }
    if let Some(handoff) = &psn
        && left() > 3_000
        && bytes_left - spent > 0
    {
        let mut limits = AchLimits::new(
            budget.psn_requests,
            budget.psn_bytes.min(bytes_left - spent),
            budget.psn_ms.min(left()),
            elapsed_clock(host),
        );
        let st = state(psn::STATE)?;
        let o = {
            let mut api = PsnHttpApi::new(http, &handoff.access, &mut sleep);
            runs::psn_ach(&mut api, &handoff.titles, st.as_ref(), now, &mut limits)
        };
        take(
            "psn trophies",
            o,
            psn::STATE,
            &mut rows,
            &mut states,
            &mut errors,
            &mut spent,
        );
    }
    if !psn_item_picks.is_empty() && left() > 6_000 && bytes_left - spent > 0 {
        let mut access = psn.as_ref().map(|p| p.access.clone());
        let mut how = "titles run";
        if access.is_none() {
            // One auth request, the same refresh grant as the PSN source; a rotated refresh token is stored the same way.
            how = "refresh";
            let mut secrets = HostSecrets(host.clone());
            let t = runs::psn_items_token(http, &mut secrets, &psn_refresh, now, &mut sleep);
            access = t.access.clone();
            if let Some(exp) = &t.rotated_refresh_exp
                && let Some(mut st) = state("psn")?
            {
                st.insert("refresh_exp".into(), json!(exp));
                let _ = db.write(|tx| db_art::put_state(tx, "psn", &st));
            }
            if t.rejected {
                let mut o = JsonObject::new();
                o.insert("rej".into(), json!(now.iso()));
                let _ = db.write(|tx| db_art::put_state(tx, runs::PSN_AUTH_STATE, &o));
            }
            if let Some(e) = &t.error {
                errors.push(e.clone());
                journal::log(&format!("psn trophy items: {e}"));
            }
        }
        if let Some(token) = access {
            let mut limits = AchLimits::new(
                budget.psn_item_requests,
                budget.psn_item_bytes.min(bytes_left - spent),
                budget.psn_item_ms.min(left()),
                elapsed_clock(host),
            );
            let o = runs::psn_items(http, &token, &psn_item_picks, &mut limits, now, &mut sleep);
            note_items(
                "psn trophy items",
                o,
                Some(&format!("token via {how}")),
                &mut items_out,
                &mut item_state,
                &mut errors,
                &mut spent,
            );
        }
    }
    // Xbox: one fetch per title serves both the unlock dates (unknown-time titles) and the items.
    if let Some(x) = &xbox
        && xbox_ok
        && (!xbox_picks.is_empty() || !xbox_item_picks.is_empty())
        && left() > 8_000
        && bytes_left - spent > 0
    {
        let by_id: HashMap<&str, &XboxTitle> = x.titles.iter().map(|t| (t.id.as_str(), t)).collect();
        let mut picks: Vec<&XboxTitle> = Vec::new();
        let ids = xbox_picks.iter().chain(xbox_item_picks.iter().map(|c| &c.id));
        for id in ids {
            if let Some(t) = by_id.get(id.as_str())
                && !picks.iter().any(|p| p.id == t.id)
            {
                picks.push(t);
            }
        }
        picks.truncate(budget.xbox_item_requests.max(0) as usize);
        let no_dates: HashSet<String> = picks
            .iter()
            .map(|t| t.id.clone())
            .filter(|id| !xbox_picks.contains(id))
            .collect();
        let mut limits = AchLimits::new(
            budget.xbox_item_requests,
            budget.xbox_item_bytes.min(bytes_left - spent),
            budget.xbox_item_ms.min(left()),
            elapsed_clock(host),
        );
        let o = runs::xbox_dates(
            http,
            &xbox_key,
            &x.xuid,
            &picks,
            &mut limits,
            x.remaining,
            now,
            &zone,
            &no_dates,
            &mut sleep,
        );
        // (Kotlin adds the bytes to `spent` here too; nothing reads it after Xbox.)
        if let Some(e) = &o.error {
            errors.push(e.clone());
        }
        if let Err(e) = db.write(|t| db_ach::commit_ach_dates(t, &o.rows)) {
            errors.push(format!("achievement dates not stored: {}", class(&e)));
        }
        date_rows = o.rows.len();
        let at = now.iso();
        for (id, list) in &o.items {
            let mine: Vec<AchItem> = list.iter().map(|i| i.to_ach_item(id, &at)).collect();
            items_out.extend(mine.iter().cloned());
            let cand = cand_by_key.get(&format!("xbox:{id}")).cloned().unwrap_or_else(|| {
                let a = by_id.get(id.as_str()).and_then(|t| t.ach.as_ref());
                ItemCand {
                    source: "xbox".into(),
                    id: id.clone(),
                    last_played: None,
                    earned: a.map_or(0, |a| a.current),
                    total: a.map(|a| a.total),
                    extra: None,
                }
            });
            let status = if mine.is_empty() { "none" } else { "ok" };
            let r = runs::result(&cand, status, story::has_candidate(&mine));
            item_state = Some(items::record(item_state.as_ref(), &r, now));
        }
        for id in &o.failed {
            if let Some(c) = cand_by_key.get(&format!("xbox:{id}")) {
                item_state = Some(items::record(item_state.as_ref(), &runs::result(c, "err", false), now));
            }
        }
        journal::log(&format!(
            "xbox achievement dates and items: {} request(s), {} date row(s), {} title(s), {} bytes, {} requests left this hour{}",
            o.requests,
            o.rows.len(),
            o.items.len(),
            o.bytes,
            o.remaining.map_or("?".to_string(), |r| r.to_string()),
            suffix(&o.error, &o.notes)
        ));
    }
    let state_refs: Vec<(&str, &JsonObject)> = states.iter().map(|(k, v)| (k.as_str(), v)).collect();
    if let Err(e) = db.write(|t| db_ach::commit_ach(t, &rows, &state_refs)) {
        errors.push(format!("achievements not stored: {}", class(&e)));
    }
    let item_states: Vec<(&str, &JsonObject)> = item_state.iter().map(|s| (items::STATE, s)).collect();
    if let Err(e) = db.write(|t| db_ach::commit_ach_items(t, &items_out, &item_states)) {
        errors.push(format!("achievement items not stored: {}", class(&e)));
    }
    for (id, m) in &icon_commits {
        if let Err(e) = db.write(|t| db_ach::commit_icons(t, "steam", id, m, item_state.as_ref())) {
            errors.push(format!("icons not stored: {}", class(&e)));
        }
    }
    let joined = errors.join("; ");
    meters.record(
        h,
        "achievements",
        errors.is_empty(),
        (!joined.is_empty()).then_some(joined.as_str()),
        (rows.len() + date_rows + items_out.len()) as i64,
    );
    // A run that stored nothing new and erred is not worth a quick repeat: the hourly run takes it from there.
    Ok(if items_out.is_empty() && !errors.is_empty() {
        0
    } else {
        backlog(item_state.as_ref())
    })
}

/// `SgdbPhase.run`: SteamGridDB artwork for the games played most recently (40 requests and about 200 KB at most, never
/// past 0.95 MB for the run), behind its lock, key, pause (`blockedUntil`) and byte checks.
pub fn sgdb(p: &mut Phase<'_>) -> Result<(), String> {
    let Some(_guard) = try_lock(&SGDB_LOCK) else {
        return Ok(());
    };
    let host: &Arc<dyn Host> = p.host;
    let h: &dyn Host = &**host;
    let key = secret(h, SGDB_KEY);
    if key.is_empty() {
        return Ok(());
    }
    let db = h.db();
    let now = p.now;
    // art choices restored from a backup, if any, before the plan reads sgdb_game
    let _ = db.write(|t| db_art::replay_art(t, h.now()));
    let blocked = blocked_until(h, SGDB_STATE)?;
    if blocked.is_some_and(|b| b > now) {
        return Ok(());
    }
    let bytes = SgdbLimits::bytes_for(p.rx_so_far, 950_000, 200_000);
    if bytes < 20_000 {
        return Ok(());
    }
    let games = sql(db.read(db_phases::sgdb_games))?;
    let plan = playd_core::art::sgdb::planner::plan(&games, now, 200);
    if plan.is_empty() {
        return Ok(());
    }
    let meters = Meters::start(h);
    let h2 = host.clone();
    let mut limits = SgdbLimits::new(
        40,
        bytes,
        20_000_i64.min(p.wall_left_ms - 6_000),
        Box::new(move || h2.elapsed_ms()),
    );
    let out = sgdb_run(&mut *p.http, &key, &plan, now, &mut limits, None);
    let stored: Result<(), playd_db::Error> = (|| {
        db.write(|t| db_art::commit_sgdb(t, &out.writes))?;
        match &out.block_until {
            Some(b) => {
                let mut o = JsonObject::new();
                o.insert("block_until".into(), json!(b));
                db.write(|t| db_art::put_state(t, SGDB_STATE, &o))
            }
            None if blocked.is_some() => db.write(|t| db_art::put_state(t, SGDB_STATE, &JsonObject::new())),
            None => Ok(()),
        }
    })();
    if let Err(e) = stored {
        let what = format!("steamgriddb: {}", class(&e));
        meters.record(h, SGDB_STATE, false, Some(&what), 0);
        journal::log(&what);
        return Ok(());
    }
    journal::log(&format!(
        "steamgriddb: {} request(s), {} matched, {} image(s), {} bytes{}",
        out.requests,
        out.matched(),
        out.images(),
        out.bytes,
        suffix(&out.error, &out.notes)
    ));
    meters.record(
        h,
        SGDB_STATE,
        out.error.is_none(),
        out.error.as_deref(),
        (out.matched() + out.images()) as i64,
    );
    Ok(())
}

/// `IgdbPhase.run`: IGDB details for the library (30 requests and about 300 KB at most), and Discover's daily refresh
/// when `DiscoverStore.due`. Returns the details still to fetch (a catch-up run is booked when above 0).
pub fn igdb(p: &mut Phase<'_>) -> Result<i32, String> {
    let Some(_guard) = try_lock(&IGDB_LOCK) else {
        return Ok(0);
    };
    let host: &Arc<dyn Host> = p.host;
    let h: &dyn Host = &**host;
    let Some(creds) = igdb_credentials(h) else { return Ok(0) };
    let db = h.db();
    let now = p.now;
    // IGDB pins restored from a backup, if any, before the plan reads igdb_game
    let _ = db.write(|t| db_art::replay_art(t, h.now()));
    let blocked = blocked_until(h, IGDB_STATE)?;
    if blocked.is_some_and(|b| b > now) {
        return Ok(0);
    }
    let igdb_plan = |now: Instant| -> Result<IgdbPlan, String> {
        sql(db.read(|c| {
            let saved = db_phases::saved_igdb_ids(c)?;
            db_art::igdb_plan(c, now, &saved)
        }))
    };
    let due = |p: &IgdbPlan| (p.details.len() + p.pinned_details.len()) as i32;
    let plan = igdb_plan(now)?;
    let bytes = IgdbLimits::bytes_for(p.rx_so_far, 950_000, 300_000);
    if bytes < 30_000 {
        return Ok(due(&plan)); // the run's network budget is spent: try again at the next run
    }
    let day = now.date(&Zone::utc());
    let discover = bytes >= discover::RESERVE_BYTES && sql(db.read(|c| db_phases::discover_due(c, day)))?;
    if plan.is_empty() && !discover {
        return Ok(0);
    }
    let meters = Meters::start(h);
    let h2 = host.clone();
    let mut limits = IgdbLimits::new(
        30,
        bytes,
        20_000_i64.min(p.wall_left_ms - 6_000),
        Box::new(move || h2.elapsed_ms()),
    );
    let mut secrets = HostSecrets(host.clone());
    let mut step = |ask: &mut DiscoverAsk| discover_refresh(h, day, ask);
    let out = client::run(
        &mut *p.http,
        &mut secrets,
        &creds,
        &plan,
        now,
        &mut limits,
        BATCH,
        if discover { Some(&mut step) } else { None },
    );
    let stored: Result<(), playd_db::Error> = (|| {
        db.write(|t| db_art::commit_igdb(t, &out.writes))?;
        match &out.block_until {
            Some(b) => {
                let mut o = JsonObject::new();
                o.insert("block_until".into(), json!(b));
                db.write(|t| db_art::put_state(t, IGDB_STATE, &o))
            }
            None if blocked.is_some() => db.write(|t| db_art::put_state(t, IGDB_STATE, &JsonObject::new())),
            None => Ok(()),
        }
    })();
    if let Err(e) = stored {
        let what = format!("igdb: {}", class(&e));
        meters.record(h, IGDB_STATE, false, Some(&what), 0);
        journal::log(&what);
        return Ok(0);
    }
    journal::log(&format!(
        "igdb: {} request(s), {} matched, {} detail(s), {} bytes{}",
        out.requests,
        out.matched(),
        out.details(),
        out.bytes,
        suffix(&out.error, &out.notes)
    ));
    meters.record(
        h,
        IGDB_STATE,
        out.error.is_none(),
        out.error.as_deref(),
        (out.matched() + out.details()) as i64,
    );
    let blocked_now = blocked_until(h, IGDB_STATE)?;
    if blocked_now.is_some_and(|b| b > now) {
        Ok(0)
    } else {
        Ok(due(&igdb_plan(now)?))
    }
}

/// `DiscoverStore.refresh`: the cached shelves refreshed for `day` through the run's IGDB client; nothing is stored when
/// a request ended the run (Kotlin's `Stop` passes through the refresh). `Err` is a failure's class name.
fn discover_refresh(host: &dyn Host, day: LocalDate, ask: &mut DiscoverAsk) -> Result<(), String> {
    let db = host.db();
    let mut cache = sql(db.read(|c| db_art::get_state(c, "discover")))?.unwrap_or_default();
    let platforms = sql(db.read(lists::platforms))?;
    let tastes = db.read(lists::tastes).map_err(|e| match e {
        lists::StoreError::Db(e) => class(&e),
        _ => "NumberFormatException".to_string(),
    })?;
    discover::refresh(&mut cache, day, &platforms, &tastes, &mut |e, q| ask.ask(e, q));
    if ask.stopped() {
        return Ok(());
    }
    sql(db.write(|t| db_art::put_state(t, "discover", &cache)))?;
    if cache.opt_string("day") == day.to_string() {
        let mut o = JsonObject::new();
        o.insert("day".into(), json!(day.to_string()));
        sql(db.write(|t| db_art::put_state(t, "discover_date", &o)))?;
    }
    Ok(())
}

/// `Db.commitAch` for the rows a source handed over (Xbox's title history), in one transaction.
pub fn commit_ach_rows(host: &dyn Host, rows: &[AchRow]) -> Result<(), String> {
    if rows.is_empty() {
        return Ok(());
    }
    sql(host.db().write(|t| db_ach::commit_ach(t, rows, &[])))
}
