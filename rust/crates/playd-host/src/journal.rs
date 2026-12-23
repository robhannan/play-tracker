//! `Journal` (`Host.kt`) and the server's `StdoutJournal` (`ServerHost.kt`; WP16 R5a): the log. Process-wide, as in
//! Kotlin: the platform installs a sink at start; until then lines go nowhere (the test hosts install none).
//! Never pass a secret, code, token or request target in.
use playd_core::zone::{Instant, Zone};
use std::collections::VecDeque;
use std::io::Write;
use std::sync::{Mutex, PoisonError, RwLock};

type Sink = Box<dyn Fn(&str) + Send + Sync>;

static SINK: RwLock<Option<Sink>> = RwLock::new(None);

/// `Journal.log`.
pub fn log(msg: &str) {
    if let Some(sink) = SINK.read().unwrap_or_else(PoisonError::into_inner).as_ref() {
        sink(msg)
    }
}

/// `Journal.sink = …`.
pub fn set_sink(sink: impl Fn(&str) + Send + Sync + 'static) {
    *SINK.write().unwrap_or_else(PoisonError::into_inner) = Some(Box::new(sink));
}

/// `StdoutJournal.KEEP`: the lines Settings shows.
pub const KEEP: usize = 40;

/// `StdoutJournal`: standard output (what `docker logs` shows), one line each with the time in the machine's zone
/// (`yyyy-MM-dd HH:mm:ss`), and the last [`KEEP`] lines for Settings.
pub struct StdoutJournal {
    zone: Zone,
    clock: Box<dyn Fn() -> Instant + Send + Sync>,
    recent: Mutex<VecDeque<String>>,
}

impl StdoutJournal {
    pub fn new(zone: Zone, clock: impl Fn() -> Instant + Send + Sync + 'static) -> StdoutJournal {
        StdoutJournal {
            zone,
            clock: Box::new(clock),
            recent: Mutex::new(VecDeque::new()),
        }
    }

    /// The line as written: the local time, a space, the message.
    pub fn line(&self, msg: &str) -> String {
        format!("{} {msg}", stamp(&self.zone, (self.clock)()))
    }

    /// `log`: print, flush and keep. A failed write to standard output is ignored (`println` on the JVM does not throw).
    pub fn log(&self, msg: &str) {
        let line = self.line(msg);
        let mut recent = self.recent.lock().unwrap_or_else(PoisonError::into_inner);
        let mut out = std::io::stdout().lock();
        let _ = writeln!(out, "{line}");
        let _ = out.flush();
        recent.push_back(line);
        while recent.len() > KEEP {
            recent.pop_front();
        }
    }

    /// `recent`: oldest first.
    pub fn recent(&self) -> Vec<String> {
        self.recent
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .iter()
            .cloned()
            .collect()
    }
}

/// The machine's zone (`ZoneId.systemDefault()`): `TZ` when it names a region (or `UTC`), else UTC. The image has no
/// zoneinfo and a container without `TZ` runs in UTC, as the JVM does there; on a Mac without `TZ` this is UTC where the
/// JVM would read `/etc/localtime`.
pub fn machine_zone() -> Zone {
    std::env::var("TZ")
        .ok()
        .and_then(|tz| Zone::parse(Some(tz.trim_start_matches(':'))))
        .unwrap_or_else(Zone::utc)
}

/// `yyyy-MM-dd HH:mm:ss` in `zone`.
pub fn stamp(zone: &Zone, at: Instant) -> String {
    let offset = i64::from(zone.offset_seconds(at.second));
    let local = at.second + offset;
    let day = local.div_euclid(86_400);
    let secs = local.rem_euclid(86_400);
    let (y, m, d) = playd_core::zone::civil_from_days(day);
    format!(
        "{y:04}-{m:02}-{d:02} {:02}:{:02}:{:02}",
        secs / 3600,
        secs / 60 % 60,
        secs % 60
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_the_last_forty_lines_with_local_times() {
        let j = StdoutJournal::new(Zone::region("Europe/London").unwrap(), || {
            Instant::parse("2026-07-01T12:34:56Z").unwrap()
        });
        for i in 0..45 {
            j.log(&format!("line {i}"));
        }
        let r = j.recent();
        assert_eq!(r.len(), KEEP);
        assert_eq!(r[0], "2026-07-01 13:34:56 line 5");
        assert_eq!(r[39], "2026-07-01 13:34:56 line 44");
        assert_eq!(
            stamp(&Zone::utc(), Instant::parse("1969-12-31T23:59:59Z").unwrap()),
            "1969-12-31 23:59:59"
        );
    }
}
