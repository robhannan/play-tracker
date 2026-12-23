//! `Collect.kt` (WP16 R5a): one collect run. Each source in turn with a [`SOURCE_TIMEOUT_MS`] limit inside a
//! [`WALL_CAP_MS`] wall cap, then the achievement phase, derive (and story), SteamGridDB and IGDB, each only if enough of
//! the cap is left. The scheduler decides when it runs and keeps runs from overlapping.
//!
//! Extension points for R5b and R5c:
//! - a source is a [`RemoteSource`] built by [`crate::sources::enabled`]; it gets a [`SourceContext`] and its stored state;
//! - the phases are the functions in [`crate::phases`], called here with a [`Phase`].
use crate::http_client::Cancel;
use crate::{Host, derive, journal, phases};
use playd_core::ach::sink::{AchSink, PsnHandoff, XboxHandoff};
use playd_core::art::ArtSink;
use playd_core::http::Http;
use playd_core::inbox::byte_delta;
use playd_core::json::JsonObject;
use playd_core::model::SourceException;
use playd_core::refresh;
use playd_core::sources::{Diff, Secrets, psn};
use playd_core::zone::{Instant, Zone};
use playd_db::art::{get_state, upsert_art_hints};
use playd_db::collect::{RunRecord, commit_source, record};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Arc, mpsc};
use std::time::Duration;

pub const SOURCE_TIMEOUT_MS: i64 = 20_000;
pub const WALL_CAP_MS: i64 = 60_000;
/// The achievement phase runs only with more than this much of the cap left.
pub const ACH_MIN_LEFT_MS: i64 = 12_000;
/// SteamGridDB and IGDB run only with more than this much of the cap left.
pub const ART_MIN_LEFT_MS: i64 = 8_000;
/// `files/debug-force-psn` (debug only): this run fetches the PSN titles now; one-shot.
pub const DEBUG_FORCE_PSN: &str = "debug-force-psn";
/// `files/debug-force-derive` (debug only): this run rebuilds the derived tables even if nothing changed; one-shot.
pub const DEBUG_FORCE_DERIVE: &str = "debug-force-derive";

/// Why a source's run failed. [`CollectError::Source`] is a `SourceException`: its message is stored in `runs.error` and
/// shown on screen, so it never holds a secret or URL. [`CollectError::Unexpected`] is any other exception: only its
/// Java class name is stored (`JSONException`, `SQLiteException`, …).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CollectError {
    Source(String),
    Unexpected(String),
}

impl CollectError {
    fn text(&self) -> &str {
        match self {
            CollectError::Source(m) | CollectError::Unexpected(m) => m,
        }
    }
}

impl From<SourceException> for CollectError {
    fn from(e: SourceException) -> Self {
        CollectError::Source(e.0)
    }
}

/// `RemoteSource` (4.3): fetch and return new observations and the state to keep for next time. Must not touch the
/// database. Runs on its own thread; when the 20 s limit passes, [`SourceContext::is_cancelled`] turns true, the
/// client refuses further requests, and whatever the source returns later is dropped.
pub trait RemoteSource: Send {
    fn name(&self) -> &'static str;
    fn collect(&mut self, ctx: &mut SourceContext, state: Option<JsonObject>) -> Result<Diff, CollectError>;
}

/// The secrets store as the sources see it (`Secrets`: get and put), on the host's store.
pub struct HostSecrets(pub Arc<dyn Host>);

impl Secrets for HostSecrets {
    fn get(&self, key: &str) -> Option<String> {
        self.0.secrets().get(key)
    }
    fn put(&mut self, key: &str, value: &str) {
        self.0.secrets().put(key, value)
    }
}

impl HostSecrets {
    pub fn has(&self, key: &str) -> bool {
        self.0.secrets().has(key)
    }
}

/// `SourceContext` (4.3): what a source is given besides its state.
pub struct SourceContext {
    /// The run's client (shared spacing per host), cancelled with this source.
    pub http: Box<dyn Http + Send>,
    pub secrets: HostSecrets,
    /// The zone "a date" means (`LocalZone.current`; Nintendo sends it as `X-Moon-TimeZone`).
    pub zone: Zone,
    /// Artwork URLs the source saw; stored only when its own commit works.
    pub art: ArtSink,
    /// Achievement rows that came with the source's own requests (Xbox) and the PSN and Xbox hand-overs.
    pub ach: AchSink,
    clock: Arc<dyn Fn() -> Instant + Send + Sync>,
    cancel: Cancel,
}

impl SourceContext {
    pub fn new(
        http: Box<dyn Http + Send>,
        host: Arc<dyn Host>,
        clock: Arc<dyn Fn() -> Instant + Send + Sync>,
        cancel: Cancel,
    ) -> SourceContext {
        SourceContext {
            http,
            zone: host.zone(),
            secrets: HostSecrets(host),
            art: ArtSink::default(),
            ach: AchSink::default(),
            clock,
            cancel,
        }
    }
    /// `ctx.now()`.
    pub fn now(&self) -> Instant {
        (self.clock)()
    }
    /// `ctx.log`: the journal.
    pub fn log(&self, msg: &str) {
        journal::log(msg)
    }
    /// `Thread.currentThread().isInterrupted`: the 20 s limit passed (or the server is stopping).
    pub fn is_cancelled(&self) -> bool {
        self.cancel.is_cancelled()
    }
    /// The clock, for code that needs it apart from the context (EA's `Io`).
    pub fn clock(&self) -> Arc<dyn Fn() -> Instant + Send + Sync> {
        self.clock.clone()
    }
    /// The cancel flag, likewise.
    pub fn cancel_flag(&self) -> Cancel {
        self.cancel.clone()
    }
}

/// What a phase is given (`AchPhase.run`, `SgdbPhase.run`, `IgdbPhase.run`'s parameters).
pub struct Phase<'a> {
    pub host: &'a Arc<dyn Host>,
    /// The run's client, the sources' spacing included.
    pub http: &'a mut dyn Http,
    /// Bytes received so far this run (`byteDelta(rxJob0, rx)`, 0 when unknown).
    pub rx_so_far: i64,
    pub wall_left_ms: i64,
    pub now: Instant,
}

/// How a run reaches the outside: the client for each source and phase. Production gives handles of one
/// [`crate::http_client::UrlHttp`]; the differential test gives a fake.
pub type MakeHttp<'a> = &'a dyn Fn(Cancel) -> Box<dyn Http + Send>;

/// `run(c, refreshPsn, catchUp)`: [`run_with`] on the real client and sources.
pub fn run(
    host: &Arc<dyn Host>,
    refresh_psn: bool,
    catch_up: &dyn Fn(i32, Option<String>),
    stopped: &dyn Fn() -> bool,
) {
    let client = crate::http_client::UrlHttp::new();
    let make = move |c: Cancel| -> Box<dyn Http + Send> { Box::new(client.handle(c)) };
    run_with(
        host,
        refresh_psn,
        catch_up,
        stopped,
        &make,
        crate::sources::enabled(&**host),
    );
}

/// The run. `catch_up(waiting, why)` books a catch-up run about ten minutes on (`why` `None`: achievement items);
/// `stopped` is the server stopping (Kotlin's interrupt of the collect thread).
pub fn run_with(
    host: &Arc<dyn Host>,
    refresh_psn: bool,
    catch_up: &dyn Fn(i32, Option<String>),
    stopped: &dyn Fn() -> bool,
    make_http: MakeHttp<'_>,
    sources: Vec<Box<dyn RemoteSource>>,
) {
    let clock: Arc<dyn Fn() -> Instant + Send + Sync> = {
        let h = host.clone();
        Arc::new(move || h.now())
    };
    let wall_start = host.elapsed_ms();
    let rx_job0 = host.rx_bytes();
    let mut psn_handoff: Option<PsnHandoff> = None;
    let mut xbox_handoff: Option<XboxHandoff> = None;
    for source in sources {
        let name = source.name();
        let left = WALL_CAP_MS - (host.elapsed_ms() - wall_start);
        if left <= 0 {
            journal::log(&format!("60 s cap reached; {name} skipped"));
            continue;
        }
        let started = host.now();
        let cpu0 = host.cpu_ms();
        let rx0 = host.rx_bytes();
        let tx0 = host.tx_bytes();
        let cancel = Cancel::default();
        let ctx = SourceContext::new(make_http(cancel.clone()), host.clone(), clock.clone(), cancel.clone());
        let (result, ctx) = run_source(host, source, ctx, refresh_psn, left, &cancel);
        let (ok, error, count) = match result {
            Ok(stored) => (true, None, Some(stored as i64)),
            Err(e) => (false, Some(e.text().to_string()), None),
        };
        // What the source saw besides its observations is kept only when its own commit worked.
        if let Some(mut ctx) = ctx {
            let rows = ctx.ach.drain_rows();
            if ok
                && !rows.is_empty()
                && let Err(what) = phases::commit_ach_rows(&**host, &rows)
            {
                journal::log(&format!("achievements not stored: {what}"));
            }
            if ok {
                if let Some(p) = ctx.ach.psn.take() {
                    psn_handoff = Some(p);
                }
                if let Some(x) = ctx.ach.xbox.take() {
                    xbox_handoff = Some(x);
                }
            }
            let hints = ctx.art.drain();
            if ok
                && !hints.is_empty()
                && let Err(e) = host.db().write(|tx| upsert_art_hints(tx, &hints))
            {
                journal::log(&format!("art hints not stored: {}", class(&e)));
            }
        }
        if !ok && name == psn::SOURCE {
            psn_handoff = None;
        }
        if !ok && name == "xbox" {
            xbox_handoff = None;
        }
        let cpu = host.cpu_ms() - cpu0;
        let rx = byte_delta(rx0, host.rx_bytes());
        let tx = byte_delta(tx0, host.tx_bytes());
        let finished = host.now().iso();
        let _ = host.db().write(|t| {
            record(
                t,
                &RunRecord {
                    source: name,
                    started_at: &started.iso(),
                    finished_at: &finished,
                    ok,
                    error: error.as_deref(),
                    count,
                    cpu_ms: Some(cpu),
                    rx_bytes: rx,
                    tx_bytes: tx,
                },
            )
        });
        match &error {
            None => journal::log(&format!("{name}: ok, {} new, cpu {cpu} ms", count.unwrap_or(0))),
            Some(e) => journal::log(&format!("{name}: failed ({e}), cpu {cpu} ms")),
        }
        if stopped() {
            break;
        }
    }
    let rx_so_far = || byte_delta(rx_job0, host.rx_bytes()).unwrap_or(0);
    let mut http = make_http(Cancel::default());
    // Achievements and trophies next: their requests count in this run's network total, so they come before artwork.
    if !stopped() {
        let left = WALL_CAP_MS - (host.elapsed_ms() - wall_start);
        if left > ACH_MIN_LEFT_MS {
            let mut p = Phase {
                host,
                http: &mut *http,
                rx_so_far: rx_so_far(),
                wall_left_ms: left,
                now: host.now(),
            };
            match phases::achievements(&mut p, psn_handoff.take(), xbox_handoff.take()) {
                Ok(waiting) if waiting > 0 => catch_up(waiting, None),
                Ok(_) => {}
                Err(what) => journal::log(&format!("achievements failed: {what}")),
            }
        }
    }
    let force = host.debug() && take_flag(&**host, DEBUG_FORCE_DERIVE);
    if !stopped() {
        derive::run_now_forced(&**host, force);
    }
    // Then SteamGridDB: artwork addresses for the games played most recently.
    if !stopped() {
        let left = WALL_CAP_MS - (host.elapsed_ms() - wall_start);
        if left > ART_MIN_LEFT_MS {
            let mut p = Phase {
                host,
                http: &mut *http,
                rx_so_far: rx_so_far(),
                wall_left_ms: left,
                now: host.now(),
            };
            if let Err(what) = phases::sgdb(&mut p) {
                journal::log(&format!("steamgriddb failed: {what}"));
            }
        }
    }
    // Then IGDB: game details for the library; details still to fetch book a catch-up run, not an hourly wait.
    if !stopped() {
        let left = WALL_CAP_MS - (host.elapsed_ms() - wall_start);
        if left > ART_MIN_LEFT_MS {
            let mut p = Phase {
                host,
                http: &mut *http,
                rx_so_far: rx_so_far(),
                wall_left_ms: left,
                now: host.now(),
            };
            match phases::igdb(&mut p) {
                Ok(due) if due > 0 => catch_up(due, Some(format!("igdb details: {due} game(s) still to fetch"))),
                Ok(_) => {}
                Err(what) => journal::log(&format!("igdb failed: {what}")),
            }
        }
    }
}

/// One source on its own thread: the stored state (PSN forced when asked), the call within the time left, then the
/// commit. Returns the stored count or the error, and the context when the source finished in time.
fn run_source(
    host: &Arc<dyn Host>,
    mut source: Box<dyn RemoteSource>,
    mut ctx: SourceContext,
    refresh_psn: bool,
    left: i64,
    cancel: &Cancel,
) -> (Result<usize, CollectError>, Option<SourceContext>) {
    let name = source.name();
    let debug_psn = name == psn::SOURCE && host.debug() && take_flag(&**host, DEBUG_FORCE_PSN);
    let stored = match host.db().read(|c| get_state(c, name)) {
        Ok(s) => s,
        Err(e) => return (Err(CollectError::Unexpected(class(&e).into())), Some(ctx)),
    };
    let force_psn =
        debug_psn || (name == psn::SOURCE && refresh_psn && refresh::force_psn(stored.as_ref(), host.now()));
    let state = if force_psn {
        Some(psn::with_force_next(stored.as_ref()))
    } else {
        stored
    };
    let (tx, rx) = mpsc::channel();
    let spawned = std::thread::Builder::new()
        .name(format!("source-{name}"))
        .spawn(move || {
            let r = catch_unwind(AssertUnwindSafe(|| source.collect(&mut ctx, state)));
            let r = r.unwrap_or_else(|_| Err(CollectError::Unexpected("RuntimeException".into())));
            let _ = tx.send((r, ctx));
        });
    if spawned.is_err() {
        return (Err(CollectError::Unexpected("OutOfMemoryError".into())), None);
    }
    let wait = SOURCE_TIMEOUT_MS.min(left).max(0) as u64;
    match rx.recv_timeout(Duration::from_millis(wait)) {
        Ok((Ok((obs, new_state)), ctx)) => {
            let r = host
                .db()
                .write(|t| commit_source(t, name, &obs, &new_state))
                .map(|r| r.stored)
                .map_err(|e| CollectError::Unexpected(class(&e).into()));
            (r, Some(ctx))
        }
        Ok((Err(e), ctx)) => (Err(e), Some(ctx)),
        Err(mpsc::RecvTimeoutError::Timeout) => {
            cancel.cancel();
            (Err(CollectError::Source("timed out".into())), None)
        }
        Err(mpsc::RecvTimeoutError::Disconnected) => (Err(CollectError::Unexpected("RuntimeException".into())), None),
    }
}

/// A debug flag file in the host's files directory: true when it was there (and it is removed: one-shot).
fn take_flag(host: &dyn Host, name: &str) -> bool {
    let Some(dir) = host.files_dir() else { return false };
    let f = dir.join(name);
    let there = f.exists();
    if there {
        let _ = std::fs::remove_file(f);
    }
    there
}

/// The Java class name a database failure has on the JVM server.
fn class(e: &playd_db::Error) -> &'static str {
    match e {
        playd_db::Error::Sqlite(_) => "SQLiteException",
        _ => "Exception",
    }
}
