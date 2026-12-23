//! The [`Planner`] over the shared crate `rust/crates/playd-3ds` (WP17 S3b): the same play-time rules, names and
//! observations as `tools/import-3ds` on the Mac.
//!
//! The position kept in the app's state is the shared crate's `sent_through`: the last day already sent, as
//! `YYYY-MM-DD`. The whole plan is recomputed from the whole history every time and only the days after that date go
//! out ([`playd_3ds::upload::pending`]); a date survives the ring wrapping, which an event index would not. The history's
//! last day is never sent (it may not be over), so a day goes out once, complete: the receiver keeps the first row of a
//! dedupe key and drops any later one, whatever its minutes.
//!
//! Titles with no name in the console's cache (homebrew, mostly) are sent with `"title":null`, never left out: with a
//! date position a day left out would never be sent. Playd shows their title id, and the user can hide them there.

use playd_3ds::Date;
#[cfg(not(target_os = "horizon"))]
use playd_3ds::Error;
#[cfg(not(target_os = "horizon"))]
use playd_3ds::container::{diff_data, extdata_files, play_history_file};
use playd_3ds::history::{self, Event};
use playd_3ds::names::{Names, console_names};
use playd_3ds::observations;
use playd_3ds::upload::{self, Clock, Pending};

use crate::clock::Now;
use crate::flow::{History, NameCache, Plan, Planner};

/// Observations per request on the console (httpc's POST size limit is unknown; 200 rows are about 60 KB). The Mac
/// tool keeps the crate's [`observations::CHUNK`].
pub const BATCH: usize = 200;

/// The planner the app uses.
pub struct Shared;

/// The saved position as a date. Anything else (there is no older format in use) counts as "nothing sent yet": a
/// resend only meets duplicates.
fn sent_through(position: Option<&str>) -> Option<Date> {
    position.and_then(Date::parse)
}

fn events(history: &History) -> Result<Vec<Event>, String> {
    history::entries(&history.entries).map_err(|e| format!("Couldn't read the play history: {e}"))
}

/// The days to send, or the message when the clock blocks the upload.
fn pending(history: &History, position: Option<&str>) -> Result<Pending, String> {
    let plan = history::plan(&events(history)?);
    let p = upload::pending(&plan, sent_through(position));
    let last = plan.last_date.map_or("?".into(), |d| d.to_string());
    match p.clock {
        Clock::Ok => Ok(p),
        Clock::BeforeLaunch => Err(format!(
            "The play history ends on {last}, before the 3DS existed: the clock was reset. Set the date and time in \
             System Settings, then upload again. Nothing was sent."
        )),
        Clock::Behind => Err(format!(
            "The play history ends on {last}, but days up to {} are already sent: the clock went back. Set the date \
             and time in System Settings, then upload again. Nothing was sent.",
            position.unwrap_or("?")
        )),
    }
}

impl Planner for Shared {
    fn pending_days(&self, history: &History, position: Option<&str>, _now: Now) -> Result<usize, String> {
        pending(history, position).map(|p| p.days.len())
    }

    fn plan(
        &self,
        history: &History,
        names: Option<&NameCache>,
        position: Option<&str>,
        now: Now,
    ) -> Result<Plan, String> {
        let p = pending(history, position)?;
        let (names, names_problem) = match names {
            None => (Names::new(), None),
            Some(cache) => match console_names(&cache.idbt, &cache.idb) {
                Ok(n) => (n, None),
                Err(e) => (Names::new(), Some(format!("The name cache couldn't be read ({e})"))),
            },
        };
        let import_date = now.date().to_string();
        let batches = p
            .days
            .chunks(BATCH)
            .map(|days| observations::build(days, &names, &import_date).into_bytes())
            .collect();
        let mut titles: Vec<u64> = p.days.iter().map(|d| d.tid).collect();
        titles.sort_unstable();
        titles.dedup();
        Ok(Plan {
            batches,
            new_position: p.sent_through.map(|d| d.to_string()),
            days: p.days.len(),
            titles: titles.len(),
            unnamed: titles.iter().filter(|t| !names.contains_key(t)).count(),
            names_problem,
        })
    }
}

#[cfg(not(target_os = "horizon"))]
impl History {
    /// The entries of the PTM save container (as GodMode9 copies it) or of `PlayHistory.dat`: the Mac's way in, for the
    /// host runner and the tests. The console reads them from `ptm:play`.
    pub fn from_ptm_save(file: &[u8], via: &str) -> Result<History, Error> {
        let evs = history::events(&play_history_file(file)?)?;
        Ok(History {
            entries: evs.iter().flat_map(|e| e.to_bytes()).collect(),
            via: via.into(),
        })
    }
}

#[cfg(not(target_os = "horizon"))]
impl NameCache {
    /// `/user/idbt.dat` and `/user/idb.dat` out of the extdata folder `f000000b` (`file(n)` is DIFF file `n`), as the
    /// console's FS gives them: the Mac's way in, for the host runner and the tests.
    pub fn from_extdata(mut file: impl FnMut(u32) -> Option<Vec<u8>>) -> Result<NameCache, Error> {
        let mut read = |n: u32| match file(n) {
            Some(f) => diff_data(&f),
            None => Err(Error::MissingFile(n)),
        };
        let files = extdata_files(&read(1)?)?;
        let (Some(&idb), Some(&idbt)) = (files.get("/user/idb.dat"), files.get("/user/idbt.dat")) else {
            return Err(Error::NoNameCache);
        };
        Ok(NameCache {
            idbt: read(idbt)?,
            idb: read(idb)?,
        })
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::clock::{Date as Day, days_since_2000};
    use std::path::{Path, PathBuf};

    fn golden() -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../../rust/golden/3ds")
    }

    /// The made-up history of rust/golden/3ds (10 game days from 2012-06-01 to 2014-12-31, the last day 2015-01-01;
    /// one unnamed homebrew title on 2012-06-03).
    pub fn golden_history() -> History {
        History::from_ptm_save(
            &std::fs::read(golden().join("input/ptm-00010022.disa")).unwrap(),
            "golden",
        )
        .unwrap()
    }

    pub fn golden_names() -> NameCache {
        let dir = golden().join("input/f000000b/00000000");
        NameCache::from_extdata(|n| std::fs::read(dir.join(format!("{n:08x}"))).ok()).unwrap()
    }

    pub fn at(y: i32, m: u32, d: u32) -> Now {
        Now {
            minutes_since_2000: days_since_2000(Day { y, m, d }) * 1440 + 600,
        }
    }

    /// The JSON objects of a batch, as text (split on the top-level `},{`; the made-up names hold no `},{`).
    fn rows(batch: &[u8]) -> Vec<String> {
        let s = std::str::from_utf8(batch).unwrap();
        let inner = s.strip_prefix("[{").unwrap().strip_suffix("}]").unwrap();
        inner.split("},{").map(|r| format!("{{{r}}}")).collect()
    }

    /// Game launches and closes on consecutive days from 2020-01-01, `n` days, then one event on the day after.
    pub fn long_history(n: u32) -> History {
        let first = Date::from_ymd(2020, 1, 1).unwrap().days() * 1440;
        let ev = |tid: u64, minute: u32, kind: u8| Event { tid, minute, kind }.to_bytes();
        let mut entries = Vec::new();
        for day in 0..n {
            entries.extend(ev(0x0004_0000_0001_2300, first + day * 1440 + 600, 0));
            entries.extend(ev(0x0004_0000_0001_2300, first + day * 1440 + 630, 1));
        }
        entries.extend(ev(0x0004_0000_0001_2300, first + n * 1440 + 600, 0));
        History {
            entries,
            via: "made up".into(),
        }
    }

    #[test]
    fn the_first_upload_sends_every_complete_day_unnamed_titles_as_null() {
        let plan = Shared
            .plan(&golden_history(), Some(&golden_names()), None, at(2026, 12, 23))
            .unwrap();
        assert_eq!((plan.days, plan.titles, plan.unnamed), (10, 5, 1));
        assert_eq!(plan.new_position.as_deref(), Some("2014-12-31"));
        assert_eq!(plan.names_problem, None);
        assert_eq!(plan.batches.len(), 1);
        let rows = rows(&plan.batches[0]);
        assert_eq!(rows.len(), 10);
        let unnamed: Vec<_> = rows.iter().filter(|r| r.contains("\"title\":null")).collect();
        assert_eq!(unnamed.len(), 1);
        assert!(unnamed[0].contains("\"dedupe_key\":\"import:3ds:00040000000f8000:2012-06-03\""));
        // The named rows are exactly what tools/import-3ds sends (the golden file was written on 2026-12-23).
        let expected = std::fs::read_to_string(golden().join("expected/observations.json")).unwrap();
        let named: Vec<_> = rows.iter().filter(|r| !r.contains("\"title\":null")).cloned().collect();
        assert_eq!(format!("[{}]", named.join(",")), expected.trim());
    }

    #[test]
    fn later_uploads_send_only_days_after_the_position() {
        let (h, n) = (golden_history(), golden_names());
        let plan = Shared.plan(&h, Some(&n), Some("2013-02-10"), at(2026, 12, 23)).unwrap();
        assert_eq!(plan.days, 4, "2013-02-11 and 2014-12-31, two games each");
        assert_eq!(plan.new_position.as_deref(), Some("2014-12-31"));
        let plan = Shared.plan(&h, Some(&n), Some("2014-12-31"), at(2026, 12, 23)).unwrap();
        assert_eq!((plan.days, plan.batches.len()), (0, 0));
        assert_eq!(plan.new_position.as_deref(), Some("2014-12-31"));
        assert_eq!(Shared.pending_days(&h, Some("2014-12-31"), at(2026, 12, 23)), Ok(0));
        assert_eq!(Shared.pending_days(&h, None, at(2026, 12, 23)), Ok(10));
    }

    #[test]
    fn requests_hold_at_most_200_observations() {
        let plan = Shared.plan(&long_history(450), None, None, at(2026, 12, 23)).unwrap();
        let sizes: Vec<_> = plan.batches.iter().map(|b| rows(b).len()).collect();
        assert_eq!(sizes, [200, 200, 50]);
        assert_eq!(plan.new_position.as_deref(), Some("2021-03-25"));
        assert!(plan.batches.iter().all(|b| b.len() < 64 * 1024));
    }

    #[test]
    fn a_wrong_clock_blocks_the_upload() {
        let ev = |minute: u32, kind: u8| {
            Event {
                tid: 0x0004_0000_0001_2300,
                minute,
                kind,
            }
            .to_bytes()
        };
        // A reset clock: the history ends on 2011-01-01.
        let reset = History {
            entries: [ev(4018 * 1440 + 600, 0), ev(4018 * 1440 + 630, 1)].concat(),
            via: "x".into(),
        };
        let e = Shared.plan(&reset, None, None, at(2026, 12, 23)).unwrap_err();
        assert!(
            e.contains("Set the date and time") && e.contains("Nothing was sent"),
            "{e}"
        );
        assert!(Shared.pending_days(&reset, None, at(2026, 12, 23)).is_err());
        // Behind: the history ends on 2015-01-01, the position says 2015-01-01 is sent.
        let e = Shared
            .plan(&golden_history(), None, Some("2015-01-01"), at(2026, 12, 23))
            .unwrap_err();
        assert!(
            e.contains("clock went back") && e.contains("Set the date and time"),
            "{e}"
        );
    }

    #[test]
    fn without_names_every_title_is_sent_as_null() {
        let plan = Shared.plan(&golden_history(), None, None, at(2026, 12, 23)).unwrap();
        assert_eq!((plan.days, plan.unnamed, plan.names_problem), (10, 5, None));
        assert_eq!(
            rows(&plan.batches[0])
                .iter()
                .filter(|r| r.contains("\"title\":null"))
                .count(),
            10
        );
        let broken = NameCache {
            idbt: vec![9, 0, 0, 0, 0, 0, 0, 0],
            idb: vec![],
        };
        let plan = Shared
            .plan(&golden_history(), Some(&broken), None, at(2026, 12, 23))
            .unwrap();
        assert_eq!((plan.days, plan.unnamed), (10, 5));
        assert!(plan.names_problem.unwrap().contains("name cache"));
    }

    #[test]
    fn an_unreadable_position_resends_everything() {
        let plan = Shared
            .plan(&golden_history(), None, Some("12345"), at(2026, 12, 23))
            .unwrap();
        assert_eq!(plan.days, 10);
    }
}
