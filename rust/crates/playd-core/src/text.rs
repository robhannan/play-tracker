//! Kotlin's and Java's string meanings, where Rust's differ, and the name folding of `derive/Games.kt`, `art/Sgdb.kt` and
//! `goals/GoalText.kt`.
//!
//! - **Order** ([`cmp_utf16`]): Kotlin compares strings by UTF-16 unit, Rust by code point. They differ only when one side
//!   has a character above U+FFFF where the other has one in U+E000 to U+FFFF, but a sort that must match uses this.
//! - **Whitespace** ([`is_kt_whitespace`], [`kt_trim`]): Kotlin's `trim()` takes Unicode space separators and the C0
//!   controls `\t \n \v \f \r` and U+001C to U+001F; Rust's `trim()` also takes U+0085 and not U+001C to U+001F.
//! - **Case** ([`lowercase`]): Kotlin's `lowercase()` is Java's `toLowerCase(Locale.ROOT)`: full mappings (`İ` becomes
//!   `i̇`, a final `Σ` becomes `ς`), which is what Rust's `str::to_lowercase` does.
//! - **Character classes** as `java.util.regex` and `Character` mean them: [`is_mark`] (`\p{M}`), [`is_letter`] (`\p{L}`,
//!   `Character.isLetter`), [`is_number`] (`\p{N}`), [`is_digit`] (`Character.isDigit`, `Nd` only) and
//!   [`is_letter_or_digit`]. Without these, `\p{L}` is easy to get wrong: Rust's `is_alphabetic` also takes `Nl`, marks
//!   and circled letters.
//! - **Folding**: [`fold_nfkd`] and [`fold_nfd`] (`Normalizer.normalize(s, NFKD)` then `replace(Regex("\\p{M}+"), "")`),
//!   [`words`] (`split(Regex("[^\\p{L}\\p{N}]+"))` without the empty pieces), [`replace_non_alnum`].
//! - **Patterns** ([`pat`]): a few `java.util.regex` shapes without a regex crate (WP16 lists none).
//!
//! Unicode versions differ between the JVM, Android and Rust; only characters assigned in between can disagree.

use std::cmp::Ordering;

use unicode_normalization::UnicodeNormalization;

/// Kotlin's `String.compareTo`: by UTF-16 code unit.
pub fn cmp_utf16(a: &str, b: &str) -> Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

/// Kotlin's `Char.isWhitespace()` (what `trim()` removes): `Character.isWhitespace` or `Character.isSpaceChar`.
pub fn is_kt_whitespace(c: char) -> bool {
    matches!(c, '\t' | '\n' | '\u{b}' | '\u{c}' | '\r' | '\u{1c}'..='\u{1f}')
        || matches!(
            c,
            ' ' | '\u{a0}' | '\u{1680}' | '\u{2000}'
                ..='\u{200a}' | '\u{2028}' | '\u{2029}' | '\u{202f}' | '\u{205f}' | '\u{3000}'
        )
}

/// Kotlin's `trim()`.
pub fn kt_trim(s: &str) -> &str {
    s.trim_matches(is_kt_whitespace)
}

/// Kotlin's `trimEnd()`.
pub fn kt_trim_end(s: &str) -> &str {
    s.trim_end_matches(is_kt_whitespace)
}

/// Kotlin's `trimStart()`.
pub fn kt_trim_start(s: &str) -> &str {
    s.trim_start_matches(is_kt_whitespace)
}

/// Kotlin's `isBlank()`: empty or only [`is_kt_whitespace`].
pub fn kt_is_blank(s: &str) -> bool {
    s.chars().all(is_kt_whitespace)
}

/// Kotlin's `lowercase()` (`toLowerCase(Locale.ROOT)`).
pub fn lowercase(s: &str) -> String {
    s.to_lowercase()
}

/// Kotlin's `uppercase()` (`toUpperCase(Locale.ROOT)`: `ß` becomes `SS`).
pub fn uppercase(s: &str) -> String {
    s.to_uppercase()
}

/// `\p{M}`: general category Mark (Mn, Mc, Me).
pub fn is_mark(c: char) -> bool {
    unicode_normalization::char::is_combining_mark(c)
}

/// `\p{N}`: general category Number (Nd, Nl, No).
pub fn is_number(c: char) -> bool {
    c.is_numeric()
}

/// `\p{L}` (`Character.isLetter`): Lu, Ll, Lt, Lm, Lo. Rust's `is_alphabetic` is these plus `Nl` and `Other_Alphabetic`,
/// which is marks and the circled and squared Latin letters (So).
pub fn is_letter(c: char) -> bool {
    c.is_alphabetic()
        && !c.is_numeric()
        && !is_mark(c)
        && !matches!(c, '\u{24b6}'..='\u{24e9}' | '\u{1f130}'..='\u{1f149}' | '\u{1f150}'..='\u{1f169}' | '\u{1f170}'..='\u{1f189}')
}

/// `Character.isDigit`: Nd only (not `²`, `½`, `Ⅻ` or `①`).
pub fn is_digit(c: char) -> bool {
    c.is_numeric() && !c.is_alphabetic() && !is_other_number(c)
}

/// `Character.isLetterOrDigit` (Kotlin's `Char::isLetterOrDigit`).
pub fn is_letter_or_digit(c: char) -> bool {
    is_letter(c) || is_digit(c)
}

/// General category No (Unicode 17).
fn is_other_number(c: char) -> bool {
    const NO: &[(char, char)] = &[
        ('\u{b2}', '\u{b3}'),
        ('\u{b9}', '\u{b9}'),
        ('\u{bc}', '\u{be}'),
        ('\u{9f4}', '\u{9f9}'),
        ('\u{b72}', '\u{b77}'),
        ('\u{bf0}', '\u{bf2}'),
        ('\u{c78}', '\u{c7e}'),
        ('\u{d58}', '\u{d5e}'),
        ('\u{d70}', '\u{d78}'),
        ('\u{f2a}', '\u{f33}'),
        ('\u{1369}', '\u{137c}'),
        ('\u{17f0}', '\u{17f9}'),
        ('\u{19da}', '\u{19da}'),
        ('\u{2070}', '\u{2070}'),
        ('\u{2074}', '\u{2079}'),
        ('\u{2080}', '\u{2089}'),
        ('\u{2150}', '\u{215f}'),
        ('\u{2189}', '\u{2189}'),
        ('\u{2460}', '\u{249b}'),
        ('\u{24ea}', '\u{24ff}'),
        ('\u{2776}', '\u{2793}'),
        ('\u{2cfd}', '\u{2cfd}'),
        ('\u{3192}', '\u{3195}'),
        ('\u{3220}', '\u{3229}'),
        ('\u{3248}', '\u{324f}'),
        ('\u{3251}', '\u{325f}'),
        ('\u{3280}', '\u{3289}'),
        ('\u{32b1}', '\u{32bf}'),
        ('\u{a830}', '\u{a835}'),
        ('\u{10107}', '\u{10133}'),
        ('\u{10175}', '\u{10178}'),
        ('\u{1018a}', '\u{1018b}'),
        ('\u{102e1}', '\u{102fb}'),
        ('\u{10320}', '\u{10323}'),
        ('\u{10858}', '\u{1085f}'),
        ('\u{10879}', '\u{1087f}'),
        ('\u{108a7}', '\u{108af}'),
        ('\u{108fb}', '\u{108ff}'),
        ('\u{10916}', '\u{1091b}'),
        ('\u{109bc}', '\u{109bd}'),
        ('\u{109c0}', '\u{109cf}'),
        ('\u{109d2}', '\u{109ff}'),
        ('\u{10a40}', '\u{10a48}'),
        ('\u{10a7d}', '\u{10a7e}'),
        ('\u{10a9d}', '\u{10a9f}'),
        ('\u{10aeb}', '\u{10aef}'),
        ('\u{10b58}', '\u{10b5f}'),
        ('\u{10b78}', '\u{10b7f}'),
        ('\u{10ba9}', '\u{10baf}'),
        ('\u{10cfa}', '\u{10cff}'),
        ('\u{10e60}', '\u{10e7e}'),
        ('\u{10f1d}', '\u{10f26}'),
        ('\u{10f51}', '\u{10f54}'),
        ('\u{10fc5}', '\u{10fcb}'),
        ('\u{11052}', '\u{11065}'),
        ('\u{111e1}', '\u{111f4}'),
        ('\u{1173a}', '\u{1173b}'),
        ('\u{118ea}', '\u{118f2}'),
        ('\u{11c5a}', '\u{11c6c}'),
        ('\u{11fc0}', '\u{11fd4}'),
        ('\u{16b5b}', '\u{16b61}'),
        ('\u{16e80}', '\u{16e96}'),
        ('\u{1d2c0}', '\u{1d2d3}'),
        ('\u{1d2e0}', '\u{1d2f3}'),
        ('\u{1d360}', '\u{1d378}'),
        ('\u{1e8c7}', '\u{1e8cf}'),
        ('\u{1ec71}', '\u{1ecab}'),
        ('\u{1ecad}', '\u{1ecaf}'),
        ('\u{1ecb1}', '\u{1ecb4}'),
        ('\u{1ed01}', '\u{1ed2d}'),
        ('\u{1ed2f}', '\u{1ed3d}'),
        ('\u{1f100}', '\u{1f10c}'),
    ];
    NO.binary_search_by(|&(lo, hi)| {
        if hi < c {
            Ordering::Less
        } else if lo > c {
            Ordering::Greater
        } else {
            Ordering::Equal
        }
    })
    .is_ok()
}

/// `replace(Regex("\\p{M}+"), "")`.
pub fn strip_marks(s: &str) -> String {
    s.chars().filter(|&c| !is_mark(c)).collect()
}

/// `Normalizer.normalize(s, NFKD)`.
pub fn nfkd(s: &str) -> String {
    s.nfkd().collect()
}

/// `Normalizer.normalize(s, NFD)`.
pub fn nfd(s: &str) -> String {
    s.nfd().collect()
}

/// `Normalizer.normalize(s, NFKD).replace(Regex("\\p{M}+"), "")`: accents and width variants folded (`Pokémon` to
/// `Pokemon`, `Ⅱ` to `II`, full-width letters to ASCII). `Games.normalise` and `SgdbMatch.normalise` start this way.
pub fn fold_nfkd(s: &str) -> String {
    s.nfkd().filter(|&c| !is_mark(c)).collect()
}

/// `Normalizer.normalize(s, NFD).replace(Regex("\\p{M}+"), "")`: accents only (`GoalText.slug` lower-cases first).
pub fn fold_nfd(s: &str) -> String {
    s.nfd().filter(|&c| !is_mark(c)).collect()
}

/// `s.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }`: the runs of letters and numbers.
pub fn words(s: &str) -> Vec<&str> {
    s.split(|c: char| !(is_letter(c) || is_number(c)))
        .filter(|w| !w.is_empty())
        .collect()
}

/// `s.replace(Regex("[^\\p{L}\\p{N}]+"), with)`.
pub fn replace_non_alnum(s: &str, with: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut in_run = false;
    for c in s.chars() {
        if is_letter(c) || is_number(c) {
            out.push(c);
            in_run = false;
        } else if !in_run {
            out.push_str(with);
            in_run = true;
        }
    }
    out
}

/// `java.util.regex` shapes without a regex crate. A pattern is a tree of [`Pat`]s, matched by trying every way through it
/// (fine for the short texts here: titles, names). Matching follows Java's defaults, which differ from most regex
/// libraries:
/// - `\s` is ASCII only (`[ \t\n\x0B\f\r]`) unless the Kotlin pattern says `UNICODE_CHARACTER_CLASS`: [`Pat::Ws0`],
///   [`Pat::Ws1`].
/// - `IGNORE_CASE` folds ASCII letters only (no `UNICODE_CASE`): [`Pat::Lit`] with `ci`.
/// - `$` (no `MULTILINE`) matches at the end, or before a line terminator that ends the text: [`input_end`].
pub mod pat {
    /// A pattern node.
    #[derive(Clone, Debug)]
    pub enum Pat {
        /// A literal; `true` folds ASCII case.
        Lit(&'static str, bool),
        /// One character from the set.
        Class(&'static [char]),
        /// `\s*` (ASCII whitespace).
        Ws0,
        /// `\s+`.
        Ws1,
        /// One after the other.
        Seq(Vec<Pat>),
        /// Any one of them.
        Alt(Vec<Pat>),
        /// `(?:…)?`.
        Opt(Box<Pat>),
    }

    pub fn lit(s: &'static str) -> Pat {
        Pat::Lit(s, false)
    }

    /// A literal folding ASCII case (`IGNORE_CASE`).
    pub fn ci(s: &'static str) -> Pat {
        Pat::Lit(s, true)
    }

    pub fn seq(v: Vec<Pat>) -> Pat {
        Pat::Seq(v)
    }

    pub fn alt(v: Vec<Pat>) -> Pat {
        Pat::Alt(v)
    }

    pub fn opt(p: Pat) -> Pat {
        Pat::Opt(Box::new(p))
    }

    /// `\s` without `UNICODE_CHARACTER_CLASS`.
    pub fn is_java_space(c: char) -> bool {
        matches!(c, ' ' | '\t' | '\n' | '\u{b}' | '\u{c}' | '\r')
    }

    impl Pat {
        /// Every position (char index into `s`) where a match starting at `at` can end.
        pub fn ends(&self, s: &[char], at: usize) -> Vec<usize> {
            match self {
                Pat::Lit(l, fold) => {
                    let mut i = at;
                    for lc in l.chars() {
                        match s.get(i) {
                            Some(&c) if c == lc || (*fold && c.eq_ignore_ascii_case(&lc)) => i += 1,
                            _ => return Vec::new(),
                        }
                    }
                    vec![i]
                }
                Pat::Class(set) => match s.get(at) {
                    Some(c) if set.contains(c) => vec![at + 1],
                    _ => Vec::new(),
                },
                Pat::Ws0 | Pat::Ws1 => {
                    let mut out = Vec::new();
                    let mut i = at;
                    if matches!(self, Pat::Ws0) {
                        out.push(i);
                    }
                    while i < s.len() && is_java_space(s[i]) {
                        i += 1;
                        out.push(i);
                    }
                    out
                }
                Pat::Seq(v) => {
                    let mut here = vec![at];
                    for p in v {
                        let mut next: Vec<usize> = here.iter().flat_map(|&i| p.ends(s, i)).collect();
                        next.sort_unstable();
                        next.dedup();
                        if next.is_empty() {
                            return next;
                        }
                        here = next;
                    }
                    here
                }
                Pat::Alt(v) => {
                    let mut out: Vec<usize> = v.iter().flat_map(|p| p.ends(s, at)).collect();
                    out.sort_unstable();
                    out.dedup();
                    out
                }
                Pat::Opt(p) => {
                    let mut out = p.ends(s, at);
                    out.push(at);
                    out.sort_unstable();
                    out.dedup();
                    out
                }
            }
        }

        /// Whether the whole of `s[from..to]` matches.
        pub fn matches_span(&self, s: &[char], from: usize, to: usize) -> bool {
            self.ends(&s[..to], from).contains(&to)
        }

        /// `find` of `<self>$`: the leftmost start of a match that ends where `$` matches, as a char range. From one
        /// start the true end is tried first, as Java's greedy trailing `\s*` takes a final line terminator before `$`
        /// (`"Foo (2020)\n"` loses the `\n` too), then [`input_end`].
        pub fn find_at_end(&self, s: &[char]) -> Option<(usize, usize)> {
            let (n, end) = (s.len(), input_end(s));
            (0..=n).find_map(|i| {
                if self.matches_span(s, i, n) {
                    Some((i, n))
                } else if end < n && i <= end && self.matches_span(s, i, end) {
                    Some((i, end))
                } else {
                    None
                }
            })
        }
    }

    /// Where Java's `$` (without `MULTILINE`) matches: before a final line terminator (`\n`, `\r\n`, `\r`, U+0085, U+2028,
    /// U+2029), else at the end. (A match can't end at the true end if it can't contain the terminator; the patterns here
    /// never do.)
    pub fn input_end(s: &[char]) -> usize {
        let n = s.len();
        match s.last() {
            Some('\n') if n >= 2 && s[n - 2] == '\r' => n - 2,
            Some('\n' | '\r' | '\u{85}' | '\u{2028}' | '\u{2029}') => n - 1,
            _ => n,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn utf16_order_differs_from_code_point_order_above_the_bmp() {
        assert_eq!(cmp_utf16("\u{ff61}", "\u{1f600}"), Ordering::Greater);
        assert_eq!("\u{ff61}".cmp("\u{1f600}"), Ordering::Less);
        assert_eq!(cmp_utf16("a", "b"), Ordering::Less);
    }

    #[test]
    fn kotlin_trim() {
        assert_eq!(kt_trim("\u{a0} x \u{1f}"), "x");
        assert_eq!(kt_trim("\u{85}x"), "\u{85}x");
        assert_eq!(kt_trim("\u{2007}x\u{202f}"), "x");
    }

    #[test]
    fn lowercase_as_java_root_locale() {
        // JDK 27, "İSTANBUL".toLowerCase(Locale.ROOT) = "i̇stanbul"; "ΟΔΟΣ ΣΑ" = "οδος σα"; "ẞ" = "ß".
        assert_eq!(lowercase("İSTANBUL"), "i\u{307}stanbul");
        assert_eq!(lowercase("ΟΔΟΣ ΣΑ"), "οδος σα");
        assert_eq!(lowercase("ẞ"), "ß");
        assert_eq!(lowercase("Ǆ"), "ǆ");
    }

    #[test]
    fn character_classes() {
        assert!(is_letter('é') && is_letter('ﾌ') && is_letter('ǅ') && is_letter('ʰ'));
        assert!(!is_letter('Ⅻ') && !is_letter('\u{301}') && !is_letter('Ⓐ') && !is_letter('1'));
        assert!(is_number('Ⅻ') && is_number('²') && is_number('٣'));
        assert!(is_digit('٣') && is_digit('7') && !is_digit('²') && !is_digit('Ⅻ') && !is_digit('½'));
        assert!(is_mark('\u{301}') && is_mark('\u{903}') && !is_mark('a'));
        assert!(is_letter_or_digit('x') && !is_letter_or_digit('-'));
    }

    #[test]
    fn folding() {
        assert_eq!(fold_nfkd("Pokémon Ⅱ ﬁ"), "Pokemon II fi");
        assert_eq!(fold_nfd("Pokémon Ⅱ"), "Pokemon Ⅱ");
        assert_eq!(words("  foo--bar 2 "), vec!["foo", "bar", "2"]);
        assert_eq!(replace_non_alnum("a -- b!", " "), "a b ");
    }

    #[test]
    fn patterns() {
        use pat::*;
        let p = seq(vec![
            Pat::Ws1,
            alt(vec![ci("pc"), seq(vec![ci("ps"), Pat::Class(&['4', '5'])])]),
        ]);
        let s: Vec<char> = "Halo 2 PC".chars().collect();
        assert_eq!(p.find_at_end(&s), Some((6, 9)));
        let s: Vec<char> = "Halo 2 ps5\n".chars().collect();
        assert_eq!(p.find_at_end(&s), Some((6, 10)));
        let s: Vec<char> = "Halo 2 PCs".chars().collect();
        assert_eq!(p.find_at_end(&s), None);
    }
}
