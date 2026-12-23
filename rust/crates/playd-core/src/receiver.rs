//! ReceiverHttp.kt. Pure wire format and auth rules. One request per connection.
use crate::{http::url_decode, kt::to_long_or_null, text::is_kt_whitespace};
use sha2::{Digest, Sha256};
use std::collections::HashMap;

pub const MAX_HEAD: usize = 16 * 1024;
pub const MAX_HEADERS: usize = 64;
pub const MAX_BODY: usize = 1024 * 1024;
pub const MAX_ACTION: usize = 64 * 1024;
pub const COOKIE: &str = "pt_session";
pub const MAX_AGE: usize = 30 * 24 * 3600;

pub struct Head {
    pub method: String,
    pub target: String,
    headers: HashMap<String, String>,
}

pub fn complete(bytes: &[u8]) -> bool {
    bytes.ends_with(b"\r\n\r\n") || bytes.ends_with(b"\n\n")
}

impl Head {
    pub fn parse(bytes: &[u8]) -> Option<Self> {
        if bytes.len() > MAX_HEAD || !complete(bytes) {
            return None;
        }
        let s: String = bytes.iter().copied().map(char::from).collect();
        let mut lines = s.lines().filter(|l| !l.is_empty());
        let mut parts = lines.next()?.split(' ');
        let method = parts.next()?.into();
        let target = parts.next()?.into();
        if !parts.next()?.starts_with("HTTP/1.") || parts.next().is_some() {
            return None;
        }
        let mut headers = HashMap::new();
        for (i, line) in lines.enumerate() {
            let (key, value) = line.split_once(':')?;
            if i >= MAX_HEADERS || key.is_empty() {
                return None;
            }
            headers.insert(
                key.trim_matches(is_kt_whitespace).to_lowercase(),
                value.trim_matches(is_kt_whitespace).into(),
            );
        }
        Some(Self {
            method,
            target,
            headers,
        })
    }

    pub fn path(&self) -> &str {
        self.target.split('?').next().unwrap_or_default()
    }
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers.get(name).map(String::as_str)
    }
    pub fn query(&self, name: &str) -> Option<String> {
        let (_, q) = self.target.split_once('?')?;
        let (_, v) = q
            .split('&')
            .filter_map(|p| p.split_once('='))
            .find(|(k, _)| *k == name)?;
        url_decode(v).ok()
    }
    pub fn bearer(&self) -> Option<&str> {
        let (scheme, value) = self.header("authorization")?.split_once(' ')?;
        let token = value.trim_matches(is_kt_whitespace);
        (scheme.eq_ignore_ascii_case("bearer") && !token.is_empty()).then_some(token)
    }
    pub fn cookie(&self, name: &str) -> Option<&str> {
        self.header("cookie")?
            .split(';')
            .filter_map(|p| p.trim_matches(is_kt_whitespace).split_once('='))
            .find(|(k, _)| *k == name)
            .map(|(_, v)| v)
    }
    pub fn session(&self, token: &str) -> bool {
        !token.is_empty() && matches_token(&session_value(token), self.cookie(COOKIE))
    }
    /// Kotlin compares host and port, with Origin taking precedence over Referer.
    pub fn same_origin(&self) -> bool {
        let Some(host) = self.header("host") else { return false };
        self.header("origin")
            .or_else(|| self.header("referer"))
            .and_then(|s| s.split_once("://"))
            .is_some_and(|(_, rest)| rest.split('/').next().is_some_and(|h| h.eq_ignore_ascii_case(host)))
    }
    /// Run before inspecting the length or consuming a browser action body.
    pub fn authorize_action(&self, token: &str) -> Result<(), Failure> {
        if matches_token(token, self.bearer()) {
            return Ok(());
        }
        if !self.session(token) {
            return Err(UNAUTHORIZED);
        }
        if !self.same_origin() || !matches_token(&csrf_value(token), self.header("x-csrf")) {
            return Err(Failure(403, "forbidden"));
        }
        Ok(())
    }
    pub fn length(&self, max: usize) -> Result<usize, Failure> {
        let required = Failure(411, "content-length required");
        if self.header("transfer-encoding").is_some() {
            return Err(required);
        }
        let n = self
            .header("content-length")
            .and_then(to_long_or_null)
            .filter(|n| *n >= 0)
            .ok_or(required)?;
        if n > max as i64 {
            return Err(Failure(413, "body too large"));
        }
        Ok(n as usize)
    }
}

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub struct Failure(pub u16, pub &'static str);
pub const UNAUTHORIZED: Failure = Failure(401, "unauthorized");

pub fn session_value(token: &str) -> String {
    sha256_hex(format!("play-tracker session\n{token}"))
}
pub fn csrf_value(token: &str) -> String {
    sha256_hex(format!("play-tracker csrf\n{token}"))
}

pub fn matches_token(expected: &str, given: Option<&str>) -> bool {
    let Some(given) = given else { return false };
    if expected.is_empty() {
        return false;
    }
    // Compare all 32 digest bytes even on a mismatch at the first byte.
    let a = Sha256::digest(expected);
    let b = Sha256::digest(given);
    a.iter()
        .zip(b)
        .fold(0u8, |diff, (x, y)| diff | std::hint::black_box(x ^ y))
        == 0
}

pub fn reason(status: u16) -> &'static str {
    match status {
        200 => "OK",
        303 => "See Other",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        408 => "Request Timeout",
        411 => "Length Required",
        413 => "Payload Too Large",
        429 => "Too Many Requests",
        500 => "Internal Server Error",
        _ => "Error",
    }
}
pub(crate) fn sha256_hex(input: String) -> String {
    use std::fmt::Write;
    let mut out = String::with_capacity(64);
    for byte in Sha256::digest(input) {
        write!(out, "{byte:02x}").unwrap()
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    fn request(fields: &str) -> Head {
        Head::parse(format!("POST /a?t=x%20y&u=1 HTTP/1.1\r\n{fields}\r\n\r\n").as_bytes()).unwrap()
    }
    #[test]
    fn head_cookie_and_query() {
        let head = request("X-Y: z \r\nCookie: a=1; b=v; c=3");
        assert_eq!(head.method, "POST");
        assert_eq!(head.path(), "/a");
        assert_eq!(head.header("x-y"), Some("z"));
        assert_eq!(head.cookie("b"), Some("v"));
        assert_eq!(head.cookie("d"), None);
        assert_eq!(head.query("t").as_deref(), Some("x y"));
        assert_eq!(head.query("tt"), None);
        assert!(Head::parse(b"GET / HTTP/1.1\r\n").is_none());
        assert!(Head::parse(b"GET /\r\n\r\n").is_none());
    }
    #[test]
    fn bearer_and_token_comparison() {
        for value in ["Bearer abc", "bearer   abc "] {
            assert_eq!(request(&format!("Authorization: {value}")).bearer(), Some("abc"));
        }
        for value in ["Bearer ", "Bearerabc", "Basic abc"] {
            assert_eq!(request(&format!("Authorization: {value}")).bearer(), None);
        }
        assert!(matches_token("abc", Some("abc")));
        for given in [None, Some("abd"), Some("abcd"), Some("")] {
            assert!(!matches_token("abc", given));
        }
        assert!(!matches_token("", Some("")));
    }
    #[test]
    fn no_receiver_token_never_establishes_a_session() {
        let head = request(&format!("Cookie: {COOKIE}={}", session_value("")));
        assert!(!head.session(""));
        assert_eq!(head.authorize_action(""), Err(UNAUTHORIZED));
    }
    #[test]
    fn origin_and_csrf_are_both_required_for_cookie_actions() {
        let cookie = format!("Cookie: {COOKIE}={}\nHost: local:80", session_value("test"));
        let csrf = format!("X-CSRF: {}", csrf_value("test"));
        let good = format!("{cookie}\n{csrf}\nReferer: http://LOCAL:80/game/12");
        assert!(request(&good).authorize_action("test").is_ok());
        for fields in [
            format!("{cookie}\n{csrf}"),
            format!("{cookie}\nOrigin: http://local:80"),
            format!("{good}\nOrigin: http://local"),
        ] {
            assert_eq!(
                request(&fields).authorize_action("test"),
                Err(Failure(403, "forbidden"))
            );
        }
        assert!(request("Authorization: Bearer test").authorize_action("test").is_ok());
    }
}
