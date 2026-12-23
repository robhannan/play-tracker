//! `Scheduler.kt` (WP16 R5a): when the collect run happens on the home server. One thread runs every run, so runs never
//! overlap and one that comes due during another waits for it; while idle it is asleep on one condition variable until
//! the soonest booking, with no other timer. The bookings are the SHIELD's (`CollectJob`) without the audio deferral:
//! - **hourly**, [`PERIOD_MS`] after the last run's start, kept across restarts in `collect.json`; a server that was off
//!   longer runs [`FIRST_DELAY_MS`] after it starts;
//! - **catch-up**: one run [`CATCHUP_MS`] on while the phases still have work, or after a sign-in or a saved key
//!   ([`Scheduler::book_soon`]); at most one is booked;
//! - **early run** for a console the TV saw stop ([`Scheduler::book_refresh`]): `Refresh.runAt`, replacing one already
//!   booked; a PS5 nudge, or one already booked with it, forces the PSN titles fetch in that run.
use crate::journal;
use playd_core::json::{JsonObject, OrgJson};
use playd_core::refresh::{self, Console};
use playd_core::zone::Instant;
use std::path::PathBuf;
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

pub const PERIOD_MS: i64 = 60 * 60_000;
pub const CATCHUP_MS: i64 = 10 * 60_000;
/// After a start with no recent run: long enough for the start-up derive and for a restored backup to settle.
pub const FIRST_DELAY_MS: i64 = 60_000;

/// `firstDelay`: an hour after the last run started, or [`FIRST_DELAY_MS`] if that is past, less than that away, more
/// than an hour away (the clock went back) or there was none.
pub fn first_delay(last_start: Option<Instant>, now: Instant) -> i64 {
    let Some(last) = last_start else { return FIRST_DELAY_MS };
    let wait = millis(last) + PERIOD_MS - millis(now);
    if !(FIRST_DELAY_MS..=PERIOD_MS).contains(&wait) {
        FIRST_DELAY_MS
    } else {
        wait
    }
}

fn millis(i: Instant) -> i64 {
    i.second * 1000 + i64::from(i.nano / 1_000_000)
}

fn plus_millis(i: Instant, ms: i64) -> Instant {
    let total = i64::from(i.nano) + (ms % 1000) * 1_000_000;
    Instant {
        second: i.second + ms / 1000 + total.div_euclid(1_000_000_000),
        nano: total.rem_euclid(1_000_000_000) as u32,
    }
}

/// The collect run: whether to force PSN, the catch-up booking (`waiting`, why; `None` is achievement items) and
/// whether the scheduler is stopping (Kotlin interrupts the collect thread).
pub type Run = dyn Fn(bool, &dyn Fn(i32, Option<String>), &dyn Fn() -> bool) + Send + Sync;

#[derive(Clone, Copy, Debug)]
struct Due {
    at: std::time::Instant,
    /// Submission order: ties run first come, first served, as in `ScheduledThreadPoolExecutor`.
    seq: u64,
}

#[derive(Default)]
struct Bookings {
    stopped: bool,
    seq: u64,
    hourly: Option<Due>,
    catch_up: Option<Due>,
    early: Option<Due>,
    early_forces_psn: bool,
    last_early_start: Option<Instant>,
}

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Hourly,
    CatchUp,
    Early,
}

pub struct Scheduler {
    state_file: PathBuf,
    clock: Box<dyn Fn() -> Instant + Send + Sync>,
    run: Box<Run>,
    inner: Mutex<Bookings>,
    wake: Condvar,
}

impl Scheduler {
    /// `Scheduler(stateFile, run, now)`. The thread starts here, as Kotlin's executor does; nothing runs until a booking.
    pub fn new(
        state_file: PathBuf,
        run: impl Fn(bool, &dyn Fn(i32, Option<String>), &dyn Fn() -> bool) + Send + Sync + 'static,
        clock: impl Fn() -> Instant + Send + Sync + 'static,
    ) -> Arc<Scheduler> {
        let s = Arc::new(Scheduler {
            state_file,
            clock: Box::new(clock),
            run: Box::new(run),
            inner: Mutex::new(Bookings::default()),
            wake: Condvar::new(),
        });
        let worker = s.clone();
        std::thread::Builder::new()
            .name("collect".into())
            .spawn(move || worker.work())
            .expect("the collect thread starts");
        s
    }

    fn lock(&self) -> MutexGuard<'_, Bookings> {
        self.inner.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn book(b: &mut Bookings, delay_ms: i64) -> Due {
        b.seq += 1;
        Due {
            at: std::time::Instant::now() + Duration::from_millis(delay_ms.max(0) as u64),
            seq: b.seq,
        }
    }

    /// `start`: books the first hourly run.
    pub fn start(&self) {
        let delay = first_delay(self.last_run(), (self.clock)());
        {
            let mut b = self.lock();
            b.hourly = Some(Self::book(&mut b, delay));
        }
        self.wake.notify_all();
        journal::log(&format!("collect: first run in {} min, then hourly", delay / 60_000));
    }

    /// `stop`: nothing more runs; a run in progress sees [`Scheduler::stopping`] and ends after its current step.
    pub fn stop(&self) {
        let mut b = self.lock();
        b.stopped = true;
        b.hourly = None;
        b.catch_up = None;
        b.early = None;
        drop(b);
        self.wake.notify_all();
    }

    pub fn stopping(&self) -> bool {
        self.lock().stopped
    }

    /// `bookCatchUp`: one catch-up run [`CATCHUP_MS`] from now, unless one is already waiting.
    pub fn book_catch_up(&self, waiting: i32, what: Option<String>) {
        {
            let mut b = self.lock();
            if b.catch_up.is_some() || b.stopped {
                return;
            }
            b.catch_up = Some(Self::book(&mut b, CATCHUP_MS));
        }
        self.wake.notify_all();
        let why = what.unwrap_or_else(|| format!("achievement items: {waiting} game(s) still to fetch"));
        journal::log(&format!("{why}, catch-up run in {} min", CATCHUP_MS / 60_000));
    }

    /// `bookSoon` (`Host.bookSoon`).
    pub fn book_soon(&self, why: &str) {
        self.book_catch_up(0, Some(why.to_string()))
    }

    /// `bookRefresh`: the early run at `Refresh.runAt` (never sooner than ten minutes after the last early run started),
    /// replacing one already booked; returns when it starts, or `None` once stopped (Kotlin's executor refuses then).
    pub fn book_refresh(&self, console: Console) -> Option<Instant> {
        let t = (self.clock)();
        let (at, force) = {
            let mut b = self.lock();
            let at = refresh::run_at(t, b.last_early_start);
            let waiting = b.early.is_some();
            let force = console == Console::Ps5 || (waiting && b.early_forces_psn);
            if b.stopped {
                return None;
            }
            b.early_forces_psn = force;
            b.early = Some(Self::book(&mut b, millis(at) - millis(t)));
            (at, force)
        };
        self.wake.notify_all();
        let local = journal::stamp(&journal::machine_zone(), at);
        journal::log(&format!(
            "refresh: {} stopped, early run at {}{}",
            console.wire(),
            &local[11..16],
            if force { " (PSN forced)" } else { "" }
        ));
        Some(at)
    }

    /// Whether the booked early run will force PSN (Settings does not show it; the differential test reads it).
    pub fn early_forces_psn(&self) -> bool {
        let b = self.lock();
        b.early.is_some() && b.early_forces_psn
    }

    /// `lastEarlyStart`, set when an early run starts. Settable for the differential test's table of clocks.
    pub fn set_last_early_start(&self, at: Option<Instant>) {
        self.lock().last_early_start = at;
    }

    /// `lastRun`: when the last run started (`collect.json`), for Settings.
    pub fn last_run(&self) -> Option<Instant> {
        let text = std::fs::read_to_string(&self.state_file).ok()?;
        let o: JsonObject = serde_json::from_str(&text).ok()?;
        let ms = o.opt_long_or("last_start", 0);
        (ms > 0).then(|| plus_millis(Instant::of_epoch_second(0), ms))
    }

    /// `nextRun`: the soonest booked run (hourly, catch-up or early), for Settings; `None` before [`Scheduler::start`]
    /// with nothing booked, or after [`Scheduler::stop`].
    pub fn next_run(&self) -> Option<Instant> {
        let t = (self.clock)();
        let b = self.lock();
        let due = [b.hourly, b.catch_up, b.early]
            .into_iter()
            .flatten()
            .map(|d| d.at)
            .min()?;
        let left = due.saturating_duration_since(std::time::Instant::now()).as_millis() as i64;
        Some(plus_millis(t, left))
    }

    /// `collect.json` as on the SHIELD (`deferrals` stays 0: there is no audio deferral here).
    fn save_last_start(&self, at: Instant) {
        let tmp = PathBuf::from(format!("{}.tmp", self.state_file.display()));
        let text = format!("{{\"deferrals\":0,\"last_start\":{}}}", millis(at));
        if std::fs::write(&tmp, text).is_ok() {
            let _ = std::fs::rename(&tmp, &self.state_file);
        }
    }

    fn work(self: Arc<Self>) {
        loop {
            let mut b = self.lock();
            let next = loop {
                if b.stopped {
                    return;
                }
                let soonest = [
                    (Kind::Hourly, b.hourly),
                    (Kind::CatchUp, b.catch_up),
                    (Kind::Early, b.early),
                ]
                .into_iter()
                .filter_map(|(k, d)| d.map(|d| (k, d)))
                .min_by_key(|(_, d)| (d.at, d.seq));
                match soonest {
                    None => b = self.wake.wait(b).unwrap_or_else(PoisonError::into_inner),
                    Some((kind, due)) => {
                        let now = std::time::Instant::now();
                        if now >= due.at {
                            break kind;
                        }
                        b = self
                            .wake
                            .wait_timeout(b, due.at - now)
                            .unwrap_or_else(PoisonError::into_inner)
                            .0;
                    }
                }
            };
            let psn = match next {
                Kind::Hourly => {
                    b.hourly = Some(Self::book(&mut b, PERIOD_MS));
                    false
                }
                Kind::CatchUp => {
                    b.catch_up = None;
                    false
                }
                Kind::Early => {
                    b.early = None;
                    let psn = std::mem::take(&mut b.early_forces_psn);
                    b.last_early_start = Some((self.clock)());
                    psn
                }
            };
            drop(b);
            self.collect(psn);
        }
    }

    fn collect(&self, psn: bool) {
        self.save_last_start((self.clock)());
        let catch_up = |waiting: i32, what: Option<String>| self.book_catch_up(waiting, what);
        let stopping = || self.stopping();
        let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| (self.run)(psn, &catch_up, &stopping)));
        if r.is_err() {
            journal::log("collect run failed: RuntimeException");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn at(s: &str) -> Instant {
        Instant::parse(s).unwrap()
    }

    fn temp(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("playd-sched-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        std::fs::create_dir_all(&d).unwrap();
        d.join("collect.json")
    }

    // ServerPartsTest.
    #[test]
    fn the_first_run_is_an_hour_after_the_last_one_or_soon_after_start() {
        let now = at("2026-12-22T12:00:00Z");
        assert_eq!(first_delay(None, now), FIRST_DELAY_MS);
        assert_eq!(first_delay(Some(at("2026-12-22T11:40:00Z")), now), 40 * 60_000);
        assert_eq!(
            first_delay(Some(at("2026-12-22T07:00:00Z")), now),
            FIRST_DELAY_MS,
            "overdue"
        );
        assert_eq!(
            first_delay(Some(at("2026-12-22T11:00:10Z")), now),
            FIRST_DELAY_MS,
            "due within the first minute"
        );
        assert_eq!(
            first_delay(Some(at("2026-12-22T15:00:00Z")), now),
            FIRST_DELAY_MS,
            "clock went back"
        );
    }

    #[test]
    fn an_early_run_is_booked_once_and_a_ps5_nudge_forces_psn() {
        let runs = Arc::new(AtomicUsize::new(0));
        let r = runs.clone();
        let now = at("2026-12-22T12:00:00Z");
        let s = Scheduler::new(
            temp("early"),
            move |_, _, _| {
                r.fetch_add(1, Ordering::SeqCst);
            },
            move || now,
        );
        assert_eq!(s.book_refresh(Console::Xbox), Some(at("2026-12-22T12:03:00Z")));
        assert!(!s.early_forces_psn());
        s.book_refresh(Console::Ps5);
        assert!(s.early_forces_psn());
        s.book_refresh(Console::Switch);
        assert!(s.early_forces_psn(), "a booked PS5 nudge keeps forcing");
        s.set_last_early_start(Some(at("2026-12-22T11:58:00Z")));
        assert_eq!(s.book_refresh(Console::Switch), Some(at("2026-12-22T12:08:00Z")));
        s.stop();
        assert_eq!(s.book_refresh(Console::Ps5), None);
        assert_eq!(runs.load(Ordering::SeqCst), 0, "none run yet (3 minutes on)");
    }

    #[test]
    fn settings_sees_the_last_and_next_run() {
        let now = at("2026-12-22T12:00:00Z");
        let state = temp("settings");
        std::fs::write(
            &state,
            format!("{{\"last_start\":{}}}", millis(at("2026-12-22T11:40:00Z"))),
        )
        .unwrap();
        let s = Scheduler::new(state, |_, _, _| {}, move || now);
        assert_eq!(s.next_run(), None, "nothing booked before start");
        assert_eq!(s.last_run(), Some(at("2026-12-22T11:40:00Z")));
        s.start();
        let next = s.next_run().unwrap();
        assert!(millis(next) - millis(now) > 39 * 60_000 && millis(next) - millis(now) <= 40 * 60_000);
        s.book_refresh(Console::Xbox);
        assert!(s.next_run().unwrap() <= at("2026-12-22T12:03:00Z"));
        s.book_soon("a test");
        s.stop();
        assert_eq!(s.next_run(), None);
    }

    #[test]
    fn due_runs_happen_on_the_one_thread_in_order_and_record_their_start() {
        let state = temp("runs");
        let seen = Arc::new(Mutex::new(Vec::new()));
        let log = seen.clone();
        let s = Scheduler::new(
            state.clone(),
            move |psn, catch_up, _| {
                let mut l = log.lock().unwrap();
                l.push(psn);
                if l.len() == 1 {
                    // A run books its catch-up; only one is ever waiting.
                    catch_up(3, None);
                    catch_up(4, None);
                }
            },
            || Instant::parse("2026-12-22T12:00:00Z").unwrap(),
        );
        // Book directly with no delay, as the test cannot wait minutes.
        {
            let mut b = s.lock();
            b.early_forces_psn = true;
            b.early = Some(Scheduler::book(&mut b, 0));
        }
        s.wake.notify_all();
        let deadline = std::time::Instant::now() + Duration::from_secs(5);
        while seen.lock().unwrap().is_empty() && std::time::Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(*seen.lock().unwrap(), vec![true]);
        assert!(s.lock().catch_up.is_some());
        assert_eq!(s.lock().last_early_start, Some(at("2026-12-22T12:00:00Z")));
        assert_eq!(s.last_run(), Some(at("2026-12-22T12:00:00Z")));
        s.stop();
    }
}
