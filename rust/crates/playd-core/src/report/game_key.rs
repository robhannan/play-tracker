//! `report/GameKey.kt`: the address of a game's detail page, `/game/<source>%7C<source_game_id>`, one of the game's
//! source keys percent-encoded. Any key of a game works, so a link made before a merge or split still opens.

use super::report_data::{KeyRef, ReportGame};
use crate::kt;
use crate::text::cmp_utf16;

pub const ACHIEVEMENTS: &str = "/achievements";
pub const PREFIX: &str = "/game/";
const MAX_PART: usize = 200;

/// `linkKey`: the smallest of the game's keys (by source, then id), so the choice does not depend on list order.
pub fn link_key(g: &ReportGame) -> Option<KeyRef> {
    g.keys
        .iter()
        .min_by(|a, b| cmp_utf16(&a.source, &b.source).then_with(|| cmp_utf16(&a.source_game_id, &b.source_game_id)))
        .map(|k| k.key_ref())
}

/// `href(k)`.
pub fn href(k: &KeyRef) -> String {
    format!("{PREFIX}{}", encode(&format!("{}|{}", k.source, k.source_game_id)))
}

/// `href(g)`: the link of `g`'s page, or None when it has no keys.
pub fn game_href(g: &ReportGame) -> Option<String> {
    link_key(g).map(|k| href(&k))
}

/// Percent-encodes every UTF-8 byte except the RFC 3986 unreserved characters.
pub fn encode(s: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut sb = String::with_capacity(s.len() + 8);
    for &c in s.as_bytes() {
        if c.is_ascii_alphanumeric() || matches!(c, b'-' | b'.' | b'_' | b'~') {
            sb.push(c as char);
        } else {
            sb.push('%');
            sb.push(HEX[(c >> 4) as usize] as char);
            sb.push(HEX[(c & 15) as usize] as char);
        }
    }
    sb
}

/// `parsePath`: the key named by a request path (query already removed), or None if it is not a well-formed
/// `/game/<key>`.
pub fn parse_path(path: &str) -> Option<KeyRef> {
    let raw = path.strip_prefix(PREFIX)?;
    // `raw.length` counts UTF-16 units; anything past ASCII is refused below anyway.
    if raw.is_empty() || crate::json::utf16_len(raw) > 4 * MAX_PART * 3 {
        return None;
    }
    let chars: Vec<char> = raw.chars().collect();
    let mut bytes: Vec<u8> = Vec::with_capacity(raw.len());
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        if c == '%' {
            if i + 2 >= chars.len() {
                return None;
            }
            let hi = java_digit16(chars[i + 1])?;
            let lo = java_digit16(chars[i + 2])?;
            bytes.push((hi * 16 + lo) as u8);
            i += 3;
        } else if c == '/' || (c as u32) < 0x21 || (c as u32) > 0x7E {
            return None;
        } else {
            bytes.push(c as u8);
            i += 1;
        }
    }
    let text = String::from_utf8(bytes).ok()?;
    let bar = text.find('|')?;
    if bar == 0 {
        return None;
    }
    let source = &text[..bar];
    let id = &text[bar + 1..];
    let source_ok = (1..=64).contains(&source.len())
        && source
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b':' | b'_' | b'.' | b'-'));
    if !source_ok || id.is_empty() || crate::json::utf16_len(id) > MAX_PART || id.chars().any(kt::is_iso_control) {
        return None;
    }
    Some(KeyRef::new(source, id))
}

/// `Character.digit(c, 16)`: Java also takes the fullwidth and other Unicode digits and letters.
fn java_digit16(c: char) -> Option<u32> {
    if let Some(d) = c.to_digit(16) {
        return Some(d);
    }
    match c {
        '\u{FF21}'..='\u{FF26}' => Some(c as u32 - 0xFF21 + 10),
        '\u{FF41}'..='\u{FF46}' => Some(c as u32 - 0xFF41 + 10),
        _ => kt::java_digit(c),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::report::report_data::ReportKey;

    #[test]
    fn href_encodes_and_parses_back() {
        let k = KeyRef::new("import:play-activity", "title:tide-pool-tales");
        assert_eq!(href(&k), "/game/import%3Aplay-activity%7Ctitle%3Atide-pool-tales");
        assert_eq!(parse_path(&href(&k)), Some(k));
        let k = KeyRef::new("steam", "a b/é~");
        assert_eq!(href(&k), "/game/steam%7Ca%20b%2F%C3%A9~");
        assert_eq!(parse_path(&href(&k)), Some(k));
    }

    #[test]
    fn link_key_is_the_smallest() {
        let g = ReportGame::new(
            1,
            "G",
            vec![
                ReportKey::new("xbox", "2", "exact"),
                ReportKey::new("steam", "9", "name"),
            ],
        );
        assert_eq!(game_href(&g).as_deref(), Some("/game/steam%7C9"));
        assert_eq!(game_href(&ReportGame::new(2, "H", vec![])), None);
    }

    #[test]
    fn bad_paths_are_refused() {
        for p in [
            "/game/",
            "/game/steam",
            "/game/%7C1",
            "/game/steam%7C",
            "/game/steam|1/x",
            "/game/st eam|1",
            "/game/steam%7C1%",
            "/game/%FF%7C1",
            "/games/steam%7C1",
        ] {
            assert_eq!(parse_path(p), None, "{p}");
        }
        assert_eq!(parse_path("/game/steam|1"), Some(KeyRef::new("steam", "1")));
    }
}
