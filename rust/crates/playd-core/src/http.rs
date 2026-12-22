//! `Http.kt`: what a source asks of the network and what it gets back, without the client (the client is `playd-host`'s, R5).
//! Also the two `java.net` and `java.time` text forms the sources need: `URLEncoder`/`URLDecoder` and the RFC 1123 dates of
//! `Retry-After` and `Set-Cookie`'s `Expires`.

use std::collections::BTreeMap;

use crate::text::kt_trim;
use crate::zone::{Instant, LocalDate};

/// `HttpRequest`.
#[derive(Clone, Debug, PartialEq)]
pub struct HttpRequest {
    pub url: String,
    pub method: String,
    /// In the order given (Kotlin's `mapOf` keeps it).
    pub headers: Vec<(String, String)>,
    pub body: Option<Vec<u8>>,
    /// Minimum gap between requests to the same host; 1000 for unofficial APIs (PSN, Nintendo).
    pub min_spacing_ms: i64,
    /// False to get a 3xx back as a [`HttpResult::Failure`] with its `location` header (PSN's authorize redirect).
    pub follow_redirects: bool,
    /// Connect and read timeout in ms; `None` for the client's default (10 s connect, 15 s read).
    pub timeout_ms: Option<i32>,
}

impl HttpRequest {
    /// A GET with the defaults (`HttpRequest(url)`).
    pub fn get(url: impl Into<String>) -> HttpRequest {
        HttpRequest {
            url: url.into(),
            method: "GET".into(),
            headers: Vec::new(),
            body: None,
            min_spacing_ms: 0,
            follow_redirects: true,
            timeout_ms: None,
        }
    }

    /// `headers[name]` (exact name, as Kotlin's map lookup).
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k == name).map(|(_, v)| v.as_str())
    }
}

/// `HttpResult`. Response header names are lower-case (`headers["location"]`).
#[derive(Clone, Debug, PartialEq)]
pub enum HttpResult {
    /// A 2xx response.
    Ok {
        status: i32,
        body: String,
        headers: BTreeMap<String, String>,
        set_cookies: Vec<String>,
    },
    /// 429; `retry_after_seconds` is `None` when the server gave no usable Retry-After.
    RateLimited { retry_after_seconds: Option<i64> },
    /// Any other status. The body is capped.
    Failure {
        status: i32,
        body: String,
        headers: BTreeMap<String, String>,
    },
    /// No response: DNS, connect, timeout, TLS. `what` is an exception class name, never a URL.
    NetworkError { what: String },
}

impl HttpResult {
    /// `HttpResult.Ok(200, body, emptyMap())`.
    pub fn ok(body: impl Into<String>) -> HttpResult {
        HttpResult::Ok {
            status: 200,
            body: body.into(),
            headers: BTreeMap::new(),
            set_cookies: Vec::new(),
        }
    }

    /// `HttpResult.Failure(status, body)`.
    pub fn failure(status: i32, body: impl Into<String>) -> HttpResult {
        HttpResult::Failure {
            status,
            body: body.into(),
            headers: BTreeMap::new(),
        }
    }
}

/// `Http`: one request, one answer. The client (R5) spaces requests, decodes gzip and caps bodies.
pub trait Http {
    fn request(&mut self, req: &HttpRequest) -> HttpResult;
}

/// `parseRetryAfter`: delta-seconds or an HTTP date; `None` when absent or unparseable. Never negative.
pub fn parse_retry_after(value: Option<&str>, now: Instant) -> Option<i64> {
    let v = kt_trim(value.unwrap_or(""));
    if v.is_empty() {
        return None;
    }
    if let Some(n) = kt_to_long(v) {
        return Some(n.max(0));
    }
    let at = parse_rfc1123(v)?;
    Some(at.second.saturating_sub(now.second).max(0))
}

/// Kotlin's `String.toLongOrNull()` over ASCII digits: an optional `+` or `-`, then digits, in range. (Kotlin also reads other
/// Unicode decimal digits; no header or cookie carries them.)
pub fn kt_to_long(s: &str) -> Option<i64> {
    let digits = s.strip_prefix(['+', '-']).unwrap_or(s);
    if digits.is_empty() || !digits.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    s.parse().ok()
}

/// Kotlin's `String.toIntOrNull()`, as [`kt_to_long`].
pub fn kt_to_int(s: &str) -> Option<i32> {
    kt_to_long(s).and_then(|n| i32::try_from(n).ok())
}

const MONTHS: [&str; 12] = [
    "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
];
const DAYS: [&str; 7] = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"];

/// `ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()`: `[Ddd, ]d MMM yyyy HH:mm[:ss] GMT|±HHMM`, names
/// in any case, a day of the week that must agree with the date. The JDK formatter is lenient about the width of the
/// numbers; this reads 1 or 2 digits for the day, hour, minute and second and 4 for the year, the forms servers send.
pub fn parse_rfc1123(s: &str) -> Option<Instant> {
    let s = s.to_ascii_lowercase();
    let mut rest = s.as_str();
    let mut weekday = None;
    if let Some((d, r)) = rest.split_once(", ")
        && let Some(i) = DAYS.iter().position(|n| *n == d)
    {
        weekday = Some(i);
        rest = r;
    }
    let mut parts = rest.split(' ');
    let day: u8 = number(parts.next()?, 1, 2)?.try_into().ok()?;
    let month_name = parts.next()?;
    let month = MONTHS.iter().position(|m| *m == month_name)? as u8 + 1;
    let year = number(parts.next()?, 4, 4)?;
    let time = parts.next()?;
    let offset = parts.next()?;
    if parts.next().is_some() {
        return None;
    }
    let mut t = time.split(':');
    let hour = number(t.next()?, 2, 2)?;
    let minute = number(t.next()?, 2, 2)?;
    let second = match t.next() {
        Some(x) => number(x, 2, 2)?,
        None => 0,
    };
    if t.next().is_some() || hour > 23 || minute > 59 || second > 59 {
        return None;
    }
    let offset_seconds = if offset == "gmt" {
        0
    } else {
        let (sign, hm) = match offset.as_bytes().first()? {
            b'+' => (1, &offset[1..]),
            b'-' => (-1, &offset[1..]),
            _ => return None,
        };
        if hm.len() != 4 {
            return None;
        }
        let h = number(&hm[..2], 2, 2)?;
        let m = number(&hm[2..], 2, 2)?;
        if h > 18 || m > 59 {
            return None;
        }
        sign * (h * 3600 + m * 60)
    };
    let date = LocalDate::of(i32::try_from(year).ok()?, month, day)?;
    if let Some(w) = weekday {
        // 1970-01-01 was a Thursday (index 3).
        if (date.epoch_day() + 3).rem_euclid(7) as usize != w {
            return None;
        }
    }
    Some(Instant::of_epoch_second(
        date.epoch_day() * 86_400 + hour * 3600 + minute * 60 + second - offset_seconds,
    ))
}

fn number(s: &str, min: usize, max: usize) -> Option<i64> {
    ((min..=max).contains(&s.len()) && s.bytes().all(|c| c.is_ascii_digit()))
        .then(|| s.parse().ok())
        .flatten()
}

/// `URLEncoder.encode(s, "UTF-8")`: letters, digits and `.-*_` as they are, a space as `+`, every other byte `%XX`.
pub fn url_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => out.push(b as char),
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// `URLDecoder.decode(s, "UTF-8")`: `+` is a space, runs of `%XX` are UTF-8 bytes (bad sequences become U+FFFD). `Err` where
/// Java throws `IllegalArgumentException` (a `%` without two hex digits after it).
pub fn url_decode(s: &str) -> Result<String, String> {
    let b = s.as_bytes();
    let mut out = String::with_capacity(s.len());
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'+' => {
                out.push(' ');
                i += 1;
            }
            b'%' => {
                let mut bytes = Vec::new();
                while i < b.len() && b[i] == b'%' {
                    let hex = s
                        .get(i + 1..i + 3)
                        .filter(|h| h.bytes().all(|c| c.is_ascii_hexdigit()))
                        .ok_or_else(|| "URLDecoder: Illegal hex characters in escape (%) pattern".to_string())?;
                    bytes.push(u8::from_str_radix(hex, 16).map_err(|e| e.to_string())?);
                    i += 3;
                }
                out.push_str(&String::from_utf8_lossy(&bytes));
            }
            _ => {
                let c = s[i..].chars().next().unwrap_or_default();
                out.push(c);
                i += c.len_utf8();
            }
        }
    }
    Ok(out)
}

/// Kotlin's `equals(other, ignoreCase = true)`: per UTF-16 unit, equal, or equal upper-cased, or equal lower-cased after
/// upper-casing (so `ı` and `ſ` match `i` and `s`). Single-character case mappings only, as `Character.toUpperCase(char)`.
pub fn equals_ignore_case(a: &str, b: &str) -> bool {
    fn one(c: char, f: impl Fn(char) -> Vec<char>) -> char {
        match f(c).as_slice() {
            [x] => *x,
            _ => c,
        }
    }
    let up = |c: char| one(c, |c| c.to_uppercase().collect());
    let low = |c: char| one(c, |c| c.to_lowercase().collect());
    let (a, b): (Vec<char>, Vec<char>) = (a.chars().collect(), b.chars().collect());
    a.len() == b.len()
        && a.iter()
            .zip(&b)
            .all(|(&x, &y)| x == y || up(x) == up(y) || low(up(x)) == low(up(y)))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn at(s: &str) -> Instant {
        Instant::parse(s).unwrap()
    }

    /// `HttpAndFakeTest.retryAfter`.
    #[test]
    fn retry_after() {
        let now = at("2026-12-15T10:00:00Z");
        assert_eq!(parse_retry_after(Some("30"), now), Some(30));
        assert_eq!(parse_retry_after(Some("-5"), now), Some(0));
        assert_eq!(parse_retry_after(Some("Tue, 15 Dec 2026 10:01:30 GMT"), now), Some(90));
        assert_eq!(parse_retry_after(Some("Tue, 15 Dec 2026 09:00:00 GMT"), now), Some(0));
        assert_eq!(parse_retry_after(None, now), None);
        assert_eq!(parse_retry_after(Some("soon"), now), None);
        assert_eq!(parse_retry_after(Some(" "), now), None);
    }

    #[test]
    fn rfc1123_dates() {
        assert_eq!(
            parse_rfc1123("Thu, 01 Jan 1970 00:00:00 GMT"),
            Some(Instant::of_epoch_second(0))
        );
        assert_eq!(
            parse_rfc1123("thu, 1 jan 1970 01:00 +0100"),
            Some(Instant::of_epoch_second(0))
        );
        assert_eq!(
            parse_rfc1123("1 Jan 1970 00:00:10 GMT"),
            Some(Instant::of_epoch_second(10))
        );
        assert_eq!(parse_rfc1123("Fri, 01 Jan 1970 00:00:00 GMT"), None); // wrong day of the week
        assert_eq!(parse_rfc1123("Thu, 31 Feb 1970 00:00:00 GMT"), None);
        assert_eq!(parse_rfc1123("Thu, 01 Jan 1970 00:00:00"), None);
    }

    #[test]
    fn url_forms() {
        assert_eq!(url_encode("a b&c=d/é*~"), "a+b%26c%3Dd%2F%C3%A9*%7E");
        assert_eq!(url_decode("a%20b+c%C3%A9").unwrap(), "a b cé");
        assert!(url_decode("%zz").is_err());
        assert!(url_decode("%2").is_err());
    }

    #[test]
    fn ignore_case_as_kotlin() {
        assert!(equals_ignore_case("minutesplayed", "MinutesPlayed"));
        assert!(equals_ignore_case("M\u{131}nutesPlayed", "MinutesPlayed")); // dotless i
        assert!(!equals_ignore_case("MinutesPlaye", "MinutesPlayed"));
    }
}
