//! The console clock. `osGetTime()` counts milliseconds since 1900-01-01 in the console's local time (the user's clock, no
//! time zone); the play history counts minutes since 2000-01-01 on the same clock.

/// Days from 1900-01-01 to 2000-01-01.
const DAYS_1900_TO_2000: i64 = 36_524;

/// The 3DS went on sale on 2011-02-26; a clock before that was reset or never set.
pub const EARLIEST_VALID: Date = Date { y: 2011, m: 2, d: 26 };

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct Date {
    pub y: i32,
    pub m: u32,
    pub d: u32,
}

impl std::fmt::Display for Date {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{:04}-{:02}-{:02}", self.y, self.m, self.d)
    }
}

/// A reading of the console clock.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Now {
    /// Minutes since 2000-01-01 00:00, the play history's unit.
    pub minutes_since_2000: i64,
}

impl Now {
    pub fn from_ms_since_1900(ms: u64) -> Now {
        let minutes_since_1900 = (ms / 60_000) as i64;
        Now {
            minutes_since_2000: minutes_since_1900 - DAYS_1900_TO_2000 * 1440,
        }
    }

    pub fn date(&self) -> Date {
        date_from_days_since_2000(self.minutes_since_2000.div_euclid(1440))
    }

    /// "YYYY-MM-DD HH:MM"
    pub fn display(&self) -> String {
        let m = self.minutes_since_2000.rem_euclid(1440);
        format!("{} {:02}:{:02}", self.date(), m / 60, m % 60)
    }
}

/// Days since 1970-01-01 for a civil date (Howard Hinnant's algorithm).
fn days_from_civil(date: Date) -> i64 {
    let y = date.y as i64 - if date.m <= 2 { 1 } else { 0 };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let m = date.m as i64;
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + date.d as i64 - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// Days since 1970-01-01 of 2000-01-01.
const DAYS_1970_TO_2000: i64 = 10_957;

pub fn days_since_2000(date: Date) -> i64 {
    days_from_civil(date) - DAYS_1970_TO_2000
}

pub fn date_from_days_since_2000(days: i64) -> Date {
    let z = days + DAYS_1970_TO_2000 + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    let y = (yoe + era * 400 + if m <= 2 { 1 } else { 0 }) as i32;
    Date { y, m, d }
}

impl Date {
    /// `YYYY-MM-DD`, as Playd's `GET /v1/time` gives it.
    pub fn parse(s: &str) -> Option<Date> {
        let mut parts = s.splitn(3, '-');
        let (y, m, d) = (parts.next()?, parts.next()?, parts.next()?);
        if y.len() != 4 || m.len() != 2 || d.len() != 2 {
            return None;
        }
        let date = Date {
            y: y.parse().ok()?,
            m: m.parse().ok()?,
            d: d.parse().ok()?,
        };
        // Round-trip through days to refuse 2026-02-30 and the like.
        (date_from_days_since_2000(days_since_2000(date)) == date).then_some(date)
    }
}

/// Why the console clock disagrees with Playd's today (`GET /v1/time`), or None when they are at most a day apart (time
/// zones, midnight). The history's last day is the console's date (opening the app is the history's latest event), and
/// an upload keeps the day before it as the last day sent: a clock set ahead would put that in the future and block
/// every later upload as "clock behind" (WP17 S4; this console's clock has jumped to 2038 and 2050).
pub fn clock_disagrees(now: Now, playd_today: Date) -> Option<String> {
    let apart = now.minutes_since_2000.div_euclid(1440) - days_since_2000(playd_today);
    (apart.abs() > 1).then(|| {
        format!(
            "The clock says {}, but Playd says today is {playd_today}. Set the date and time in System Settings, then \
             upload again. Nothing was sent.",
            now.display()
        )
    })
}

/// Why an upload must wait for the user to set the clock, or None when it looks right.
pub fn clock_problem(now: Now, last_upload_minutes: Option<i64>) -> Option<String> {
    if now.date() < EARLIEST_VALID {
        return Some(format!(
            "The clock says {}. Set the date and time in System Settings first.",
            now.display()
        ));
    }
    if let Some(last) = last_upload_minutes
        && now.minutes_since_2000 < last
    {
        let last = Now {
            minutes_since_2000: last,
        };
        return Some(format!(
            "The clock ({}) is behind the last upload ({}). Set the date and time in System Settings.",
            now.display(),
            last.display()
        ));
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn converts_dates_both_ways() {
        for (date, days) in [
            (Date { y: 2000, m: 1, d: 1 }, 0),
            (Date { y: 2000, m: 3, d: 1 }, 60),
            (Date { y: 2011, m: 2, d: 26 }, 4074),
            (Date { y: 2026, m: 12, d: 23 }, 9853),
        ] {
            assert_eq!(days_since_2000(date), days, "{date}");
            assert_eq!(date_from_days_since_2000(days), date);
        }
    }

    #[test]
    fn reads_playds_date_and_compares_it_with_the_clock() {
        assert_eq!(Date::parse("2026-12-23"), Some(Date { y: 2026, m: 12, d: 23 }));
        for bad in ["2026-02-30", "2026-13-01", "26-12-23", "2026-1-2", "2026-12-23T00", ""] {
            assert_eq!(Date::parse(bad), None, "{bad}");
        }
        let today = Date { y: 2026, m: 12, d: 23 };
        let at = |date: Date, minutes: i64| Now {
            minutes_since_2000: days_since_2000(date) * 1440 + minutes,
        };
        assert_eq!(clock_disagrees(at(today, 0), today), None);
        assert_eq!(clock_disagrees(at(Date { y: 2026, m: 12, d: 24 }, 1439), today), None);
        assert_eq!(clock_disagrees(at(Date { y: 2026, m: 12, d: 22 }, 0), today), None);
        assert!(clock_disagrees(at(Date { y: 2026, m: 12, d: 25 }, 0), today).is_some());
        assert!(clock_disagrees(at(Date { y: 2026, m: 12, d: 21 }, 1439), today).is_some());
        let e = clock_disagrees(at(Date { y: 2038, m: 1, d: 19 }, 0), today).unwrap();
        assert!(
            e.starts_with("The clock says 2038-01-19 00:00, but Playd says today is 2026-12-23."),
            "{e}"
        );
    }

    #[test]
    fn reads_the_os_clock() {
        // 2026-12-23 14:05 is (36524 + 9853) days and 845 minutes after 1900-01-01.
        let ms = ((36_524u64 + 9_853) * 1440 + 845) * 60_000 + 59_999;
        let now = Now::from_ms_since_1900(ms);
        assert_eq!(now.display(), "2026-12-23 14:05");
        assert_eq!(now.minutes_since_2000, 9_853 * 1440 + 845);
    }

    #[test]
    fn refuses_a_reset_clock_and_a_clock_behind_the_last_upload() {
        let at = |d: Date| Now {
            minutes_since_2000: days_since_2000(d) * 1440,
        };
        assert!(clock_problem(at(Date { y: 2011, m: 1, d: 1 }), None).is_some());
        assert!(clock_problem(at(Date { y: 2011, m: 2, d: 25 }), None).is_some());
        assert!(clock_problem(at(EARLIEST_VALID), None).is_none());
        let now = at(Date { y: 2026, m: 12, d: 23 });
        assert!(clock_problem(now, Some(now.minutes_since_2000 + 1)).is_some());
        assert!(clock_problem(now, Some(now.minutes_since_2000)).is_none());
    }
}
