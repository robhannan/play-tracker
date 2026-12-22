//! `core/LocalZone.kt` and the `java.time` calls core makes, with the JDK's meanings:
//!
//! - [`Zone`]: a region id and its rules (`ZoneId`), from jiff's bundled time-zone data only, never the system's, so the
//!   Mac, the image (which has no zoneinfo) and the SHIELD give the same dates. [`Zone::parse`] is `LocalZone.parse`.
//! - [`Instant`]: `java.time.Instant` as seconds and nanoseconds (nanoseconds always 0 to 999,999,999, so the seconds are
//!   the floor, as `epochSecond`). [`Instant::parse`] is `Instant.parse`, [`Instant::to_string`] is `Instant.toString()`
//!   (`2026-12-14T21:40:00Z`, `…00.500Z`), [`Instant::iso`] is Model.kt's `iso()` (whole seconds).
//! - [`LocalDate`]: `LocalDate.parse` (strict) and `toString()`, epoch days both ways.
//! - A local date from an instant: [`Zone::date`] (`instant.atZone(zone).toLocalDate()`).
//!
//! There is no process-wide "current zone" (`LocalZone.current` in Kotlin): the zone is a parameter wherever the Kotlin code
//! defaults one to `LocalZone.current`, and the host (R5) holds the current one.

use std::fmt;

use jiff::Timestamp;
use jiff::tz::TimeZone;

/// Settings' key for the home server's zone (`LocalZone.KEY`).
pub const KEY: &str = "time.zone";

/// The SHIELD's zone, always.
pub const LONDON_ID: &str = "Europe/London";

/// A time zone as `java.time.ZoneId` (a region id with rules; `UTC+01:00`-style fixed regions too).
#[derive(Clone, Debug)]
pub struct Zone {
    id: String,
    tz: TimeZone,
}

impl PartialEq for Zone {
    /// `ZoneRegion.equals`: by id (`GB` is not `Europe/London`).
    fn eq(&self, other: &Self) -> bool {
        self.id == other.id
    }
}

impl Eq for Zone {}

impl Zone {
    /// `LocalZone.LONDON`.
    pub fn london() -> Zone {
        Zone::region(LONDON_ID).expect("Europe/London is in the bundled time-zone data")
    }

    /// `ZoneId.of("UTC")`.
    pub fn utc() -> Zone {
        Zone {
            id: "UTC".into(),
            tz: TimeZone::UTC,
        }
    }

    /// `ZoneId.of(id)` for a region id: case matters, as in Java (jiff's own lookup ignores case).
    pub fn region(id: &str) -> Option<Zone> {
        if matches!(id, "UTC" | "GMT" | "UT") {
            return Some(Zone {
                id: id.into(),
                tz: TimeZone::UTC,
            });
        }
        for prefix in ["UTC", "GMT", "UT"] {
            if let Some(rest) = id.strip_prefix(prefix)
                && rest.starts_with(['+', '-'])
            {
                let secs = parse_offset_id(rest)?;
                let id = if secs == 0 {
                    prefix.to_string()
                } else {
                    format!("{prefix}{}", offset_id(secs))
                };
                let tz = TimeZone::fixed(jiff::tz::Offset::from_seconds(secs).ok()?);
                return Some(Zone { id, tz });
            }
        }
        let ok = id.len() >= 2
            && id.as_bytes()[0].is_ascii_alphabetic()
            && id
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'~' | b'/' | b'.' | b'_' | b'+' | b'-'));
        if !ok {
            return None;
        }
        let tz = jiff::tz::db().get(id).ok()?;
        (tz.iana_name() == Some(id)).then(|| Zone { id: id.into(), tz })
    }

    /// `LocalZone.parse`: trimmed, 1 to 64 characters, a region id (`Europe/Paris`, `UTC`); `null` for anything else,
    /// including fixed offsets such as `+02:00` and `Z`, which miss the clock changes.
    pub fn parse(id: Option<&str>) -> Option<Zone> {
        let t = crate::text::kt_trim(id?);
        if t.is_empty() || crate::json::utf16_len(t) > 64 || t == "Z" || t.starts_with(['+', '-']) {
            return None;
        }
        Zone::region(t)
    }

    /// `zone.id`.
    pub fn id(&self) -> &str {
        &self.id
    }

    pub fn tz(&self) -> &TimeZone {
        &self.tz
    }

    pub fn is_london(&self) -> bool {
        self.id == LONDON_ID
    }

    /// The offset from UTC in seconds at an instant (`rules.getOffset(instant)`).
    pub fn offset_seconds(&self, epoch_second: i64) -> i32 {
        let s = epoch_second.clamp(Timestamp::MIN.as_second(), Timestamp::MAX.as_second());
        let ts = Timestamp::from_second(s).expect("clamped into range");
        self.tz.to_offset(ts).seconds()
    }

    /// The local calendar day (days since 1970-01-01) of an instant.
    pub fn epoch_day(&self, epoch_second: i64) -> i64 {
        (epoch_second + i64::from(self.offset_seconds(epoch_second))).div_euclid(86_400)
    }

    /// `instant.atZone(zone).toLocalDate()`.
    pub fn date(&self, epoch_second: i64) -> LocalDate {
        LocalDate::of_epoch_day(self.epoch_day(epoch_second))
    }
}

/// `LocalZone.signature`: derive's signature with the zone in it when it is not London.
pub fn signature(sig: &str, zone: &Zone) -> String {
    if zone.is_london() {
        sig.to_string()
    } else {
        format!("{sig}|tz={}", zone.id())
    }
}

/// `ZoneOffset.of` text after the sign was seen: `+h`, `+hh`, `+hh:mm`, `+hhmm`, `+hh:mm:ss`, `+hhmmss`; within ±18:00.
fn parse_offset_id(s: &str) -> Option<i32> {
    let (sign, rest) = match s.as_bytes().first()? {
        b'+' => (1, &s[1..]),
        b'-' => (-1, &s[1..]),
        _ => return None,
    };
    let num = |t: &str| -> Option<i32> {
        (t.len() == 2 && t.bytes().all(|c| c.is_ascii_digit()))
            .then(|| t.parse().ok())
            .flatten()
    };
    let (h, m, sec) = match rest.len() {
        1 if rest.as_bytes()[0].is_ascii_digit() => (rest.parse().ok()?, 0, 0),
        2 => (num(rest)?, 0, 0),
        5 if rest.as_bytes()[2] == b':' => (num(&rest[..2])?, num(&rest[3..])?, 0),
        4 => (num(&rest[..2])?, num(&rest[2..])?, 0),
        8 if rest.as_bytes()[2] == b':' && rest.as_bytes()[5] == b':' => {
            (num(&rest[..2])?, num(&rest[3..5])?, num(&rest[6..])?)
        }
        6 => (num(&rest[..2])?, num(&rest[2..4])?, num(&rest[4..])?),
        _ => return None,
    };
    if h > 18 || m > 59 || sec > 59 || (h == 18 && (m > 0 || sec > 0)) {
        return None;
    }
    Some(sign * (h * 3600 + m * 60 + sec))
}

/// `ZoneOffset.getId()`: `+01:00`, `-05:30`, `+01:00:30`.
fn offset_id(secs: i32) -> String {
    let a = secs.unsigned_abs();
    let sign = if secs < 0 { '-' } else { '+' };
    let (h, m, s) = (a / 3600, a / 60 % 60, a % 60);
    if s == 0 {
        format!("{sign}{h:02}:{m:02}")
    } else {
        format!("{sign}{h:02}:{m:02}:{s:02}")
    }
}

// ---- dates ----

/// `java.time.LocalDate`, proleptic Gregorian.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct LocalDate {
    pub year: i32,
    pub month: u8,
    pub day: u8,
}

impl LocalDate {
    /// A valid date, or `None` (`LocalDate.of` throws).
    pub fn of(year: i32, month: u8, day: u8) -> Option<LocalDate> {
        let ok = (-999_999_999..=999_999_999).contains(&year)
            && (1..=12).contains(&month)
            && day >= 1
            && day <= days_in_month(year, month);
        ok.then_some(LocalDate { year, month, day })
    }

    /// `LocalDate.parse` (ISO_LOCAL_DATE, strict): `YYYY-MM-DD` with a 4-digit year, or a sign and 5 to 9 digits
    /// (`+12026-01-01`); the day must exist (`2026-02-29` is refused).
    pub fn parse(s: &str) -> Option<LocalDate> {
        let b = s.as_bytes();
        let (year, rest) = parse_year(s)?;
        let r = rest.as_bytes();
        if r.len() != 6 || r[0] != b'-' || r[3] != b'-' || !b.is_ascii() {
            return None;
        }
        let two = |t: &str| -> Option<u8> { t.bytes().all(|c| c.is_ascii_digit()).then(|| t.parse().ok()).flatten() };
        LocalDate::of(year, two(&rest[1..3])?, two(&rest[4..6])?)
    }

    /// Days since 1970-01-01 (`toEpochDay`).
    pub fn epoch_day(&self) -> i64 {
        days_from_civil(i64::from(self.year), self.month.into(), self.day.into())
    }

    /// `LocalDate.ofEpochDay`.
    pub fn of_epoch_day(days: i64) -> LocalDate {
        let (y, m, d) = civil_from_days(days);
        LocalDate {
            year: y as i32,
            month: m as u8,
            day: d as u8,
        }
    }

    /// `plusDays`.
    pub fn plus_days(&self, n: i64) -> LocalDate {
        LocalDate::of_epoch_day(self.epoch_day() + n)
    }
}

impl fmt::Display for LocalDate {
    /// `LocalDate.toString()`: `2026-12-14`, `+12026-01-01`, `-0001-01-01`.
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write_year(f, self.year)?;
        write!(f, "-{:02}-{:02}", self.month, self.day)
    }
}

fn write_year(f: &mut impl fmt::Write, year: i32) -> fmt::Result {
    if year > 9999 {
        write!(f, "+{year}")
    } else if year < 0 {
        write!(f, "-{:04}", year.unsigned_abs())
    } else {
        write!(f, "{year:04}")
    }
}

/// A year as ISO_LOCAL_DATE reads it, and the rest of the text.
fn parse_year(s: &str) -> Option<(i32, &str)> {
    let b = s.as_bytes();
    let signed = matches!(b.first(), Some(b'+' | b'-'));
    let start = usize::from(signed);
    let n = b[start..].iter().take_while(|c| c.is_ascii_digit()).count();
    if (!signed && n != 4) || (signed && !(5..=9).contains(&n)) {
        return None;
    }
    let y: i32 = s[start..start + n].parse().ok()?;
    Some((if b.first() == Some(&b'-') { -y } else { y }, &s[start + n..]))
}

fn is_leap(y: i32) -> bool {
    y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)
}

fn days_in_month(y: i32, m: u8) -> u8 {
    match m {
        2 if is_leap(y) => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    }
}

/// Days since 1970-01-01 of a proleptic Gregorian date (Howard Hinnant's algorithm, as derive's `Clock.daysFromCivil`).
pub fn days_from_civil(year: i64, month: i64, day: i64) -> i64 {
    let y = if month <= 2 { year - 1 } else { year };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let doy = (153 * (if month > 2 { month - 3 } else { month + 9 }) + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// (year, month, day) of days since 1970-01-01.
pub fn civil_from_days(days: i64) -> (i64, i64, i64) {
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    (yoe + era * 400 + i64::from(m <= 2), m, d)
}

// ---- instants ----

/// `java.time.Instant`: seconds since 1970 (the floor) and nanoseconds 0 to 999,999,999.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Instant {
    pub second: i64,
    pub nano: u32,
}

impl Instant {
    pub fn of_epoch_second(second: i64) -> Instant {
        Instant { second, nano: 0 }
    }

    /// `Instant.parse` as JDK 17 and later read it (`DateTimeFormatter.ISO_INSTANT`): case-insensitive `T` and `Z`, seconds
    /// required, 0 to 9 fraction digits, an offset `Z`, `±hh`, `±hhmm`, `±hh:mm`, `±hhmmss` or `±hh:mm:ss`; `24:00:00` is the
    /// next midnight and `23:59:60` is read as `23:59:59`. Android's older `java.time` takes only `Z`; stored times always
    /// end in `Z`.
    pub fn parse(s: &str) -> Option<Instant> {
        if !s.is_ascii() {
            return None;
        }
        let (year, rest) = parse_year(s)?;
        let r = rest.as_bytes();
        if r.len() < 16 {
            return None;
        }
        let two = |i: usize| -> Option<i64> {
            let t = &rest[i..i + 2];
            t.bytes().all(|c| c.is_ascii_digit()).then(|| t.parse().ok()).flatten()
        };
        if r[0] != b'-' || r[3] != b'-' || !matches!(r[6], b'T' | b't') || r[9] != b':' || r[12] != b':' {
            return None;
        }
        let (month, day, mut hour, min, mut sec) = (two(1)?, two(4)?, two(7)?, two(10)?, two(13)?);
        let mut i = 15;
        let mut nano: i64 = 0;
        if r.get(i) == Some(&b'.') {
            let n = r[i + 1..].iter().take_while(|c| c.is_ascii_digit()).count();
            if n == 0 || n > 9 {
                return None;
            }
            let digits = &rest[i + 1..i + 1 + n];
            nano = digits.parse::<i64>().ok()? * 10_i64.pow(9 - n as u32);
            i += 1 + n;
        }
        let offset = match &rest[i..] {
            "Z" | "z" => 0,
            o => i64::from(parse_offset_id(o)?),
        };
        let mut date = LocalDate::of(year, u8::try_from(month).ok()?, u8::try_from(day).ok()?)?;
        if hour == 24 && min == 0 && sec == 0 && nano == 0 {
            hour = 0;
            date = date.plus_days(1);
        } else if hour == 23 && min == 59 && sec == 60 {
            sec = 59;
        }
        if hour > 23 || min > 59 || sec > 59 {
            return None;
        }
        let second = date.epoch_day() * 86_400 + hour * 3600 + min * 60 + sec - offset;
        Some(Instant {
            second,
            nano: nano as u32,
        })
    }

    /// Model.kt's `Instant.iso()`: whole seconds, `2026-12-15T10:00:00Z`.
    pub fn iso(&self) -> String {
        Instant {
            second: self.second,
            nano: 0,
        }
        .to_string()
    }

    /// The local date of this instant in `zone`.
    pub fn date(&self, zone: &Zone) -> LocalDate {
        zone.date(self.second)
    }
}

impl fmt::Display for Instant {
    /// `Instant.toString()`: whole seconds always shown; a fraction in groups of three digits (`.500`, `.123456`).
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let day = self.second.div_euclid(86_400);
        let secs = self.second.rem_euclid(86_400);
        let d = LocalDate::of_epoch_day(day);
        write_year(f, d.year)?;
        write!(
            f,
            "-{:02}-{:02}T{:02}:{:02}:{:02}",
            d.month,
            d.day,
            secs / 3600,
            secs / 60 % 60,
            secs % 60
        )?;
        let n = self.nano;
        if n > 0 {
            if n.is_multiple_of(1_000_000) {
                write!(f, ".{:03}", n / 1_000_000)?;
            } else if n.is_multiple_of(1000) {
                write!(f, ".{:06}", n / 1000)?;
            } else {
                write!(f, ".{n:09}")?;
            }
        }
        f.write_str("Z")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn instant_text_as_the_jdk_writes_and_reads_it() {
        // JDK 27: Instant.parse(…).toString().
        let cases = [
            ("2026-12-14T21:40:00.5Z", Some("2026-12-14T21:40:00.500Z")),
            ("2026-12-14T21:40:00.123456Z", Some("2026-12-14T21:40:00.123456Z")),
            ("2026-12-14t21:40:00z", Some("2026-12-14T21:40:00Z")),
            ("2026-12-14T21:40:00+01:00", Some("2026-12-14T20:40:00Z")),
            ("2026-12-14T21:40Z", None),
            ("2026-12-14T24:00:00Z", Some("2026-12-15T00:00:00Z")),
            ("2026-12-31T23:59:60Z", Some("2026-12-31T23:59:59Z")),
            ("2026-02-30T00:00:00Z", None),
            ("+12026-12-14T21:40:00Z", Some("+12026-12-14T21:40:00Z")),
            ("2026-12-14T21:40:00.1234567891Z", None),
            ("2026-12-14T21:40:00+01:00:30", Some("2026-12-14T20:39:30Z")),
            ("2026-12-14T21:40:00+01", Some("2026-12-14T20:40:00Z")),
            ("2026-12-14T21:40:00+0100", Some("2026-12-14T20:40:00Z")),
        ];
        for (s, want) in cases {
            assert_eq!(Instant::parse(s).map(|i| i.to_string()).as_deref(), want, "{s}");
        }
        assert_eq!(
            Instant::of_epoch_second(253_402_300_800).to_string(),
            "+10000-01-01T00:00:00Z"
        );
        assert_eq!(
            Instant::of_epoch_second(-62_135_596_801).to_string(),
            "0000-12-31T23:59:59Z"
        );
        assert_eq!(
            Instant::parse("2026-12-15T10:00:00.123456Z").unwrap().iso(),
            "2026-12-15T10:00:00Z"
        );
        // Seconds are the floor before 1970, as epochSecond.
        assert_eq!(
            Instant::parse("1969-12-31T23:59:59.5Z"),
            Some(Instant {
                second: -1,
                nano: 500_000_000
            })
        );
    }

    #[test]
    fn local_dates_as_the_jdk_reads_them() {
        for (s, want) in [
            ("2026-02-29", None),
            ("2024-02-29", Some("2024-02-29")),
            ("2026-1-01", None),
            ("+2026-01-01", None),
            ("+12026-01-01", Some("+12026-01-01")),
            ("2026-01-01T", None),
        ] {
            assert_eq!(LocalDate::parse(s).map(|d| d.to_string()).as_deref(), want, "{s}");
        }
    }

    #[test]
    fn epoch_days_round_trip_for_150_years() {
        let mut d = LocalDate::of(1950, 1, 1).unwrap();
        let end = LocalDate::of(2100, 12, 31).unwrap();
        let mut n = d.epoch_day();
        while d <= end {
            assert_eq!(LocalDate::of_epoch_day(n), d);
            n += 1;
            d = d.plus_days(1);
            assert_eq!(d.epoch_day(), n);
        }
        assert_eq!(LocalDate::of(1970, 1, 1).unwrap().epoch_day(), 0);
    }

    #[test]
    fn zones_as_zone_id_of() {
        // JDK 27: ZoneId.of(…).getId(); null for an error; LocalZone.parse also refuses ZoneOffsets.
        for (s, want) in [
            ("Europe/London", Some("Europe/London")),
            ("europe/london", None),
            ("UTC", Some("UTC")),
            ("GB", Some("GB")),
            ("Z", None),
            ("+02:00", None),
            ("UTC+01:00", Some("UTC+01:00")),
            ("UTC+1", Some("UTC+01:00")),
            ("GMT", Some("GMT")),
            ("US/Eastern", Some("US/Eastern")),
            ("Etc/GMT+2", Some("Etc/GMT+2")),
            ("", None),
            ("  Europe/Paris ", Some("Europe/Paris")),
            ("Mars/Olympus", None),
        ] {
            assert_eq!(Zone::parse(Some(s)).map(|z| z.id().to_string()).as_deref(), want, "{s}");
        }
        assert!(Zone::parse(None).is_none());
        assert_eq!(Zone::parse(Some("UTC+01:00")).unwrap().offset_seconds(0), 3600);
    }

    #[test]
    fn signature_names_the_zone_unless_london() {
        assert_eq!(signature("v2:3:3", &Zone::london()), "v2:3:3");
        assert_eq!(signature("v2:3:3", &Zone::utc()), "v2:3:3|tz=UTC");
        assert_eq!(signature("v2:3:3", &Zone::parse(Some("GB")).unwrap()), "v2:3:3|tz=GB");
    }

    #[test]
    fn london_dates_across_daylight_saving_changes() {
        let z = Zone::london();
        let d = |s: &str| z.date(Instant::parse(s).unwrap().second).to_string();
        // 2026 clocks go forward on 29 March (01:00Z) and back on 25 October (01:00Z).
        assert_eq!(d("2026-03-29T00:59:59Z"), "2026-03-29");
        assert_eq!(d("2026-03-29T22:59:59Z"), "2026-03-29");
        assert_eq!(d("2026-03-29T23:00:00Z"), "2026-03-30");
        assert_eq!(d("2026-07-01T23:00:00Z"), "2026-07-02");
        assert_eq!(d("2026-07-01T22:59:59Z"), "2026-07-01");
        assert_eq!(d("2026-10-24T23:00:00Z"), "2026-10-25");
        assert_eq!(d("2026-10-25T23:59:59Z"), "2026-10-25");
        assert_eq!(d("2026-10-26T00:00:00Z"), "2026-10-26");
        assert_eq!(d("2026-12-15T23:59:59Z"), "2026-12-15");
        assert_eq!(d("2026-01-01T00:00:00Z"), "2026-01-01");
    }
}
