//! `DeriveRunner.runNow` and `StoryRunner.run` (WP16 R4c): the synchronous rebuild a report decision runs inside its
//! request, and the story recompute for one game. The debounced `DeriveRunner.request` and the collect job are not here.
use crate::Host;
use playd_core::{ach::story_results, derive, zone};
use playd_db::{derive as tables, receiver::record_run, story::DbStoryStore};
use std::sync::{Mutex, MutexGuard, PoisonError};

/// `StoryRunner.JOB_BUDGET_MS`.
pub const JOB_BUDGET_MS: i64 = 2_500;

static RUN_LOCK: Mutex<()> = Mutex::new(());
static STORY_LOCK: Mutex<()> = Mutex::new(());

pub(crate) fn lock(m: &Mutex<()>) -> MutexGuard<'_, ()> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

/// `runNow`: derive when the observations it reads changed, then the story results whether or not derive had anything
/// to do. Failures are recorded and logged, never returned.
pub fn run_now(host: &dyn Host) {
    let _run = lock(&RUN_LOCK);
    derive_now(host);
    story_run(host, Some(JOB_BUDGET_MS), None);
}

fn derive_now(host: &dyn Host) {
    let started = host.now().iso();
    let cpu0 = host.cpu_ms();
    let (error, count) = match rebuild(host) {
        Ok(None) => return,
        Ok(Some(play_days)) => (None, Some(play_days)),
        // `e.javaClass.simpleName`: SQLite failures as on the JVM; the message stays out of the record.
        Err(playd_db::Error::Sqlite(_)) => (Some("SQLiteException"), None),
        Err(_) => (Some("Exception"), None),
    };
    let cpu = host.cpu_ms() - cpu0;
    let finished = host.now().iso();
    // As Kotlin's recordRun: a failure to record a run is dropped.
    let _ = host
        .db()
        .write(|tx| record_run(tx, "derive", &started, &finished, error, count, Some(cpu)));
}

/// `rebuild`: `None` when the derived tables already match the observations.
fn rebuild(host: &dyn Host) -> playd_db::Result<Option<usize>> {
    let db = host.db();
    let sig = zone::signature(&db.read(tables::signature)?, &host.zone());
    if db.read(tables::derived_signature)?.as_ref() == Some(&sig) {
        return Ok(None);
    }
    let rows = db.read(tables::read_derive_input)?;
    let result = derive::run(&rows, &mut |_| {}, &host.zone());
    db.write(|tx| tables::replace_derived(tx, &result, &sig))?;
    Ok(Some(result.play_days.len()))
}

/// `StoryRunner.run`: one writer at a time; a failure is dropped (Kotlin logs its class name).
pub fn story_run(host: &dyn Host, budget_ms: Option<i64>, only: Option<i32>) {
    let _story = lock(&STORY_LOCK);
    let _ = host
        .db()
        .write(|tx| story_results::recompute(&mut DbStoryStore::new(tx), &mut || host.elapsed_ms(), budget_ms, only));
}

/// `StoryRunner.forGame`: after a decision is stored, just that game, no time limit.
pub fn story_for_game(host: &dyn Host, game_id: i32) {
    story_run(host, None, Some(game_id));
}
