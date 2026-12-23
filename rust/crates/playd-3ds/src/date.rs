//! Dates in the console's local time: the 3DS counts minutes since 2000-01-01 with no time zone.

use std::fmt;

/// A day, counted from 2000-01-01 (day 0). Orders as the calendar does.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Date(u32);

/// Days from 1970-01-01 to 2000-01-01.
const EPOCH_2000: i64 = 10_957;

// Howard Hinnant's days_from_civil / civil_from_days, proleptic Gregorian.
const fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

const fn days_in_month(y: i64, m: i64) -> i64 {
    match m {
        2 if (y % 4 == 0 && y % 100 != 0) || y % 400 == 0 => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    }
}

impl Date {
    /// The date of a minute count since 2000-01-01 00:00 (the history's `info >> 4`).
    pub const fn of_minute(minute: u32) -> Date {
        Date(minute / 1440)
    }

    /// The day `days` after 2000-01-01.
    pub const fn from_days(days: u32) -> Date {
        Date(days)
    }

    /// Days since 2000-01-01.
    pub const fn days(self) -> u32 {
        self.0
    }

    /// A calendar date on or after 2000-01-01; `None` for one that doesn't exist or is earlier.
    pub const fn from_ymd(y: i32, m: u32, d: u32) -> Option<Date> {
        let (y, m, d) = (y as i64, m as i64, d as i64);
        if m < 1 || m > 12 || d < 1 || d > days_in_month(y, m) {
            return None;
        }
        let n = days_from_civil(y, m, d) - EPOCH_2000;
        if n < 0 || n > u32::MAX as i64 {
            return None;
        }
        Some(Date(n as u32))
    }

    /// `YYYY-MM-DD`.
    pub fn parse(s: &str) -> Option<Date> {
        let b = s.as_bytes();
        if b.len() != 10 || b[4] != b'-' || b[7] != b'-' {
            return None;
        }
        let num = |r: std::ops::Range<usize>| -> Option<u32> {
            s.get(r).filter(|t| t.bytes().all(|c| c.is_ascii_digit()))?.parse().ok()
        };
        Date::from_ymd(num(0..4)? as i32, num(5..7)?, num(8..10)?)
    }

    /// (year, month, day).
    pub const fn ymd(self) -> (i32, u32, u32) {
        let z = self.0 as i64 + EPOCH_2000 + 719_468;
        let era = z / 146_097;
        let doe = z - era * 146_097;
        let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        let mp = (5 * doy + 2) / 153;
        let d = doy - (153 * mp + 2) / 5 + 1;
        let m = if mp < 10 { mp + 3 } else { mp - 9 };
        let y = yoe + era * 400 + if m <= 2 { 1 } else { 0 };
        (y as i32, m as u32, d as u32)
    }

    /// The day before (2000-01-01 has none).
    pub const fn pred(self) -> Option<Date> {
        match self.0.checked_sub(1) {
            Some(n) => Some(Date(n)),
            None => None,
        }
    }

    /// The first minute of this day.
    pub const fn first_minute(self) -> u64 {
        self.0 as u64 * 1440
    }
}

impl fmt::Display for Date {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let (y, m, d) = self.ymd();
        write!(f, "{y:04}-{m:02}-{d:02}")
    }
}

#[cfg(test)]
mod tests {
    use super::Date;

    #[test]
    fn round_trips_and_orders() {
        for s in [
            "2000-01-01",
            "2000-02-29",
            "2011-02-26",
            "2016-12-31",
            "2100-03-01",
            "2510-12-31",
        ] {
            assert_eq!(Date::parse(s).unwrap().to_string(), s);
        }
        assert_eq!(Date::parse("2000-01-01").unwrap().days(), 0);
        assert_eq!(Date::parse("2001-01-01").unwrap().days(), 366);
        assert_eq!(Date::parse("1999-12-31"), None);
        assert_eq!(Date::parse("2001-02-29"), None);
        assert_eq!(Date::parse("2001-2-03"), None);
        assert_eq!(Date::parse("2001-+2-03"), None);
        assert!(Date::parse("2011-02-26") < Date::parse("2011-03-01"));
        // every day for 500 years formats and parses back to itself
        for n in 0..(500 * 366) {
            let d = Date::from_days(n);
            assert_eq!(Date::parse(&d.to_string()), Some(d));
        }
        assert_eq!(Date::of_minute(u32::MAX >> 4).to_string(), "2510-05-20");
    }
}
