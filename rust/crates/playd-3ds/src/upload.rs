//! Uploads after the first: what to send, and what to remember once the receiver has taken it.
//!
//! The uploader keeps one value between runs, the last day already sent (`sent_through`), and recomputes the whole plan
//! from the whole history every time: a day's time can depend on events from the day before (a game left running over
//! midnight), so counting only new events would be wrong. An event index is not kept either: it says nothing about
//! which days are complete.
//!
//! The receiver stores a dedupe key once and counts any later row with that key as a duplicate (`INSERT OR IGNORE`,
//! `playd-db` `art::insert_rows`), even when its minutes differ. So a day must never be sent before it is complete, and
//! [`crate::history::plan`] already leaves out the history's last day: a day is sent only once a later day has events.
//! Then:
//! - a resend (an upload whose answer was lost, so `sent_through` was not saved) sends the same rows again, with the
//!   same keys, and stores nothing new;
//! - the day that was the last, incomplete one at the previous upload is after `sent_through` and goes out complete now.
//!
//! The uploader saves [`Pending::sent_through`] only after every request was answered 200.

use crate::date::Date;
use crate::history::{Day, LAUNCH, Plan};

/// Whether the console's clock looks right for an upload.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Clock {
    Ok,
    /// The history's last day is before the 3DS launch: the clock was reset (it reads 2011-01-01). Set it first.
    BeforeLaunch,
    /// The history's last day is not after the last day already sent: the clock went back. Set it first; days dated
    /// before `sent_through` would otherwise never be sent.
    Behind,
}

/// What an upload sends.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Pending {
    /// The complete game days after `sent_through`, by date then title id (empty unless the clock is [`Clock::Ok`]).
    pub days: Vec<Day>,
    /// The value to save once every request has been answered 200: the day before the history's last day (unchanged
    /// when nothing can be sent).
    pub sent_through: Option<Date>,
    pub clock: Clock,
}

/// The days of `plan` an upload sends after an earlier one that sent everything up to `sent_through` (`None` for the
/// first upload, which sends everything [`crate::history::plan`] gives).
pub fn pending(plan: &Plan, sent_through: Option<Date>) -> Pending {
    let unchanged = |clock| Pending {
        days: Vec::new(),
        sent_through,
        clock,
    };
    let Some(last) = plan.last_date else {
        return unchanged(Clock::Ok);
    };
    if last < LAUNCH {
        return unchanged(Clock::BeforeLaunch);
    }
    if sent_through.is_some_and(|s| last <= s) {
        return unchanged(Clock::Behind);
    }
    Pending {
        days: plan
            .days
            .iter()
            .filter(|d| sent_through.is_none_or(|s| d.date > s))
            .copied()
            .collect(),
        sent_through: last.pred(),
        clock: Clock::Ok,
    }
}
