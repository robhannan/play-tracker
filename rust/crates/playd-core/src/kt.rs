//! Small Kotlin and Java string meanings the R2d ports need beyond [`crate::text`]: UTF-16 lengths and prefixes,
//! `Char.isISOControl`, `String.lines()`, `toLongOrNull` (Java's `Character.digit`, so any `Nd` digit), and a
//! `Duration`-like second count. Kept apart from `text` so the parallel R2 ports don't edit one file.

use crate::text::is_digit;

/// Kotlin's `take(n)` on a `String`: the first `n` UTF-16 units. A surrogate pair that `n` would split is left out
/// whole (Kotlin would keep a lone high surrogate, which a Rust `String` cannot hold; it only happens at an exact
/// 100-, 40- or 90-unit cut inside a character above U+FFFF).
pub fn take_utf16(s: &str, n: usize) -> &str {
    let mut units = 0;
    for (i, c) in s.char_indices() {
        let w = c.len_utf16();
        if units + w > n {
            return &s[..i];
        }
        units += w;
    }
    s
}

/// Kotlin's `takeLast(n)` on a `String`: the last `n` UTF-16 units (a pair `n` would split is left out whole).
pub fn take_last_utf16(s: &str, n: usize) -> &str {
    let mut units = 0;
    for (i, c) in s.char_indices().rev() {
        let w = c.len_utf16();
        if units + w > n {
            return &s[i + c.len_utf8()..];
        }
        units += w;
    }
    s
}

/// `Char.isISOControl()`: U+0000 to U+001F and U+007F to U+009F.
pub fn is_iso_control(c: char) -> bool {
    matches!(c, '\u{0}'..='\u{1f}' | '\u{7f}'..='\u{9f}')
}

/// Kotlin's `lines()` / `lineSequence()`: split on `\r\n`, `\n` and `\r`; a final terminator gives a last empty line.
pub fn lines(s: &str) -> Vec<&str> {
    let mut out = Vec::new();
    let b = s.as_bytes();
    let mut start = 0;
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'\n' => {
                out.push(&s[start..i]);
                i += 1;
                start = i;
            }
            b'\r' => {
                out.push(&s[start..i]);
                i += if b.get(i + 1) == Some(&b'\n') { 2 } else { 1 };
                start = i;
            }
            _ => i += 1,
        }
    }
    out.push(&s[start..]);
    out
}

/// `Character.digit(c, 10)`: the value of any `Nd` digit (every `Nd` range is whole runs of ten starting at zero).
pub fn java_digit(c: char) -> Option<u32> {
    if c.is_ascii_digit() {
        return Some(c as u32 - '0' as u32);
    }
    if !is_digit(c) {
        return None;
    }
    let mut start = c as u32;
    while let Some(p) = start.checked_sub(1).and_then(char::from_u32) {
        if !is_digit(p) {
            break;
        }
        start -= 1;
    }
    Some((c as u32 - start) % 10)
}

/// Kotlin's `String.toLongOrNull()` (radix 10): an optional sign, then digits ([`java_digit`]); null on overflow.
pub fn to_long_or_null(s: &str) -> Option<i64> {
    let mut chars = s.chars().peekable();
    let first = *chars.peek()?;
    let negative = first == '-';
    if first == '-' || first == '+' {
        chars.next();
        chars.peek()?;
    }
    let mut acc: i64 = 0;
    for c in chars {
        let d = i64::from(java_digit(c)?);
        acc = acc.checked_mul(10)?;
        acc = if negative {
            acc.checked_sub(d)?
        } else {
            acc.checked_add(d)?
        };
    }
    Some(acc)
}

/// `Character.isSpaceChar`: the Unicode space separators (`Zs`, `Zl`, `Zp`).
pub fn is_space_char(c: char) -> bool {
    matches!(
        c,
        ' ' | '\u{a0}' | '\u{1680}' | '\u{2000}'
            ..='\u{200a}' | '\u{2028}' | '\u{2029}' | '\u{202f}' | '\u{205f}' | '\u{3000}'
    )
}

/// `URLEncoder.encode(s, "UTF-8").replace("+", "%20")`: what the ports put in a path or a search address.
pub fn url_encode_path(s: &str) -> String {
    crate::http::url_encode(s).replace('+', "%20")
}

/// Kotlin's `replace(Regex("\\s+"), " ")`: runs of ASCII whitespace (Java's `\s`) to one space.
pub fn collapse_ascii_space(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut run = false;
    for c in s.chars() {
        if crate::text::pat::is_java_space(c) {
            if !run {
                out.push(' ');
            }
            run = true;
        } else {
            out.push(c);
            run = false;
        }
    }
    out
}

/// Java's `\b` (no `UNICODE_CHARACTER_CLASS`): a word character is `Character.isLetterOrDigit` or `_`.
pub fn is_java_word(c: char) -> bool {
    c == '_' || crate::text::is_letter_or_digit(c)
}

/// `\b` at char index `i` of `s`: a word character on one side only.
pub fn java_boundary(s: &[char], i: usize) -> bool {
    let before = i > 0 && is_java_word(s[i - 1]);
    let after = i < s.len() && is_java_word(s[i]);
    before != after
}

/// A `java.time.Duration` the ports use: whole seconds.
pub const MINUTE: i64 = 60;
pub const HOUR: i64 = 3600;
pub const DAY: i64 = 86_400;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn take_counts_utf16_units() {
        assert_eq!(take_utf16("abc", 2), "ab");
        assert_eq!(take_utf16("a😀b", 2), "a");
        assert_eq!(take_utf16("a😀b", 3), "a😀");
        assert_eq!(take_utf16("ab", 9), "ab");
    }

    #[test]
    fn url_encoding_is_javas() {
        assert_eq!(url_encode_path("Portal 2"), "Portal%202");
        assert_eq!(collapse_ascii_space("a \t\n b\u{a0}c"), "a b\u{a0}c");
    }

    #[test]
    fn lines_split_like_kotlin() {
        assert_eq!(lines("a\r\nb\rc\nd"), vec!["a", "b", "c", "d"]);
        assert_eq!(lines("a\n"), vec!["a", ""]);
        assert_eq!(lines(""), vec![""]);
    }

    #[test]
    fn long_parsing_takes_any_decimal_digit() {
        assert_eq!(to_long_or_null("42"), Some(42));
        assert_eq!(to_long_or_null("-7"), Some(-7));
        assert_eq!(to_long_or_null("+7"), Some(7));
        assert_eq!(to_long_or_null("\u{0667}"), Some(7));
        assert_eq!(to_long_or_null("\u{ff13}"), Some(3));
        assert_eq!(to_long_or_null("-"), None);
        assert_eq!(to_long_or_null(""), None);
        assert_eq!(to_long_or_null("1.5"), None);
        assert_eq!(to_long_or_null("9223372036854775807"), Some(i64::MAX));
        assert_eq!(to_long_or_null("-9223372036854775808"), Some(i64::MIN));
        assert_eq!(to_long_or_null("9223372036854775808"), None);
    }
}
