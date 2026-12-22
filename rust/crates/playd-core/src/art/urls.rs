//! `ArtUrls` (`Art.kt`): which image addresses may be stored and shown, and the addresses the page asks for.

use super::ArtRole;
use super::uri;
use crate::json::utf16_len;
use crate::text::{is_digit, is_letter_or_digit, kt_trim, lowercase};

pub const MAX_URL: usize = 512;

/// The image hosts the pages may load from: the exact names; the CSP's `img-src` is built from this very list.
pub const IMG_HOSTS: [&str; 15] = [
    "cdn2.steamgriddb.com",
    "images.igdb.com",
    "cdn.cloudflare.steamstatic.com",
    "cdn.akamai.steamstatic.com",
    "image.api.playstation.com",
    "store-images.s-microsoft.com",
    "images-eds.xboxlive.com",
    "images-eds-ssl.xboxlive.com",
    // achievement icons: PSN trophy icons and Xbox 360 achievement images (https only here, see `icon`)
    "psnobj.prod.dl.playstation.net",
    "image-ssl.xboxlive.com",
    // Google Play Games achievement icons and the played list's game icons
    "lh3.googleusercontent.com",
    "lh3.ggpht.com",
    "lh4.ggpht.com",
    "lh5.ggpht.com",
    "lh6.ggpht.com",
];

/// Nintendo's image host is not verified yet, so its domains are allowed as wildcards.
pub const IMG_SUFFIXES: [&str; 2] = ["nintendo.net", "nintendo.com"];

/// `CSP_IMG_SRC`: the CSP `img-src` value, nothing but the hosts above.
pub fn csp_img_src() -> String {
    let mut parts: Vec<String> = IMG_HOSTS.iter().map(|h| format!("https://{h}")).collect();
    parts.extend(IMG_SUFFIXES.iter().map(|s| format!("https://*.{s}")));
    format!("img-src {}", parts.join(" "))
}

const SIGNED: [&str; 11] = [
    "signature",
    "sig",
    "token",
    "expires",
    "policy",
    "key-pair-id",
    "auth",
    "hdnts",
    "hmac",
    "se",
    "sp",
];

/// `SIGNED.containsMatchIn(q)`: `(?i)(^|&)(x-amz-[a-z-]+|signature|sig|…|sp)=` (ASCII case only).
fn signed(q: &str) -> bool {
    let lower = q.to_ascii_lowercase();
    let b = lower.as_bytes();
    (0..b.len()).filter(|&i| i == 0 || b[i - 1] == b'&').any(|i| {
        let rest = &lower[i..];
        if let Some(r) = rest.strip_prefix("x-amz-") {
            let n = r.bytes().take_while(|c| c.is_ascii_lowercase() || *c == b'-').count();
            if n > 0 && r.as_bytes().get(n) == Some(&b'=') {
                return true;
            }
        }
        SIGNED
            .iter()
            .any(|s| rest.strip_prefix(s).is_some_and(|r| r.starts_with('=')))
    })
}

/// `hostAllowed`.
pub fn host_allowed(host: Option<&str>) -> bool {
    let Some(h) = host.map(lowercase) else { return false };
    IMG_HOSTS.contains(&h.as_str()) || IMG_SUFFIXES.iter().any(|s| h.ends_with(&format!(".{s}")))
}

/// `normalize`: the URL to store: https (http upgraded), an allowed host, no credentials, no expiring or signed query, no
/// fragment, at most [`MAX_URL`] characters; `None` otherwise.
pub fn normalize(url: Option<&str>) -> Option<String> {
    let raw = kt_trim(url.unwrap_or(""));
    if raw.is_empty() || utf16_len(raw) > MAX_URL {
        return None;
    }
    let u = uri::parse(raw).ok()?;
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
    let q = u.raw_query.as_deref();
    if q.is_some_and(signed) {
        return None;
    }
    let path = u.raw_path.as_deref().filter(|p| p.starts_with('/'))?;
    let host = lowercase(u.host.as_deref()?);
    Some(match q {
        Some(q) if !q.is_empty() => format!("https://{host}{path}?{q}"),
        _ => format!("https://{host}{path}"),
    })
}

/// Steam's other hosts for the same files; stored as the one allowed host.
const STEAM_ALIASES: [&str; 5] = [
    "cdn.fastly.steamstatic.com",
    "cdn.cloudflare.steamstatic.com",
    "steamcdn-a.akamaihd.net",
    "media.steampowered.com",
    "cdn.steamstatic.com",
];
const STEAM_ICON_HOST: &str = "cdn.akamai.steamstatic.com";

/// `icon`: an achievement icon address to store: [`normalize`] after Steam's alternative hosts are mapped to the allowed
/// one. `steam_app_id` is given for Steam, whose schema may carry just a file name or hash, expanded to the community
/// images path of that app.
pub fn icon(url: Option<&str>, steam_app_id: Option<&str>) -> Option<String> {
    let raw = kt_trim(url.unwrap_or(""));
    if raw.is_empty() {
        return None;
    }
    if let Some(app) = steam_app_id
        && !raw.contains('/')
        && !raw.contains(':')
        && app.chars().all(is_digit)
        && raw
            .chars()
            .all(|c| is_letter_or_digit(c) || c == '_' || c == '.' || c == '-')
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
    let u = uri::parse(raw).ok()?;
    let host = u.host.as_deref().map(lowercase);
    let query = u.raw_query.as_deref().map(|q| format!("?{q}")).unwrap_or_default();
    let path = u.raw_path.as_deref().unwrap_or("");
    if let Some(h) = &host
        && STEAM_ALIASES.contains(&h.as_str())
        && path.starts_with("/steamcommunity/")
    {
        return normalize(Some(&format!("https://{STEAM_ICON_HOST}{path}{query}")));
    }
    if host.as_deref() == Some("image.xboxlive.com") {
        // the plain host has no TLS certificate
        return normalize(Some(&format!("https://image-ssl.xboxlive.com{path}{query}")));
    }
    normalize(Some(raw))
}

fn resizes(host: &str) -> bool {
    host == "image.api.playstation.com" || host == "store-images.s-microsoft.com"
}

/// `displayUrl`: PSN's and Microsoft's image servers resize on request, so those are asked for about the role's width.
pub fn display_url(stored: &str, role: ArtRole) -> String {
    let Ok(u) = uri::parse(stored) else {
        return stored.to_string();
    };
    let Some(host) = u.host.as_deref().map(lowercase) else {
        return stored.to_string();
    };
    if !resizes(&host) || u.raw_query.as_deref().is_some_and(|q| !q.is_empty()) {
        return stored.to_string();
    }
    format!("{stored}?w={}", role.max_width())
}

/// The width the game page's big poster asks a resizing image server for.
pub const LARGE_POSTER_WIDTH: i32 = 720;

/// `largeUrl`: a sharper address of a stored platform poster for the game page's big poster, or `None` when the host has
/// nothing bigger.
pub fn large_url(stored: &str, role: ArtRole) -> Option<String> {
    if role != ArtRole::Poster {
        return None;
    }
    let u = uri::parse(stored).ok()?;
    let host = lowercase(u.host.as_deref()?);
    if resizes(&host) && u.raw_query.as_deref().is_none_or(str::is_empty) {
        return Some(format!("{stored}?w={LARGE_POSTER_WIDTH}"));
    }
    igdb_large(stored)
}

/// `igdbLarge`: IGDB's double-size cover of a `t_cover_big` address.
pub fn igdb_large(url: &str) -> Option<String> {
    url.starts_with("https://images.igdb.com/igdb/image/upload/t_cover_big/")
        .then(|| url.replace("/t_cover_big/", "/t_cover_big_2x/"))
}
