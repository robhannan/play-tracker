//! Achievements and story completion (`core/ach/`, WP16 R2c). No I/O: the database side is `playd-db::story`, the fetch
//! loops and the collect-run phases are R5's.
//!
//! - [`row`]: `Ach.kt` (summary rows, budgets, Xbox rows from the title history).
//! - [`items`]: `AchItems.kt` (one achievement, the items planner, Steam's percentages and schema answers).
//! - [`steam`], [`psn`], [`items_psn`], [`xbox_dates`], [`gpg`]: each source's answers.
//! - [`story`], [`story_override`], [`story_results`], [`dlc`], [`story_coverage`]: the story rules, the person's decisions,
//!   the `story_result` rows and their signature, DLC campaigns, and `tools/story-coverage`'s report.
//! - [`jregex`]: the Java regexes these rules are written in. Icon addresses are `crate::art::urls::icon` and the stored
//!   IGDB details `crate::igdb::meta` (R2d).

pub mod dlc;
pub mod gpg;
pub mod items;
pub mod items_psn;
pub mod jregex;
pub mod psn;
pub mod row;
pub mod runs;
pub mod sink;
pub mod steam;
pub mod story;
pub mod story_coverage;
pub mod story_override;
pub mod story_results;
pub mod xbox_dates;

use crate::json::JsonObject;
use serde_json::Value;

/// Parses a JSON object (`JSONObject(text)`); `None` for anything else.
pub(crate) fn parse_object(text: &str) -> Option<JsonObject> {
    match serde_json::from_str::<Value>(text) {
        Ok(Value::Object(o)) => Some(o),
        _ => None,
    }
}

/// Kotlin's `String.length`: UTF-16 units.
pub(crate) fn kt_len(s: &str) -> usize {
    s.chars().map(char::len_utf16).sum()
}

/// Kotlin's `take(n)`: the first `n` UTF-16 units (a pair is never split here; Kotlin would keep its first half).
pub(crate) fn kt_take(s: &str, n: usize) -> &str {
    let mut used = 0;
    for (i, c) in s.char_indices() {
        used += c.len_utf16();
        if used > n {
            return &s[..i];
        }
    }
    s
}

/// `Char.equals(other, ignoreCase = true)`: the same, or the same in upper case, or in lower case (one-character mappings).
pub(crate) fn char_eq_ignore_case(a: char, b: char) -> bool {
    fn one(mut it: impl Iterator<Item = char>, c: char) -> char {
        match (it.next(), it.next()) {
            (Some(x), None) => x,
            _ => c,
        }
    }
    a == b
        || one(a.to_uppercase(), a) == one(b.to_uppercase(), b)
        || one(a.to_lowercase(), a) == one(b.to_lowercase(), b)
}

/// `String.equals(other, ignoreCase = true)`.
pub(crate) fn eq_ignore_case(a: &str, b: &str) -> bool {
    kt_len(a) == kt_len(b) && a.chars().zip(b.chars()).all(|(x, y)| char_eq_ignore_case(x, y))
}

/// `String.contains(other, ignoreCase = true)`.
pub(crate) fn contains_ignore_case(hay: &str, needle: &str) -> bool {
    let h: Vec<char> = hay.chars().collect();
    let n: Vec<char> = needle.chars().collect();
    n.is_empty()
        || h.windows(n.len())
            .any(|w| w.iter().zip(&n).all(|(x, y)| char_eq_ignore_case(*x, *y)))
}

/// `opt(k).toString()` for a present value: org.json's text of it (`null` for JSON null).
pub(crate) fn value_text(v: &Value) -> String {
    match v {
        Value::Null => "null".to_string(),
        Value::String(s) => s.clone(),
        Value::Number(n) => crate::json::JNum::of(n).to_java_string(),
        Value::Bool(b) => b.to_string(),
        other => crate::json::org_json_string(other),
    }
}

/// Kotlin's `String.toIntOrNull()`.
pub(crate) fn to_int(s: &str) -> Option<i32> {
    if s.starts_with('+') && s.len() > 1 && s[1..].starts_with(['+', '-']) {
        return None;
    }
    s.parse().ok()
}

/// Kotlin's `String.toLongOrNull()`.
pub(crate) fn to_long(s: &str) -> Option<i64> {
    if s.starts_with('+') && s.len() > 1 && s[1..].starts_with(['+', '-']) {
        return None;
    }
    s.parse().ok()
}
