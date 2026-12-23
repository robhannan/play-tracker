//! `Refresh.kt`: `POST /v1/refresh`, the TV watcher's nudge that a console stopped being used. It carries no secret and
//! writes nothing; it only books one early collect run, at most one per [`COOLDOWN_SECONDS`].
use crate::json::{JsonObject, OrgJson, Value};
use crate::model::InvalidObservation;
use crate::sources::psn;
use crate::zone::Instant;

/// The consoles the TV knows, and the source each one's play comes from.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Console {
    Ps5,
    Xbox,
    Switch,
}

impl Console {
    pub const ALL: [Console; 3] = [Console::Ps5, Console::Xbox, Console::Switch];

    pub fn wire(self) -> &'static str {
        match self {
            Console::Ps5 => "ps5",
            Console::Xbox => "xbox",
            Console::Switch => "switch",
        }
    }
    pub fn source(self) -> &'static str {
        match self {
            Console::Ps5 => "psn",
            Console::Xbox => "xbox",
            Console::Switch => "nintendo",
        }
    }
    pub fn parse(s: &str) -> Option<Console> {
        Console::ALL.into_iter().find(|c| c.wire() == s)
    }
}

/// `DELAY`: the consoles upload their play when a session ends, not instantly.
pub const DELAY_SECONDS: i64 = 3 * 60;
/// `COOLDOWN`: a second request inside it moves the booked run, it never adds one.
pub const COOLDOWN_SECONDS: i64 = 10 * 60;
/// `PSN_MIN_GAP`: the forced PSN titles fetch is skipped when the list is fresher than this.
pub const PSN_MIN_GAP_SECONDS: i64 = 10 * 60;
pub const MAX_BODY: usize = 1024;
/// The JobInfo extra that asks the run to force the PSN titles fetch.
pub const EXTRA_FORCE_PSN: &str = "force_psn";

fn plus(i: Instant, seconds: i64) -> Instant {
    Instant {
        second: i.second + seconds,
        nano: i.nano,
    }
}

/// `parseBody`: `{"console":"ps5"|"xbox"|"switch", ...}`, other fields ignored. `optString` turns a non-string into text,
/// which never names a console.
pub fn parse_body(body: &str) -> Result<Console, InvalidObservation> {
    let o = match serde_json::from_str::<Value>(body) {
        Ok(Value::Object(o)) => o,
        _ => return Err(InvalidObservation("body is not a JSON object".into())),
    };
    Console::parse(&o.opt_string_or("console", ""))
        .ok_or_else(|| InvalidObservation("console must be ps5, xbox or switch".into()))
}

/// `runAt`: [`DELAY_SECONDS`] from `now`, but never sooner than [`COOLDOWN_SECONDS`] after the previous early run.
pub fn run_at(now: Instant, last_run_at: Option<Instant>) -> Instant {
    let soonest = plus(now, DELAY_SECONDS);
    match last_run_at.map(|l| plus(l, COOLDOWN_SECONDS)) {
        Some(cool) if cool > soonest => cool,
        _ => soonest,
    }
}

/// `forcePsn`: whether an early run asked to force PSN does so, given the psn `source_state`.
pub fn force_psn(state: Option<&JsonObject>, now: Instant) -> bool {
    let Some(last) = psn::titles_at(state) else { return true };
    if last > now {
        return true; // the clock went back: as PsnSchedule
    }
    now >= plus(last, PSN_MIN_GAP_SECONDS)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn t0() -> Instant {
        Instant::parse("2026-12-17T20:00:00Z").unwrap()
    }
    fn min(m: i64) -> Instant {
        plus(t0(), m * 60)
    }

    #[test]
    fn parses_the_consoles() {
        assert_eq!(parse_body(r#"{"console":"ps5"}"#), Ok(Console::Ps5));
        assert_eq!(
            parse_body(r#"{"console":"xbox","why":"input changed"}"#),
            Ok(Console::Xbox)
        );
        assert_eq!(parse_body(r#"{"console":"switch"}"#), Ok(Console::Switch));
        for bad in [
            r#"{"console":"PS5"}"#,
            r#"{"console":"wii"}"#,
            "{}",
            "[]",
            "nope",
            "",
            r#"{"console":5}"#,
        ] {
            assert!(parse_body(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn runs_after_the_delay_and_never_inside_the_cooldown() {
        assert_eq!(run_at(t0(), None), min(3));
        assert_eq!(run_at(t0(), Some(min(-2))), min(8));
        assert_eq!(run_at(t0(), Some(min(-60))), min(3));
    }

    #[test]
    fn forces_psn_only_when_the_titles_are_not_fresh() {
        let st = |at: Instant| {
            let mut o = JsonObject::new();
            o.insert("titles_at".into(), at.iso().into());
            o
        };
        assert!(force_psn(None, t0()));
        assert!(force_psn(Some(&JsonObject::new()), t0()));
        assert!(!force_psn(Some(&st(min(-5))), t0()));
        assert!(force_psn(Some(&st(min(-10))), t0()));
        assert!(force_psn(Some(&st(min(-120))), t0()));
        assert!(force_psn(Some(&st(min(30))), t0()));
    }
}
