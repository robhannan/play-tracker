//! `java.net.URI(String)` as JDK 17 parses it (RFC 2396 with Java's deviations), for the parts `ArtUrls` reads: whether
//! it parses at all, the scheme, user info, a server-based host, the port, the raw path and query.
//!
//! What matters, and is followed exactly: which characters each component allows (with `%hh` escapes, and "other"
//! characters above U+0080 that are neither ISO controls nor space separators), the scheme rule, the hostname grammar
//! (labels of letters, digits and inner dashes; a last label of several starting with a letter), and the fallback to a
//! registry-based authority (no host) when a server-based parse fails. IPv4 and IPv6 hosts are parsed loosely: no image
//! host is an address, so every caller treats them like no host at all.

/// The parts of a parsed URI.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Uri {
    pub scheme: Option<String>,
    pub user_info: Option<String>,
    /// A server-based host (hostname, IPv4 or `[IPv6]`); `None` for a registry-based or no authority.
    pub host: Option<String>,
    /// -1 when none.
    pub port: i32,
    /// `None` for an opaque URI (`mailto:x`).
    pub raw_path: Option<String>,
    pub raw_query: Option<String>,
    pub raw_fragment: Option<String>,
}

/// The URI could not be parsed (`URISyntaxException`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Malformed;

type R<T> = Result<T, Malformed>;

// Character classes as `java.net.URI` builds its masks.
const ALPHA: u8 = 1;
const DIGIT: u8 = 2;
const MARK: u8 = 4;
const ESCAPED: u8 = 8;

fn in_set(c: char, set: &str) -> bool {
    c.is_ascii() && c != '\0' && set.contains(c)
}

#[derive(Clone, Copy)]
struct Mask {
    flags: u8,
    extra: &'static str,
}

const MARKS: &str = "-_.!~*'()";
const URIC: Mask = Mask {
    flags: ALPHA | DIGIT | MARK | ESCAPED,
    extra: ";/?:@&=+$,[]",
};
const PATH: Mask = Mask {
    flags: ALPHA | DIGIT | MARK | ESCAPED,
    extra: ":@&=+$,;/",
};
const USERINFO: Mask = Mask {
    flags: ALPHA | DIGIT | MARK | ESCAPED,
    extra: ";:&=+$,",
};
const REG_NAME: Mask = Mask {
    flags: ALPHA | DIGIT | MARK | ESCAPED,
    extra: "$,;:@&=+",
};
const SERVER: Mask = Mask {
    flags: ALPHA | DIGIT | MARK | ESCAPED,
    extra: ";:&=+$,-.:@[]",
};
const SERVER_PERCENT: Mask = Mask {
    flags: ALPHA | DIGIT | MARK | ESCAPED,
    extra: ";:&=+$,-.:@[]%",
};
const SCHEME: Mask = Mask {
    flags: ALPHA | DIGIT,
    extra: "+-.",
};
const ALNUM: Mask = Mask {
    flags: ALPHA | DIGIT,
    extra: "",
};
const ALNUM_DASH: Mask = Mask {
    flags: ALPHA | DIGIT,
    extra: "-",
};
const DIGITS: Mask = Mask {
    flags: DIGIT,
    extra: "",
};
const IPV6: Mask = Mask {
    flags: DIGIT,
    extra: "abcdefABCDEF:.",
};

fn matches(c: char, m: Mask) -> bool {
    (m.flags & ALPHA != 0 && c.is_ascii_alphabetic())
        || (m.flags & DIGIT != 0 && c.is_ascii_digit())
        || (m.flags & MARK != 0 && in_set(c, MARKS))
        || in_set(c, m.extra)
}

struct Parser<'a> {
    s: &'a [char],
}

impl Parser<'_> {
    fn at(&self, p: usize, c: char) -> bool {
        self.s.get(p) == Some(&c)
    }

    fn text(&self, a: usize, b: usize) -> String {
        self.s[a..b].iter().collect()
    }

    /// `scan(start, end, err, stop)`: the first index of a `stop` char, `end` when none; `None` when an `err` char comes first.
    fn scan_stop(&self, start: usize, end: usize, err: &str, stop: &str) -> Option<usize> {
        let mut p = start;
        while p < end {
            let c = self.s[p];
            if err.contains(c) {
                return None;
            }
            if stop.contains(c) {
                break;
            }
            p += 1;
        }
        Some(p)
    }

    /// `scanEscape`: a `%hh` (an error when malformed) or a visible character above U+0080.
    fn scan_escape(&self, p: usize, end: usize) -> R<usize> {
        let c = self.s[p];
        if c == '%' {
            if p + 3 <= end && self.s[p + 1].is_ascii_hexdigit() && self.s[p + 2].is_ascii_hexdigit() {
                return Ok(p + 3);
            }
            return Err(Malformed);
        }
        // Java compares UTF-16 units: `c > 128`, so U+0080 itself is not allowed; a pair's surrogates both pass
        if (c as u32) > 128 && !crate::kt::is_space_char(c) && !crate::kt::is_iso_control(c) {
            return Ok(p + 1);
        }
        Ok(p)
    }

    /// `scan(start, end, lowMask, highMask)`: how far the characters fit the mask.
    fn scan(&self, start: usize, end: usize, m: Mask) -> R<usize> {
        let mut p = start;
        while p < end {
            if matches(self.s[p], m) {
                p += 1;
                continue;
            }
            if m.flags & ESCAPED != 0 {
                let q = self.scan_escape(p, end)?;
                if q > p {
                    p = q;
                    continue;
                }
            }
            break;
        }
        Ok(p)
    }

    fn check(&self, start: usize, end: usize, m: Mask) -> R<()> {
        if self.scan(start, end, m)? < end {
            Err(Malformed)
        } else {
            Ok(())
        }
    }

    fn parse(&self, u: &mut Uri) -> R<()> {
        let n = self.s.len();
        let mut p;
        match self.scan_stop(0, n, "/?#", ":") {
            Some(c) if self.at(c, ':') => {
                if c == 0 || !self.s[0].is_ascii_alphabetic() {
                    return Err(Malformed);
                }
                self.check(1, c, SCHEME)?;
                u.scheme = Some(self.text(0, c));
                p = c + 1;
                if self.at(p, '/') {
                    p = self.hierarchical(p, u)?;
                } else {
                    let q = self.scan_stop(p, n, "", "#").expect("no error chars");
                    if q <= p {
                        return Err(Malformed);
                    }
                    self.check(p, q, URIC)?;
                    p = q;
                }
            }
            _ => p = self.hierarchical(0, u)?,
        }
        if self.at(p, '#') {
            self.check(p + 1, n, URIC)?;
            u.raw_fragment = Some(self.text(p + 1, n));
            p = n;
        }
        if p < n { Err(Malformed) } else { Ok(()) }
    }

    fn hierarchical(&self, start: usize, u: &mut Uri) -> R<usize> {
        let n = self.s.len();
        let mut p = start;
        if self.at(p, '/') && self.at(p + 1, '/') {
            p += 2;
            let q = self.scan_stop(p, n, "", "/?#").expect("no error chars");
            if q > p {
                p = self.authority(p, q, u)?;
            } else if q >= n {
                return Err(Malformed);
            }
        }
        let q = self.scan_stop(p, n, "", "?#").expect("no error chars");
        self.check(p, q, PATH)?;
        u.raw_path = Some(self.text(p, q));
        p = q;
        if self.at(p, '?') {
            p += 1;
            let q = self.scan_stop(p, n, "", "#").expect("no error chars");
            self.check(p, q, URIC)?;
            u.raw_query = Some(self.text(p, q));
            p = q;
        }
        Ok(p)
    }

    fn authority(&self, start: usize, n: usize, u: &mut Uri) -> R<usize> {
        // JDK's `scan(p, n, "]") > p` is true for any authority not starting with `]`, so `%` is a server character
        let server_mask = if self.s[start] != ']' { SERVER_PERCENT } else { SERVER };
        let server_chars = self.scan(start, n, server_mask)? == n;
        let reg_chars = self.scan(start, n, REG_NAME)? == n;
        if reg_chars && !server_chars {
            return Ok(n);
        }
        // a server-based parse that fails falls back to a registry-based authority (no host) when its characters allow one
        let server_ok = server_chars && {
            let mut tmp = Uri {
                port: -1,
                ..Uri::default()
            };
            let ok = matches!(self.server(start, n, &mut tmp), Ok(end) if end >= n);
            if ok {
                u.user_info = tmp.user_info;
                u.host = tmp.host;
                u.port = tmp.port;
            }
            ok
        };
        if !server_ok && !reg_chars {
            return Err(Malformed);
        }
        Ok(n)
    }

    fn server(&self, start: usize, n: usize, u: &mut Uri) -> R<usize> {
        let mut p = start;
        if let Some(q) = self.scan_stop(p, n, "/?#", "@")
            && self.at(q, '@')
            && q < n
        {
            self.check(p, q, USERINFO)?;
            u.user_info = Some(self.text(p, q));
            p = q + 1;
        }
        if self.at(p, '[') {
            let q = self.scan_stop(p + 1, n, "/?#", "]").ok_or(Malformed)?;
            if q <= p + 1 || !self.at(q, ']') {
                return Err(Malformed);
            }
            self.check(p + 1, q, IPV6).or_else(|_| {
                // a `%` scope id: letters, digits, `_` and `.` after it
                let r = self.scan_stop(p + 1, q, "", "%").expect("no error chars");
                self.check(p + 1, r, IPV6)?;
                if r + 1 >= q {
                    return Err(Malformed);
                }
                self.check(
                    r + 1,
                    q,
                    Mask {
                        flags: ALPHA | DIGIT,
                        extra: "_.",
                    },
                )
            })?;
            u.host = Some(self.text(p, q + 1));
            p = q + 1;
        } else {
            let q = self.ipv4(p, n);
            p = match q {
                Some(q) => {
                    u.host = Some(self.text(p, q));
                    q
                }
                None => self.hostname(p, n, u)?,
            };
        }
        if self.at(p, ':') && p < n {
            p += 1;
            let q = self.scan_stop(p, n, "", "/").expect("no error chars");
            if q > p {
                self.check(p, q, DIGITS)?;
                u.port = self.text(p, q).parse::<i32>().map_err(|_| Malformed)?;
                p = q;
            }
        }
        if p < n { Err(Malformed) } else { Ok(p) }
    }

    /// `parseIPv4Address`: four dotted bytes, followed by the end or `:`; `None` when it is not one (then a hostname is tried).
    fn ipv4(&self, start: usize, n: usize) -> Option<usize> {
        let m = self
            .scan(
                start,
                n,
                Mask {
                    flags: DIGIT,
                    extra: ".",
                },
            )
            .ok()?;
        if m <= start {
            return None;
        }
        let mut p = start;
        for i in 0..4 {
            let q = self.scan(p, m, DIGITS).ok()?;
            if q <= p || self.text(p, q).parse::<u64>().map_or(true, |v| v > 255) {
                return None;
            }
            p = q;
            if i < 3 {
                if !self.at(p, '.') || p >= m {
                    return None;
                }
                p += 1;
            }
        }
        if p < m {
            return None;
        }
        if p < n && self.s[p] != ':' {
            return None;
        }
        Some(p)
    }

    /// `parseHostname`.
    fn hostname(&self, start: usize, n: usize, u: &mut Uri) -> R<usize> {
        let mut p = start;
        let mut last: Option<usize> = None;
        loop {
            let q = self.scan(p, n, ALNUM)?;
            if q <= p {
                break;
            }
            last = Some(p);
            p = q;
            let q = self.scan(p, n, ALNUM_DASH)?;
            if q > p {
                if self.s[q - 1] == '-' {
                    return Err(Malformed);
                }
                p = q;
            }
            if !(self.at(p, '.') && p < n) {
                break;
            }
            p += 1;
            if p >= n {
                break;
            }
        }
        if p < n && !self.at(p, ':') {
            return Err(Malformed);
        }
        let l = last.ok_or(Malformed)?;
        if l > start && !self.s[l].is_ascii_alphabetic() {
            return Err(Malformed);
        }
        u.host = Some(self.text(start, p));
        Ok(p)
    }
}

/// `new URI(s)`.
pub fn parse(s: &str) -> Result<Uri, Malformed> {
    let chars: Vec<char> = s.chars().collect();
    let mut u = Uri {
        port: -1,
        ..Uri::default()
    };
    Parser { s: &chars }.parse(&mut u)?;
    Ok(u)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn host(s: &str) -> Option<String> {
        parse(s).unwrap().host
    }

    #[test]
    fn parts() {
        let u = parse("https://user@cdn2.steamgriddb.com:443/grid/a.png?x=1#f").unwrap();
        assert_eq!(u.scheme.as_deref(), Some("https"));
        assert_eq!(u.user_info.as_deref(), Some("user"));
        assert_eq!(u.host.as_deref(), Some("cdn2.steamgriddb.com"));
        assert_eq!(u.port, 443);
        assert_eq!(u.raw_path.as_deref(), Some("/grid/a.png"));
        assert_eq!(u.raw_query.as_deref(), Some("x=1"));
        assert_eq!(u.raw_fragment.as_deref(), Some("f"));
        let o = parse("mailto:a@b").unwrap();
        assert_eq!((o.host, o.raw_path), (None, None));
        assert_eq!(parse("").unwrap().raw_path.as_deref(), Some(""));
        assert_eq!(parse("https://a.com").unwrap().raw_path.as_deref(), Some(""));
    }

    #[test]
    fn hosts_follow_the_hostname_grammar_or_fall_back_to_a_registry_authority() {
        assert_eq!(host("http://Example.COM./x").as_deref(), Some("Example.COM."));
        assert_eq!(host("http://a_b.com/x"), None);
        assert_eq!(host("http://a-.com/x"), None);
        assert_eq!(host("http://a.1com/x"), None);
        assert_eq!(host("http://bücher.de/x"), None);
        assert_eq!(host("http://1.2.3.4/x").as_deref(), Some("1.2.3.4"));
        assert_eq!(host("http://1.2.3/x"), None);
        assert_eq!(host("http://h.com:99999999999/x"), None);
        assert_eq!(parse("http://h.com:/x").unwrap().port, -1);
        assert_eq!(host("http://[::1]/x").as_deref(), Some("[::1]"));
    }

    #[test]
    fn illegal_characters_and_bad_escapes_fail() {
        for bad in [
            "https://a.com/a b",
            "https://a.com/%zz",
            "https://a.com/x?%4",
            ":x",
            "1a:b",
            "https://a.com/x#a#b",
            "https://a.com/\u{80}",
            "https://a.com/\u{a0}",
            "https://a.com/a\"b",
            "https://a.com/a<b",
            "https://a.com/a|b",
            "https://a.com/a\\b",
            "https://a.com/a{b",
            "//",
            "https:",
        ] {
            assert_eq!(parse(bad), Err(Malformed), "{bad}");
        }
        assert!(parse("https://a.com/é/😀?q=é").is_ok());
        assert!(parse("https://a.com/%2F").is_ok());
        assert!(parse("https://a.com/x?a=[1]").is_ok());
    }
}
