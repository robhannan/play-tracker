//! `ArtUrls.icon` and `ArtUrls.normalize` (`core/art/Art.kt`): the achievement icon addresses the parsers store.
//!
//! A local port so R2c does not depend on R2d's `art` module, which is written at the same time; once both are merged, this
//! should call `art`'s `normalize` and the duplicate go (R2c's findings say so). `java.net.URI` is read only as far as these
//! addresses need: a hierarchical `scheme://authority/path?query#fragment`, refused for the characters `URI` refuses.

use super::jregex::Regex;
use crate::text::{is_digit, is_letter_or_digit, lowercase};
use std::sync::LazyLock;

pub const MAX_URL: usize = 512;

/// `ArtUrls.IMG_HOSTS`.
pub const IMG_HOSTS: [&str; 15] = [
    "cdn2.steamgriddb.com",
    "images.igdb.com",
    "cdn.cloudflare.steamstatic.com",
    "cdn.akamai.steamstatic.com",
    "image.api.playstation.com",
    "store-images.s-microsoft.com",
    "images-eds.xboxlive.com",
    "images-eds-ssl.xboxlive.com",
    "psnobj.prod.dl.playstation.net",
    "image-ssl.xboxlive.com",
    "lh3.googleusercontent.com",
    "lh3.ggpht.com",
    "lh4.ggpht.com",
    "lh5.ggpht.com",
    "lh6.ggpht.com",
];

pub const IMG_SUFFIXES: [&str; 2] = ["nintendo.net", "nintendo.com"];

const STEAM_ALIASES: [&str; 5] = [
    "cdn.fastly.steamstatic.com",
    "cdn.cloudflare.steamstatic.com",
    "steamcdn-a.akamaihd.net",
    "media.steampowered.com",
    "cdn.steamstatic.com",
];
const STEAM_ICON_HOST: &str = "cdn.akamai.steamstatic.com";

static SIGNED: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new("(?i)(^|&)(x-amz-[a-z-]+|signature|sig|token|expires|policy|key-pair-id|auth|hdnts|hmac|se|sp)=")
});

/// The parts of a `java.net.URI` these checks read.
#[derive(Debug, PartialEq)]
struct Uri {
    scheme: Option<String>,
    user_info: Option<String>,
    host: Option<String>,
    port: i32,
    raw_path: Option<String>,
    raw_query: Option<String>,
}

fn uri(raw: &str) -> Option<Uri> {
    // characters `URI` refuses anywhere, and a % not followed by two hex digits
    let b: Vec<char> = raw.chars().collect();
    for (i, &c) in b.iter().enumerate() {
        if c.is_ascii_control()
            || matches!(c, ' ' | '"' | '<' | '>' | '\\' | '^' | '`' | '{' | '|' | '}')
            || c.is_whitespace()
        {
            return None;
        }
        if c == '%'
            && !(b.get(i + 1).is_some_and(char::is_ascii_hexdigit) && b.get(i + 2).is_some_and(char::is_ascii_hexdigit))
        {
            return None;
        }
    }
    let (rest, _fragment) = match raw.split_once('#') {
        Some((r, f)) => (r, Some(f)),
        None => (raw, None),
    };
    let scheme_end = rest.find(':').filter(|&i| {
        let s = &rest[..i];
        s.chars().next().is_some_and(|c| c.is_ascii_alphabetic())
            && s.chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.'))
            && !rest[..i].contains(['/', '?'])
    });
    let (scheme, after) = match scheme_end {
        Some(i) => (Some(rest[..i].to_string()), &rest[i + 1..]),
        None => (None, rest),
    };
    if scheme.is_some() && !after.starts_with('/') {
        // opaque (`mailto:x`): no host, no path
        return Some(Uri {
            scheme,
            user_info: None,
            host: None,
            port: -1,
            raw_path: None,
            raw_query: None,
        });
    }
    let (hier, query) = match after.split_once('?') {
        Some((h, q)) => (h, Some(q.to_string())),
        None => (after, None),
    };
    let (authority, path) = match hier.strip_prefix("//") {
        Some(a) => match a.find('/') {
            Some(i) => (Some(&a[..i]), &a[i..]),
            None => (Some(a), ""),
        },
        None => (None, hier),
    };
    let (mut user_info, mut host, mut port) = (None, None, -1);
    if let Some(auth) = authority {
        let (ui, hp) = match auth.rsplit_once('@') {
            Some((u, h)) => (Some(u.to_string()), h),
            None => (None, auth),
        };
        let (h, p) = match hp.rsplit_once(':') {
            Some((h, p)) => (h, Some(p)),
            None => (hp, None),
        };
        let host_ok = !h.is_empty()
            && h.split('.').all(|l| !l.is_empty() || h.ends_with('.'))
            && h.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '.')
            && !h.starts_with(['-', '.']);
        let port_ok = p.is_none_or(|p| p.is_empty() || p.chars().all(|c| c.is_ascii_digit()));
        if host_ok && port_ok {
            // server-based authority; otherwise `URI` keeps it registry-based and `host` is null
            user_info = ui;
            host = Some(h.to_string());
            port = p.filter(|p| !p.is_empty()).and_then(|p| p.parse().ok()).unwrap_or(-1);
        }
    }
    Some(Uri {
        scheme,
        user_info,
        host,
        port,
        raw_path: Some(path.to_string()),
        raw_query: query,
    })
}

pub fn host_allowed(host: Option<&str>) -> bool {
    let Some(h) = host else { return false };
    let h = lowercase(h);
    IMG_HOSTS.contains(&h.as_str()) || IMG_SUFFIXES.iter().any(|s| h.ends_with(&format!(".{s}")))
}

/// `ArtUrls.normalize`: https (http upgraded), an allowed host, no credentials, no signed query, no fragment, at most
/// [`MAX_URL`] UTF-16 units; `None` otherwise.
pub fn normalize(url: Option<&str>) -> Option<String> {
    let raw = crate::text::kt_trim(url.unwrap_or(""));
    if raw.is_empty() || super::kt_len(raw) > MAX_URL {
        return None;
    }
    let u = uri(raw)?;
    let scheme = u.scheme.as_deref().map(lowercase);
    if scheme.as_deref() != Some("https") && scheme.as_deref() != Some("http") {
        return None;
    }
    if u.user_info.is_some() || !host_allowed(u.host.as_deref()) {
        return None;
    }
    if u.port != -1 && u.port != 443 && u.port != 80 {
        return None;
    }
    if let Some(q) = &u.raw_query
        && SIGNED.is_match(q)
    {
        return None;
    }
    let path = u.raw_path.filter(|p| p.starts_with('/'))?;
    let q = u
        .raw_query
        .filter(|q| !q.is_empty())
        .map(|q| format!("?{q}"))
        .unwrap_or_default();
    Some(format!("https://{}{path}{q}", lowercase(u.host.as_deref()?)))
}

/// `ArtUrls.icon(url, steamAppId)`: Steam's other hosts mapped to the allowed one, a bare Steam hash expanded, the plain
/// Xbox 360 image host moved to its TLS name, then [`normalize`].
pub fn icon(url: Option<&str>, steam_app_id: Option<&str>) -> Option<String> {
    let raw = crate::text::kt_trim(url.unwrap_or(""));
    if raw.is_empty() {
        return None;
    }
    if let Some(app) = steam_app_id
        && !raw.contains('/')
        && !raw.contains(':')
        && app.chars().all(is_digit)
        && raw
            .chars()
            .all(|c| is_letter_or_digit(c) || matches!(c, '_' | '.' | '-'))
    {
        let file = if raw.contains('.') {
            raw.to_string()
        } else {
            format!("{raw}.jpg")
        };
        return normalize(Some(&format!(
            "https://{STEAM_ICON_HOST}/steamcommunity/public/images/apps/{app}/{file}"
        )));
    }
    let u = uri(raw)?;
    let host = u.host.as_deref().map(lowercase);
    let query = u.raw_query.as_ref().map(|q| format!("?{q}")).unwrap_or_default();
    let path = u.raw_path.clone().unwrap_or_default();
    if let Some(h) = &host
        && STEAM_ALIASES.contains(&h.as_str())
        && path.starts_with("/steamcommunity/")
    {
        return normalize(Some(&format!("https://{STEAM_ICON_HOST}{path}{query}")));
    }
    if host.as_deref() == Some("image.xboxlive.com") {
        return normalize(Some(&format!("https://image-ssl.xboxlive.com{path}{query}")));
    }
    normalize(Some(raw))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn addresses_as_art_urls_gives_them() {
        assert_eq!(
            icon(
                Some("https://cdn.fastly.steamstatic.com/steamcommunity/public/images/apps/4000/a.jpg"),
                None
            )
            .as_deref(),
            Some("https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/4000/a.jpg")
        );
        assert_eq!(
            icon(Some("aaa111"), Some("4000")).as_deref(),
            Some("https://cdn.akamai.steamstatic.com/steamcommunity/public/images/apps/4000/aaa111.jpg")
        );
        assert_eq!(
            icon(Some("http://image.xboxlive.com/global/t.1/ach/0/2"), None).as_deref(),
            Some("https://image-ssl.xboxlive.com/global/t.1/ach/0/2")
        );
        assert_eq!(
            normalize(Some("HTTP://PSNOBJ.prod.dl.playstation.net/x.png#f")).as_deref(),
            Some("https://psnobj.prod.dl.playstation.net/x.png")
        );
        assert_eq!(normalize(Some("https://evil.example/x.png")), None);
        assert_eq!(normalize(Some("https://u@images.igdb.com/x.png")), None);
        assert_eq!(normalize(Some("https://images.igdb.com:8443/x.png")), None);
        assert_eq!(normalize(Some("https://images.igdb.com/x.png?Signature=1")), None);
        assert_eq!(normalize(Some("https://images.igdb.com/a b.png")), None);
        assert_eq!(normalize(Some("https://images.igdb.com")), None);
        assert_eq!(
            normalize(Some("https://x.nintendo.net/a.png")).as_deref(),
            Some("https://x.nintendo.net/a.png")
        );
    }
}
