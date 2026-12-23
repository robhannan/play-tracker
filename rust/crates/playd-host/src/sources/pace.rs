//! The spacing the PSN, Nintendo and Xbox sources keep between their own requests (`lastRequestAt` + `GAP_MS`, then
//! `Thread.sleep`), behind a seam so tests run on a fake clock.
//!
//! Kotlin's sources space requests themselves (their requests leave `minSpacingMs` at 0), so the Rust ones do too: the
//! requests stay byte-for-byte the Kotlin ones and the gap is the source's, not the client's per-host table.
use crate::collect::{CollectError, SourceContext};
use playd_core::http::{HttpRequest, HttpResult};
use std::sync::{Arc, OnceLock};

/// Milliseconds on a clock that only goes forward (`System.currentTimeMillis()` in Kotlin; only differences are used).
pub type NowMs = Arc<dyn Fn() -> i64 + Send + Sync>;
/// Sleeps the given milliseconds, waking early when the flag says so; false when it was cut short (Kotlin's
/// `InterruptedException` from `Thread.sleep`).
pub type Sleep = Arc<dyn Fn(i64, &crate::http_client::Cancel) -> bool + Send + Sync>;

/// The clock and sleep a source spaces its requests with.
#[derive(Clone)]
pub struct Pace {
    pub now_ms: NowMs,
    pub sleep: Sleep,
}

impl Pace {
    /// The real one: a monotonic clock and the cancel flag's sleep.
    pub fn real() -> Pace {
        static START: OnceLock<std::time::Instant> = OnceLock::new();
        let start = *START.get_or_init(std::time::Instant::now);
        Pace {
            now_ms: Arc::new(move || start.elapsed().as_millis() as i64),
            sleep: Arc::new(|ms, cancel| cancel.sleep(ms.max(0) as u64)),
        }
    }
}

/// `call` of `PsnSource`, `NintendoSource` and `XboxSource`: one request at least `gap_ms` after the previous one.
pub struct Spacer {
    pace: Pace,
    gap_ms: i64,
    /// `lastRequestAt`; `None` before the first request (Kotlin's 0, which never waits).
    last: Option<i64>,
}

impl Spacer {
    pub fn new(pace: Pace, gap_ms: i64) -> Spacer {
        Spacer {
            pace,
            gap_ms,
            last: None,
        }
    }

    pub fn now_ms(&self) -> i64 {
        (self.pace.now_ms)()
    }

    pub fn call(&mut self, ctx: &mut SourceContext, req: &HttpRequest) -> Result<HttpResult, CollectError> {
        if let Some(last) = self.last {
            let wait = last + self.gap_ms - self.now_ms();
            if wait > 0 && !(self.pace.sleep)(wait, &ctx.cancel_flag()) {
                return Err(CollectError::Unexpected("InterruptedException".into()));
            }
        }
        let r = ctx.http.request(req);
        self.last = Some(self.now_ms());
        Ok(r)
    }
}
