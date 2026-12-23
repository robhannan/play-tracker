//! `DeriveRunner` and `StoryRunner` (WP16 R4c, R5a): the synchronous rebuild (a report decision inside its request, the
//! collect run after its sources), the debounced [`request`] after a receiver write, and the story recompute.
use crate::{Host, journal};
use playd_core::{ach::story_results, derive, zone};
use playd_db::{derive as tables, receiver::record_run, story::DbStoryStore};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError};

/// `StoryRunner.JOB_BUDGET_MS`.
pub const JOB_BUDGET_MS: i64 = 2_500;
/// `DeriveRunner.MIN_GAP_MS`: at most one requested run a minute.
pub const MIN_GAP_MS: i64 = 60_000;

static RUN_LOCK: Mutex<()> = Mutex::new(());
static STORY_LOCK: Mutex<()> = Mutex::new(());

fn debounce() -> &'static derive::debounce::Debounce {
    static D: OnceLock<derive::debounce::Debounce> = OnceLock::new();
    D.get_or_init(|| derive::debounce::Debounce::new(MIN_GAP_MS))
}

pub(crate) fn lock(m: &Mutex<()>) -> MutexGuard<'_, ()> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

/// `runNow`: derive when the observations it reads changed, then the story results whether or not derive had anything
/// to do. Failures are recorded and logged, never returned.
pub fn run_now(host: &dyn Host) {
    run_now_forced(host, false)
}

/// `runNow(c, force)`: the collect run's call; `force` rebuilds even when nothing changed (the debug flag file).
pub fn run_now_forced(host: &dyn Host, force: bool) {
    let _run = lock(&RUN_LOCK);
    derive_now(host, force);
    story_run(host, Some(JOB_BUDGET_MS), None);
}

/// `request`: after a receiver write that stored something. If the last run began over a minute ago one starts at once
/// on a short-lived thread; otherwise one thread sleeps out the rest of the minute, runs and ends. Requests that arrive
/// while one waits join it. Nothing runs while idle.
pub fn request(host: Arc<dyn Host>) {
    let Some(delay) = debounce().request(host.elapsed_ms()) else {
        return;
    };
    let _ = std::thread::Builder::new().name("derive".into()).spawn(move || {
        if delay > 0 {
            std::thread::sleep(std::time::Duration::from_millis(delay as u64));
        }
        debounce().woke();
        run_now(&*host);
    });
}

struct Stats {
    games: usize,
    play_days: usize,
    lifetime: usize,
    sessions: usize,
    read_ms: i64,
    derive_ms: i64,
    write_ms: i64,
}

fn derive_now(host: &dyn Host, force: bool) {
    debounce().started(host.elapsed_ms());
    let started = host.now().iso();
    let cpu0 = host.cpu_ms();
    let (error, count) = match rebuild(host, force) {
        Ok(None) => return,
        Ok(Some(s)) => {
            let cpu = host.cpu_ms() - cpu0;
            journal::log(&format!(
                "derive: {} games, {} play days, {} lifetime, {} sessions (read {}, derive {}, write {} ms), cpu {cpu} ms",
                s.games, s.play_days, s.lifetime, s.sessions, s.read_ms, s.derive_ms, s.write_ms
            ));
            (None, Some(s.play_days))
        }
        // `e.javaClass.simpleName`: SQLite failures as on the JVM; the message stays out of the record.
        Err(playd_db::Error::Sqlite(_)) => (Some("SQLiteException"), None),
        Err(_) => (Some("Exception"), None),
    };
    if let Some(e) = error {
        journal::log(&format!("derive failed: {e}"));
    }
    let cpu = host.cpu_ms() - cpu0;
    let finished = host.now().iso();
    // As Kotlin's recordRun: a failure to record a run is dropped.
    let _ = host
        .db()
        .write(|tx| record_run(tx, "derive", &started, &finished, error, count, Some(cpu)));
}

/// `rebuild`: `None` when the derived tables already match the observations (and `force` is off).
fn rebuild(host: &dyn Host, force: bool) -> playd_db::Result<Option<Stats>> {
    let db = host.db();
    let sig = zone::signature(&db.read(tables::signature)?, &host.zone());
    if !force && db.read(tables::derived_signature)?.as_ref() == Some(&sig) {
        return Ok(None);
    }
    let t0 = host.elapsed_ms();
    let rows = db.read(tables::read_derive_input)?;
    let t1 = host.elapsed_ms();
    let result = derive::run(&rows, &mut |m| journal::log(&format!("derive: {m}")), &host.zone());
    let t2 = host.elapsed_ms();
    db.write(|tx| tables::replace_derived(tx, &result, &sig))?;
    let t3 = host.elapsed_ms();
    Ok(Some(Stats {
        games: result.games.len(),
        play_days: result.play_days.len(),
        lifetime: result.lifetime.len(),
        sessions: result.sessions.len(),
        read_ms: t1 - t0,
        derive_ms: t2 - t1,
        write_ms: t3 - t2,
    }))
}

/// `StoryRunner.run`: one writer at a time; a failure is logged by kind and dropped.
pub fn story_run(host: &dyn Host, budget_ms: Option<i64>, only: Option<i32>) {
    let _story = lock(&STORY_LOCK);
    let cpu0 = host.cpu_ms();
    let r = host
        .db()
        .write(|tx| story_results::recompute(&mut DbStoryStore::new(tx), &mut || host.elapsed_ms(), budget_ms, only));
    match r {
        Ok(s) if s.stale > 0 || s.removed > 0 => {
            let cpu = host.cpu_ms() - cpu0;
            let deferred = if s.deferred > 0 {
                format!(", {} deferred to the next run", s.deferred)
            } else {
                String::new()
            };
            journal::log(&format!(
                "story: {} of {} stale game(s) classified ({} games{deferred}), {} ms, cpu {cpu} ms",
                s.computed, s.stale, s.games, s.ms
            ));
        }
        Ok(_) => {}
        Err(playd_db::Error::Sqlite(_)) => journal::log("story failed: SQLiteException"),
        Err(_) => journal::log("story failed: Exception"),
    }
}

/// `StoryRunner.forGame`: after a decision is stored, just that game, no time limit.
pub fn story_for_game(host: &dyn Host, game_id: i32) {
    story_run(host, None, Some(game_id));
}
