//! `core/derive/Debounce.kt`: "at most one derive run a minute" with no timer; the caller supplies the clock (milliseconds).

use std::sync::{Mutex, PoisonError};

/// [`Debounce::request`] says how long to wait before running (0: now), or `None` when a run is already waiting and will
/// pick this request up too (it reads the database when it starts). [`Debounce::started`] records a run starting, whoever
/// triggered it, so the minute is counted from the latest start. Thread-safe, as the Kotlin class's `@Synchronized`.
#[derive(Debug)]
pub struct Debounce {
    min_gap_ms: i64,
    state: Mutex<State>,
}

#[derive(Debug, Default)]
struct State {
    last_start: Option<i64>,
    waiting: bool,
}

impl Debounce {
    pub fn new(min_gap_ms: i64) -> Debounce {
        Debounce {
            min_gap_ms,
            state: Mutex::default(),
        }
    }

    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub fn request(&self, now: i64) -> Option<i64> {
        let mut s = self.state();
        if s.waiting {
            return None;
        }
        s.waiting = true;
        let Some(last) = s.last_start else { return Some(0) };
        Some((last + self.min_gap_ms - now).clamp(0, self.min_gap_ms))
    }

    /// The waiting run is about to start (new requests after this schedule another).
    pub fn woke(&self) {
        self.state().waiting = false;
    }

    pub fn started(&self, now: i64) {
        self.state().last_start = Some(now);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn first_request_runs_at_once_then_one_per_minute() {
        let d = Debounce::new(60_000);
        assert_eq!(d.request(1_000), Some(0)); // nothing has run: now
        d.woke();
        d.started(1_000);
        assert_eq!(d.request(10_000), Some(51_000)); // 9 s later: wait out the rest of the minute
        assert_eq!(d.request(20_000), None); // joins the waiting run
        assert_eq!(d.request(30_000), None);
        d.woke();
        d.started(61_000);
        assert_eq!(d.request(61_000), Some(60_000)); // the next one is a minute after that start
        d.woke();
        d.started(125_000);
        assert_eq!(d.request(190_000), Some(0)); // over a minute since the last start: now
    }

    #[test]
    fn a_run_started_by_the_job_delays_the_next_receiver_request() {
        let d = Debounce::new(60_000);
        d.started(5_000);
        assert_eq!(d.request(30_000), Some(35_000));
    }
}
