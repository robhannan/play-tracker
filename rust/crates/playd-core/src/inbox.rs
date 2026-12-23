//! `Inbox.kt`: the rules for a secret's name and value, shared by the secrets store, the CLI's `secret set` and
//! `tools/push-secret` (WP16 R5a). The SHIELD's inbox directory itself is not ported (R8).

/// `MAX_VALUE_BYTES`: the largest value, in UTF-8 bytes.
pub const MAX_VALUE_BYTES: usize = 16 * 1024;

/// `isValidKey`: `^[a-z0-9][a-z0-9._-]{0,63}$`, no `..`, no trailing dot.
pub fn is_valid_key(name: &str) -> bool {
    let b = name.as_bytes();
    let ok = |c: u8| c.is_ascii_lowercase() || c.is_ascii_digit();
    !b.is_empty()
        && b.len() <= 64
        && ok(b[0])
        && b[1..].iter().all(|&c| ok(c) || matches!(c, b'.' | b'_' | b'-'))
        && !name.contains("..")
        && !name.ends_with('.')
}

/// `isInProgress`: a file push-secret is still writing (dot-prefixed).
pub fn is_in_progress(name: &str) -> bool {
    name.starts_with('.')
}

/// `parseValue`: UTF-8, one trailing `\n` or `\r\n` removed, nothing else trimmed; `None` when empty, over
/// [`MAX_VALUE_BYTES`] or not valid UTF-8.
pub fn parse_value(bytes: &[u8]) -> Option<String> {
    let mut end = bytes.len();
    if end > 0 && bytes[end - 1] == b'\n' {
        end -= 1;
        if end > 0 && bytes[end - 1] == b'\r' {
            end -= 1;
        }
    }
    if end == 0 || end > MAX_VALUE_BYTES {
        return None;
    }
    String::from_utf8(bytes[..end].to_vec()).ok()
}

/// `Inbox.Plan`: directory entries to ingest, to delete unread (bad names) and to leave (in progress).
#[derive(Debug, PartialEq, Eq, Default)]
pub struct Plan {
    pub ingest: Vec<String>,
    pub discard: Vec<String>,
    pub skip: Vec<String>,
}

/// `Inbox.plan`: the names in Kotlin's `sorted()` order (UTF-16 code units), split by [`is_in_progress`] and
/// [`is_valid_key`].
pub fn plan(names: &[&str]) -> Plan {
    let mut sorted = names.to_vec();
    sorted.sort_by(|a, b| a.encode_utf16().cmp(b.encode_utf16()));
    let mut p = Plan::default();
    for n in sorted {
        let to = if is_in_progress(n) {
            &mut p.skip
        } else if is_valid_key(n) {
            &mut p.ingest
        } else {
            &mut p.discard
        };
        to.push(n.to_string());
    }
    p
}

/// `NetBytes.byteDelta`: the bytes between two counter readings; `None` when either is unknown (-1) or the counter went back.
pub fn byte_delta(before: i64, after: i64) -> Option<i64> {
    if before < 0 || after < before {
        None
    } else {
        Some(after - before)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // InboxTest's rules.
    #[test]
    fn valid_keys() {
        for k in [
            "steam.apikey",
            "psn.npsso",
            "xbox.openxbl",
            "nintendo.session",
            "receiver.token",
            "test.key",
            "a",
            "a_b-c.1",
            &"a".repeat(64),
        ] {
            assert!(is_valid_key(k), "{k}");
        }
        for k in [
            "",
            ".hidden",
            "-x",
            "Steam.apikey",
            "a b",
            "a/b",
            "../x",
            "a..b",
            "a.",
            &"x".repeat(65),
            "k\n",
            "a;b",
            "é",
            "_a",
        ] {
            assert!(!is_valid_key(k), "{k}");
        }
    }

    #[test]
    fn values() {
        assert_eq!(parse_value(b"abc\n").as_deref(), Some("abc"));
        assert_eq!(parse_value(b"abc\r\n").as_deref(), Some("abc"));
        assert_eq!(parse_value(b"abc\n\n").as_deref(), Some("abc\n"));
        assert_eq!(parse_value(b" abc ").as_deref(), Some(" abc "));
        assert_eq!(parse_value(b"\n"), None);
        assert_eq!(parse_value(b"\r\n"), None);
        assert_eq!(parse_value(b""), None);
        assert_eq!(parse_value(&[0xff, 0xfe]), None);
        assert!(parse_value(&vec![b'a'; MAX_VALUE_BYTES]).is_some());
        assert!(parse_value(&[vec![b'a'; MAX_VALUE_BYTES], b"\n".to_vec()].concat()).is_some());
        assert_eq!(parse_value(&vec![b'a'; MAX_VALUE_BYTES + 1]), None);
        assert_eq!(parse_value(&[0xC3, 0x28]), None);
        assert_eq!(parse_value("päss\n".as_bytes()).as_deref(), Some("päss"));
        assert!(is_in_progress(".steam.apikey.tmp"));
    }

    #[test]
    fn byte_deltas() {
        assert_eq!(byte_delta(10, 25), Some(15));
        assert_eq!(byte_delta(-1, 25), None);
        assert_eq!(byte_delta(10, -1), None);
        assert_eq!(byte_delta(30, 25), None);
    }

    #[test]
    fn plan_splits_names() {
        let p = plan(&["steam.apikey", ".steam.apikey.tmp", "Bad Name", "test.key"]);
        assert_eq!(p.ingest, ["steam.apikey", "test.key"]);
        assert_eq!(p.skip, [".steam.apikey.tmp"]);
        assert_eq!(p.discard, ["Bad Name"]);
    }
}
