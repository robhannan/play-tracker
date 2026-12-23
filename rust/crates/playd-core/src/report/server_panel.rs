//! `report/ServerPanel.kt`: Settings' "This server" panel on the home server (address, collect runs, storage, time
//! zone, devices, log) and the `PLAYD_URL` checks.

use super::html::{Push, esc};
use super::report_data::fmt;
use crate::setup::sign_in_code;
use crate::text::{cmp_utf16, kt_is_blank, kt_trim, lowercase};
use crate::zone::{Instant, Zone};

/// `ServerStatus`.
#[derive(Clone, Debug)]
pub struct ServerStatus {
    pub urls: Vec<String>,
    pub last_run: Option<Instant>,
    pub next_run: Option<Instant>,
    pub observations: i64,
    pub db_bytes: i64,
    pub log: Vec<String>,
    pub zone: Zone,
    pub zone_from_settings: bool,
    pub default_zone: Zone,
}

pub const PATH: &str = "/v1/server";

/// The parts of `(https?)://([a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?)(?::([0-9]{1,5}))?/?` matched in full.
fn url_parts(s: &str) -> Option<(&str, &str, &str)> {
    let (scheme, rest) = if let Some(r) = s.strip_prefix("https://") {
        ("https", r)
    } else {
        ("http", s.strip_prefix("http://")?)
    };
    let rest = rest.strip_suffix('/').unwrap_or(rest);
    let (host, port) = match rest.split_once(':') {
        Some((h, p)) => (h, p),
        None => (rest, ""),
    };
    let hb = host.as_bytes();
    let host_ok = (1..=253).contains(&hb.len())
        && hb
            .iter()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == b'.' || *c == b'-')
        && (hb[0].is_ascii_lowercase() || hb[0].is_ascii_digit())
        && (hb[hb.len() - 1].is_ascii_lowercase() || hb[hb.len() - 1].is_ascii_digit());
    let port_ok = (rest.contains(':') && (1..=5).contains(&port.len()) && port.bytes().all(|c| c.is_ascii_digit()))
        || !rest.contains(':');
    (host_ok && port_ok).then_some((scheme, host, port))
}

/// `baseUrl`: `scheme://host[:port]` from a `PLAYD_URL` value, or None when it is not such an address.
pub fn base_url(value: Option<&str>) -> Option<String> {
    let v = lowercase(kt_trim(value?));
    let (scheme, host, port) = url_parts(&v)?;
    if host.contains("..") {
        return None;
    }
    if !port.is_empty() && (port.starts_with('0') || !(1..=65535).contains(&port.parse::<i32>().ok()?)) {
        return None;
    }
    Some(if port.is_empty() {
        format!("{scheme}://{host}")
    } else {
        format!("{scheme}://{host}:{port}")
    })
}

/// `baseUrls`: every address of `PLAYD_URL` (comma, space or tab separated), each once; an error names a bad one.
pub fn base_urls(value: Option<&str>) -> Result<Vec<String>, String> {
    let mut out: Vec<String> = Vec::new();
    for it in value.unwrap_or("").split([',', ' ', '\t']).filter(|s| !kt_is_blank(s)) {
        let u = base_url(Some(it))
            .ok_or_else(|| format!("PLAYD_URL: \"{it}\" is not an address like http://192.168.1.20:8473"))?;
        if !out.contains(&u) {
            out.push(u);
        }
    }
    Ok(out)
}

pub fn pair_qr(base: &str, phone_token: &str, tailscale: Option<&str>) -> Option<super::qr::Code> {
    let (scheme, host, port) = url_parts(base)?;
    if scheme != "http" {
        return None;
    }
    super::phone_pair::qr(
        host,
        if port.is_empty() { 80 } else { port.parse().ok()? },
        phone_token,
        tailscale,
    )
}

/// What the 3DS types to reach this server (WP17): `host[:port]` of an `http` address whose host is a private IPv4
/// one, as the phone's pairing requires ([`super::phone_pair::lan_host`]); None for any other address.
pub fn lan_address(base: &str) -> Option<&str> {
    let (scheme, host, _) = url_parts(base)?;
    (scheme == "http" && super::phone_pair::lan_host(host) == Some(host)).then(|| host_port(base))
}

/// One path segment per horizontal run, with a four-module quiet zone on every edge.
pub fn svg(code: &super::qr::Code) -> String {
    use std::fmt::Write;
    let n = code.size + 8;
    let mut path = String::new();
    for y in 0..code.size {
        let mut x = 0;
        while x < code.size {
            if !code.dark(x, y) {
                x += 1;
                continue;
            }
            let start = x;
            while code.dark(x, y) {
                x += 1
            }
            let len = x - start;
            write!(path, "M{} {}h{len}v1h-{len}z", start + 4, y + 4).unwrap();
        }
    }
    format!(
        r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {n} {n}" shape-rendering="crispEdges" role="img" aria-label="QR code"><rect width="{n}" height="{n}" fill="#fff"/><path d="{path}" fill="#000"/></svg>"##
    )
}

pub fn host_port(base: &str) -> &str {
    base.split_once("://").map_or(base, |(_, r)| r)
}

pub fn sign_in_link(base: &str, code: &str) -> String {
    format!("{base}/?code={}", sign_in_code::normalise(code))
}

pub const CSS: &str = concat!(
    ".qr{display:inline-block;width:240px;max-width:100%;margin:8px 0;border-radius:8px;overflow:hidden}.qr svg{display:block;width:100%;height:auto}",
    ".server-log{max-height:24em;overflow:auto;white-space:pre-wrap;font-size:.8rem;margin:8px 0 0}"
);

pub fn render(sb: &mut String, s: &ServerStatus, now: Instant, zone: &Zone) {
    sb.a("<style>")
        .a(CSS)
        .a("</style><h3 id=\"server\">This server</h3><div class=\"cards\">");

    sb.a("<div class=\"card\"><h3>Address</h3>");
    if s.urls.is_empty() {
        sb.a("<p class=\"muted\">Not set. Pairing and sign-in links use the address this browser opened.</p>");
        sb.a("<p class=\"muted small\">Set <code>PLAYD_URL</code> in the compose file (for example <code>http://192.168.1.20:8473</code>) so they always use the right one.</p>");
    } else {
        for u in &s.urls {
            sb.a("<p><a href=\"").a(esc(u)).a("/\">").a(esc(u)).a("</a></p>");
        }
        sb.a("<p class=\"muted small\">From <code>PLAYD_URL</code>. Pairing and sign-in links use it.</p>");
    }
    sb.a("</div>");

    sb.a("<div class=\"card\"><h3>Collect runs</h3><p>Last started: ");
    match s.last_run {
        None => sb.a("<span class=\"muted\">not yet</span>"),
        Some(r) => sb
            .a(esc(&fmt::date_time(r, zone)))
            .a(" <span class=\"muted\">(")
            .a(esc(&fmt::ago(r, now)))
            .a(")</span>"),
    };
    sb.a("</p><p>Next: ");
    match s.next_run {
        None => sb.a("<span class=\"muted\">not booked</span>"),
        Some(n) => sb.a("about ").a(esc(&fmt::clock(n, zone))),
    };
    sb.a("</p><p class=\"muted small\">Every hour, plus a catch-up run after a sign-in or a saved key.</p></div>");

    sb.a("<div class=\"card\"><h3>Storage</h3><p>Observations stored: ")
        .a(grouped(s.observations));
    sb.a("</p><p>Database: ")
        .a(esc(&megabytes(s.db_bytes)))
        .a("</p><p class=\"muted small\">Back up the data volume, or let the Mac agent keep a copy.</p></div>");

    sb.a("<div class=\"card\" id=\"server-zone\"><h3>Time zone</h3><p>Days and weeks are counted in <strong>")
        .a(esc(s.zone.id()))
        .a("</strong>");
    sb.a(if s.zone_from_settings {
        " (chosen here)."
    } else {
        " (the machine's <code>TZ</code>)."
    })
    .a("</p>");
    sb.a("<form class=\"setup\" data-server-zone><label class=\"setup-field\"><span>Time zone</span><input name=\"zone\" list=\"zone-ids\" autocomplete=\"off\" ");
    sb.a("autocapitalize=\"off\" spellcheck=\"false\" placeholder=\"")
        .a(esc(s.default_zone.id()))
        .a("\" value=\"");
    sb.a(if s.zone_from_settings {
        esc(s.zone.id())
    } else {
        String::new()
    })
    .a("\"></label>");
    sb.a("<datalist id=\"zone-ids\">");
    for id in zone_ids() {
        sb.a("<option value=\"").a(&id).a("\">");
    }
    sb.a("</datalist><p class=\"muted small\">A name like Europe/Paris or America/New_York. Leave it empty to use the machine's (");
    sb.a(esc(s.default_zone.id())).a("). Saving rebuilds every play day from the stored observations; Nintendo's days stay as Nintendo dated them.</p>");
    sb.a("<p><button type=\"submit\" class=\"signin-btn\">Save</button> <span class=\"setup-msg\" role=\"status\"></span></p></form></div>");

    sb.a("<div class=\"card\" id=\"server-devices\"><h3>Devices</h3><p>Sign another browser in, or pair the Playd phone app or the 3DS uploader.</p>");
    sb.a("<p><button type=\"button\" class=\"signin-btn\" data-server-action=\"sign-in\">Sign in another device</button> ");
    sb.a("<button type=\"button\" class=\"signin-btn\" data-server-action=\"pair\">Pair a phone</button> ");
    sb.a("<button type=\"button\" class=\"signin-btn\" data-server-action=\"pair-3ds\">Pair a 3DS</button></p>");
    sb.a("<div data-server-qr hidden><div class=\"qr\" data-qr></div><p data-server-note></p></div>");
    sb.a("<p class=\"setup-msg\" data-server-msg role=\"status\"></p></div>");
    sb.a("</div>");

    sb.a("<details class=\"diagnostic\"><summary>Log</summary><pre class=\"server-log\">");
    if s.log.is_empty() {
        sb.a("Nothing logged yet");
    } else {
        let newest_first: Vec<&str> = s.log.iter().rev().map(String::as_str).collect();
        sb.a(esc(&newest_first.join("\n")));
    }
    sb.a("</pre><p class=\"muted small\">Newest first. <code>docker logs playd</code> has all of it.</p></details>");
}

/// `ZoneId.getAvailableZoneIds()` in the nine region areas, plus `UTC`, sorted. Here from jiff's bundled database;
/// see `rust/golden/README.md` for how that list compares with the JDK's.
pub fn zone_ids() -> Vec<String> {
    const AREAS: [&str; 9] = [
        "Africa",
        "America",
        "Antarctica",
        "Asia",
        "Atlantic",
        "Australia",
        "Europe",
        "Indian",
        "Pacific",
    ];
    let mut ids: Vec<String> = jiff::tz::db()
        .available()
        .map(|n| n.as_str().to_string())
        .filter(|id| id.contains('/') && AREAS.contains(&id.split('/').next().unwrap_or("")))
        .collect();
    ids.push("UTC".into());
    ids.sort_by(|a, b| cmp_utf16(a, b));
    ids.dedup();
    ids
}

/// `String.format(Locale.UK, "%,d", n)`.
pub fn grouped(n: i64) -> String {
    let digits = n.unsigned_abs().to_string();
    let mut out = String::new();
    for (i, c) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(c);
    }
    if n < 0 { format!("-{out}") } else { out }
}

/// `String.format(Locale.UK, "%.1f MB", bytes / 1_000_000.0)`: half up, as `Formatter` rounds.
pub fn megabytes(bytes: i64) -> String {
    format!("{} MB", half_up_1(bytes as f64 / 1_000_000.0))
}

/// One decimal place, rounding the double's exact decimal value half up (`java.util.Formatter`'s `%.1f`).
fn half_up_1(x: f64) -> String {
    // The shortest repr Rust prints is what `Double.toString` would round from; Java's Formatter uses the exact
    // binary value via BigDecimal. Formatting with plenty of digits first and rounding that is the same for any
    // byte count over 1e6 (a terminating decimal of at most 6 places).
    let s = format!("{x:.6}");
    let (int, frac) = s.split_once('.').unwrap_or((&s, "0"));
    let mut tenths: i128 =
        int.trim_start_matches('-').parse::<i128>().unwrap_or(0) * 10 + i128::from(frac.as_bytes()[0] - b'0');
    if frac.as_bytes().get(1).is_some_and(|d| *d >= b'5') {
        tenths += 1;
    }
    let sign = if s.starts_with('-') && tenths != 0 { "-" } else { "" };
    format!("{sign}{}.{}", tenths / 10, tenths % 10)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base_url_takes_only_an_address() {
        assert_eq!(
            base_url(Some(" HTTP://Box.Local:8473/ ")).as_deref(),
            Some("http://box.local:8473")
        );
        assert_eq!(
            base_url(Some("https://playd.example.com")).as_deref(),
            Some("https://playd.example.com")
        );
        for bad in [
            "ftp://x",
            "http://",
            "http://-x",
            "http://a..b",
            "http://x:0",
            "http://x:08473",
            "http://x:70000",
            "http://x/path",
            "http://x:",
        ] {
            assert_eq!(base_url(Some(bad)), None, "{bad}");
        }
        assert_eq!(
            base_urls(Some("http://a:1, http://a:1\thttp://b")).unwrap(),
            vec!["http://a:1", "http://b"]
        );
        assert!(base_urls(Some("nope")).is_err());
    }

    #[test]
    fn lan_address_is_a_private_ipv4_http_address() {
        assert_eq!(lan_address("http://192.168.1.20:8473"), Some("192.168.1.20:8473"));
        assert_eq!(lan_address("http://10.0.0.2"), Some("10.0.0.2"));
        assert_eq!(lan_address("http://100.64.0.1:8473"), Some("100.64.0.1:8473"));
        for bad in [
            "https://192.168.1.20:8473",
            "http://8.8.8.8:8473",
            "http://box.local:8473",
        ] {
            assert_eq!(lan_address(bad), None, "{bad}");
        }
    }

    #[test]
    fn numbers_format_like_locale_uk() {
        assert_eq!(grouped(38), "38");
        assert_eq!(grouped(1_234_567), "1,234,567");
        assert_eq!(megabytes(1_048_576), "1.0 MB");
        assert_eq!(megabytes(1_050_000), "1.1 MB");
        assert_eq!(megabytes(0), "0.0 MB");
    }
}
