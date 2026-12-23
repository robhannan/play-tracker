//! The golden-test harness (WP16): reads `rust/golden/`, the expected output for fixed inputs (first written by the Kotlin
//! code, Rust-owned since it was removed after R8), and compares the Rust output with it by the rules of
//! `rust/golden/README.md`. A dev-dependency only: every crate's tests use it, nothing ships it.
//!
//! - **Files.** [`path`], [`read_text`], [`read_json`], [`read_jsonl`] take a path relative to `rust/golden/`
//!   (`"derive/handmade/games.jsonl"`).
//! - **Tables** ([`assert_table`], [`compare_rows`]): rows as JSON objects (column name to value, SQLite's own types), compared
//!   as a multiset, order ignored. Columns that hold JSON text are compared parsed ([`TableRules::json_columns`]). One table
//!   per call, so a test can check `games` without `story_result`.
//! - **JSON** ([`assert_json_file`], [`assert_json`], [`json_diff`]): parsed, key order and spacing ignored, numbers by value
//!   (`2.0` equals `2`).
//! - **HTML** ([`assert_html`]): byte for byte after the README's normalising (the CSRF meta value; there is no CSP nonce yet).
//!
//! Every failure panics with a readable diff: which rows are missing or extra, and for a row that only changed, which
//! columns; for JSON the path of each difference; for HTML the first differing line with its neighbours.
//!
//! **Blessing.** With `PLAYD_BLESS=1` in the environment, [`assert_table`], [`assert_json_file`] and [`assert_html`] write
//! what the Rust code produced into the golden file instead of failing, and only when it differs by the comparison rules
//! (so blessing an unchanged tree changes nothing). `git diff rust/golden` then shows what changed for review.

use std::collections::BTreeMap;
use std::fmt::Write as _;
use std::path::PathBuf;

pub use serde_json::{Map, Value};

/// A table row or any JSON object.
pub type Row = Map<String, Value>;

/// At most this many differences are printed.
const SHOWN: usize = 25;

/// `rust/golden/`.
pub fn dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../golden")
}

/// A file in `rust/golden/`, by its path relative to it.
pub fn path(rel: &str) -> PathBuf {
    dir().join(rel)
}

pub fn read_text(rel: &str) -> String {
    let p = path(rel);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("golden file {}: {e}", p.display()))
}

pub fn read_json(rel: &str) -> Value {
    serde_json::from_str(&read_text(rel)).unwrap_or_else(|e| panic!("golden file {rel} is not JSON: {e}"))
}

/// A source answer fixture (`rust/golden/fixtures/<rel>`, e.g. `"ach/steam_player.json"`): the trimmed, anonymised API
/// answers the tests and the corpus's `inputs` read (moved from the Kotlin `android/core` test fixtures after R8).
pub fn read_fixture(rel: &str) -> String {
    let p = dir().join("fixtures").join(rel);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("fixture {}: {e}", p.display()))
}

/// A JSON Lines file: one object a line.
pub fn read_jsonl(rel: &str) -> Vec<Row> {
    read_text(rel)
        .lines()
        .enumerate()
        .filter(|(_, l)| !l.trim().is_empty())
        .map(|(i, l)| match serde_json::from_str(l) {
            Ok(Value::Object(o)) => o,
            Ok(_) => panic!("golden file {rel} line {}: not an object", i + 1),
            Err(e) => panic!("golden file {rel} line {}: {e}", i + 1),
        })
        .collect()
}

/// `PLAYD_BLESS=1`: an intended change; the `assert_*` functions that name a golden file rewrite it instead of failing.
pub fn blessing() -> bool {
    std::env::var_os("PLAYD_BLESS").is_some_and(|v| v == "1")
}

fn write_golden(rel: &str, text: &str) {
    let p = path(rel);
    std::fs::write(&p, text).unwrap_or_else(|e| panic!("bless {}: {e}", p.display()));
    eprintln!("blessed rust/golden/{rel}");
}

// ---- tables ----

/// How the rows of one table compare.
#[derive(Clone, Debug, Default)]
pub struct TableRules<'a> {
    /// Text columns that hold JSON (`story_result.members`, `achievements.detail_json`): compared parsed.
    pub json_columns: &'a [&'a str],
    /// Columns that name a row (`["game_id", "platform", "date"]`): a missing and an extra row with the same values here are
    /// shown as one changed row. Empty: rows are paired by how many columns they share.
    pub key: &'a [&'a str],
}

/// Compares `actual` with the golden table at `rel` (`derive/handmade/play_days.jsonl`); panics with a diff.
/// Blessing writes the file's rows that are still there in their order, then the new rows by their canonical text.
pub fn assert_table(rel: &str, actual: &[Row], rules: &TableRules<'_>) {
    let expected = read_jsonl(rel);
    if let Err(diff) = compare_rows(&expected, actual, rules) {
        if !blessing() {
            panic!("table {rel} differs from the golden file (an intended change: PLAYD_BLESS=1)\n{diff}");
        }
        let canon = |r: &Row| canonical(&Value::Object(normalise_row(r, rules)));
        let mut left: BTreeMap<String, Vec<&Row>> = BTreeMap::new();
        for r in actual {
            left.entry(canon(r)).or_default().push(r);
        }
        let mut lines = Vec::new();
        for r in &expected {
            if let Some(rows) = left.get_mut(&canon(r)).filter(|v| !v.is_empty()) {
                lines.push(serde_json::to_string(rows.remove(0)).expect("a row"));
            }
        }
        let mut added: Vec<String> = left
            .into_values()
            .flatten()
            .map(|r| serde_json::to_string(r).expect("a row"))
            .collect();
        added.sort();
        lines.extend(added);
        write_golden(rel, &lines.iter().map(|l| format!("{l}\n")).collect::<String>());
    }
}

/// Rows as a multiset: `Ok` when every row of one is in the other as often. `Err` is the readable diff.
pub fn compare_rows(expected: &[Row], actual: &[Row], rules: &TableRules<'_>) -> Result<(), String> {
    let canon = |r: &Row| canonical(&Value::Object(normalise_row(r, rules)));
    let mut counts: BTreeMap<String, i64> = BTreeMap::new();
    for r in expected {
        *counts.entry(canon(r)).or_default() += 1;
    }
    for r in actual {
        *counts.entry(canon(r)).or_default() -= 1;
    }
    if counts.values().all(|&c| c == 0) {
        return Ok(());
    }
    let pick = |rows: &[Row], want_positive: bool| -> Vec<Row> {
        let mut left = counts.clone();
        let mut out = Vec::new();
        for r in rows {
            let c = left.get_mut(&canon(r)).expect("counted");
            if (want_positive && *c > 0) || (!want_positive && *c < 0) {
                *c += if want_positive { -1 } else { 1 };
                out.push(normalise_row(r, rules));
            }
        }
        out
    };
    let mut missing = pick(expected, true);
    let mut extra = pick(actual, false);
    let mut out = format!(
        "expected {} rows, got {}: {} missing, {} extra\n",
        expected.len(),
        actual.len(),
        missing.len(),
        extra.len()
    );

    // Pair rows that only changed, so the diff names the columns.
    let mut changed = Vec::new();
    let mut i = 0;
    while i < missing.len() {
        let m = &missing[i];
        let best = extra
            .iter()
            .enumerate()
            .filter(|(_, e)| {
                if rules.key.is_empty() {
                    let same = m
                        .iter()
                        .filter(|(k, v)| e.get(*k).is_some_and(|w| values_equal(v, w)))
                        .count();
                    same * 2 >= m.len().max(1)
                } else {
                    rules.key.iter().all(|k| match (m.get(*k), e.get(*k)) {
                        (Some(a), Some(b)) => values_equal(a, b),
                        (None, None) => true,
                        _ => false,
                    })
                }
            })
            .max_by_key(|(_, e)| {
                m.iter()
                    .filter(|(k, v)| e.get(*k).is_some_and(|w| values_equal(v, w)))
                    .count()
            })
            .map(|(j, _)| j);
        if let Some(j) = best {
            changed.push((missing.remove(i), extra.remove(j)));
        } else {
            i += 1;
        }
    }
    let mut shown = 0;
    for (m, e) in &changed {
        if shown == SHOWN {
            break;
        }
        shown += 1;
        let _ = writeln!(out, "  changed {}", row_label(m, rules));
        let cols: std::collections::BTreeSet<&String> = m.keys().chain(e.keys()).collect();
        for c in cols {
            let (a, b) = (m.get(c), e.get(c));
            let same = match (a, b) {
                (Some(a), Some(b)) => values_equal(a, b),
                _ => false,
            };
            if !same {
                let _ = writeln!(out, "      {c}: expected {}, got {}", show(a), show(b));
            }
        }
    }
    for r in &missing {
        if shown == SHOWN {
            break;
        }
        shown += 1;
        let _ = writeln!(out, "  - missing {}", canonical(&Value::Object(r.clone())));
    }
    for r in &extra {
        if shown == SHOWN {
            break;
        }
        shown += 1;
        let _ = writeln!(out, "  + extra   {}", canonical(&Value::Object(r.clone())));
    }
    let total = changed.len() + missing.len() + extra.len();
    if total > shown {
        let _ = writeln!(out, "  … and {} more", total - shown);
    }
    Err(out)
}

fn normalise_row(r: &Row, rules: &TableRules<'_>) -> Row {
    let mut out = r.clone();
    for c in rules.json_columns {
        if let Some(Value::String(s)) = out.get(*c)
            && let Ok(v) = serde_json::from_str::<Value>(s)
        {
            out.insert((*c).to_string(), v);
        }
    }
    out
}

fn row_label(r: &Row, rules: &TableRules<'_>) -> String {
    if rules.key.is_empty() {
        return canonical(&Value::Object(r.clone()));
    }
    rules
        .key
        .iter()
        .map(|k| format!("{k}={}", show(r.get(*k))))
        .collect::<Vec<_>>()
        .join(" ")
}

fn show(v: Option<&Value>) -> String {
    v.map_or_else(|| "(absent)".to_string(), canonical)
}

// ---- JSON ----

/// Compares `actual` with the value at the JSON pointer `pointer` (`""` for the whole file, `"/parsed"`) of the golden file
/// `rel`; panics with every difference's path. Blessing sets that value and writes the file (two-space indent, keys sorted).
pub fn assert_json_file(rel: &str, pointer: &str, actual: &Value) {
    let mut file = read_json(rel);
    let expected = file
        .pointer(pointer)
        .unwrap_or_else(|| panic!("golden file {rel}: nothing at {pointer:?}"));
    if json_diff(actual, expected).is_empty() {
        return;
    }
    if !blessing() {
        assert_json(&format!("{rel} {pointer}"), actual, expected);
    }
    *file.pointer_mut(pointer).expect("checked above") = actual.clone();
    let text = serde_json::to_string_pretty(&file).expect("JSON");
    write_golden(rel, &format!("{text}\n"));
}

/// Compares two JSON values parsed; panics with every difference's path.
pub fn assert_json(what: &str, actual: &Value, expected: &Value) {
    let diff = json_diff(actual, expected);
    if !diff.is_empty() {
        let mut out = format!("{what} differs from the expected value ({} differences)\n", diff.len());
        for d in diff.iter().take(SHOWN) {
            let _ = writeln!(out, "  {d}");
        }
        if diff.len() > SHOWN {
            let _ = writeln!(out, "  … and {} more", diff.len() - SHOWN);
        }
        panic!("{out}");
    }
}

/// Every difference between `actual` and `expected`, as `$.path: expected …, got …`. Empty when equal.
pub fn json_diff(actual: &Value, expected: &Value) -> Vec<String> {
    let mut out = Vec::new();
    diff_at("$", actual, expected, &mut out);
    out
}

fn diff_at(path: &str, actual: &Value, expected: &Value, out: &mut Vec<String>) {
    match (actual, expected) {
        (Value::Object(a), Value::Object(e)) => {
            for (k, ev) in e {
                match a.get(k) {
                    Some(av) => diff_at(&format!("{path}.{k}"), av, ev, out),
                    None => out.push(format!("{path}.{k}: expected {}, absent", canonical(ev))),
                }
            }
            for (k, av) in a {
                if !e.contains_key(k) {
                    out.push(format!("{path}.{k}: not expected, got {}", canonical(av)));
                }
            }
        }
        (Value::Array(a), Value::Array(e)) => {
            if a.len() != e.len() {
                out.push(format!("{path}: expected {} elements, got {}", e.len(), a.len()));
            }
            for (i, (av, ev)) in a.iter().zip(e).enumerate() {
                diff_at(&format!("{path}[{i}]"), av, ev, out);
            }
        }
        _ if values_equal(actual, expected) => {}
        _ => out.push(format!(
            "{path}: expected {}, got {}",
            canonical(expected),
            canonical(actual)
        )),
    }
}

/// JSON equality with numbers by value (`2.0` equals `2`, `1e3` equals `1000`) and key order ignored.
pub fn values_equal(a: &Value, b: &Value) -> bool {
    match (a, b) {
        (Value::Number(x), Value::Number(y)) => number_text(x) == number_text(y),
        (Value::Object(x), Value::Object(y)) => {
            x.len() == y.len() && x.iter().all(|(k, v)| y.get(k).is_some_and(|w| values_equal(v, w)))
        }
        (Value::Array(x), Value::Array(y)) => x.len() == y.len() && x.iter().zip(y).all(|(v, w)| values_equal(v, w)),
        _ => a == b,
    }
}

/// One text per value, equal exactly when [`values_equal`]: keys sorted, compact, numbers in one form.
pub fn canonical(v: &Value) -> String {
    let mut s = String::new();
    write_canonical(v, &mut s);
    s
}

fn write_canonical(v: &Value, s: &mut String) {
    match v {
        Value::Number(n) => s.push_str(&number_text(n)),
        Value::Array(a) => {
            s.push('[');
            for (i, x) in a.iter().enumerate() {
                if i > 0 {
                    s.push(',');
                }
                write_canonical(x, s);
            }
            s.push(']');
        }
        Value::Object(o) => {
            s.push('{');
            let mut keys: Vec<&String> = o.keys().collect();
            keys.sort();
            for (i, k) in keys.into_iter().enumerate() {
                if i > 0 {
                    s.push(',');
                }
                s.push_str(&Value::String(k.clone()).to_string());
                s.push(':');
                write_canonical(&o[k], s);
            }
            s.push('}');
        }
        other => s.push_str(&other.to_string()),
    }
}

/// A number's value as one text: integers exactly, anything else by its nearest double.
fn number_text(n: &serde_json::Number) -> String {
    let t = n.to_string();
    if !t.contains(['.', 'e', 'E'])
        && let Ok(i) = t.parse::<i128>()
    {
        return i.to_string();
    }
    match t.parse::<f64>() {
        Ok(f) if f.fract() == 0.0 && f.abs() < 9.0e15 => format!("{}", f as i64),
        Ok(f) => format!("{f:e}"),
        Err(_) => t,
    }
}

// ---- HTML ----

/// The README's normalising: the `<meta name="csrf" content="…">` value becomes `<csrf>`. (There is no CSP nonce yet; when one
/// is added, it is replaced here too.)
pub fn normalise_html(html: &str) -> String {
    const META: &str = "<meta name=\"csrf\" content=\"";
    let mut out = String::with_capacity(html.len());
    let mut rest = html;
    while let Some(i) = rest.find(META) {
        let start = i + META.len();
        out.push_str(&rest[..start]);
        let end = rest[start..].find('"').map_or(rest.len(), |j| start + j);
        out.push_str("<csrf>");
        rest = &rest[end..];
    }
    out.push_str(rest);
    out
}

/// Compares a rendered page with the golden page at `rel` (`pages/report.html`) byte for byte after [`normalise_html`].
/// Blessing writes the page as rendered.
pub fn assert_html(rel: &str, actual: &str) {
    let expected = normalise_html(&read_text(rel));
    if let Some(diff) = text_diff(&expected, &normalise_html(actual)) {
        if !blessing() {
            panic!("page {rel} differs from the golden file (an intended change: PLAYD_BLESS=1)\n{diff}");
        }
        write_golden(rel, actual);
    }
}

/// `None` when equal; else where the first difference is, with three lines either side.
pub fn text_diff(expected: &str, actual: &str) -> Option<String> {
    if expected == actual {
        return None;
    }
    let at = expected.bytes().zip(actual.bytes()).take_while(|(a, b)| a == b).count();
    let line = expected[..floor_char(expected, at)].matches('\n').count();
    let col = at - expected[..floor_char(expected, at)].rfind('\n').map_or(0, |i| i + 1);
    let el: Vec<&str> = expected.split('\n').collect();
    let al: Vec<&str> = actual.split('\n').collect();
    let mut out = format!(
        "first difference at byte {at}, line {}, column {} (expected {} bytes, got {})\n",
        line + 1,
        col + 1,
        expected.len(),
        actual.len()
    );
    let from = line.saturating_sub(3);
    let clip = |s: &str| -> String {
        if s.len() <= 240 {
            return s.to_string();
        }
        let c = floor_char(s, col.saturating_sub(80));
        let e = floor_char(s, (col + 160).min(s.len()));
        format!("…{}…", &s[c..e])
    };
    for i in from..(line + 4) {
        match (el.get(i), al.get(i)) {
            (Some(e), Some(a)) if e == a => {
                let _ = writeln!(out, "  {:>6}   {}", i + 1, clip(e));
            }
            (e, a) => {
                if let Some(e) = e {
                    let _ = writeln!(out, "  {:>6} - {}", i + 1, clip(e));
                }
                if let Some(a) = a {
                    let _ = writeln!(out, "  {:>6} + {}", i + 1, clip(a));
                }
            }
        }
    }
    Some(out)
}

fn floor_char(s: &str, mut i: usize) -> usize {
    i = i.min(s.len());
    while !s.is_char_boundary(i) {
        i -= 1;
    }
    i
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn rows(v: Value) -> Vec<Row> {
        v.as_array()
            .unwrap()
            .iter()
            .map(|r| r.as_object().unwrap().clone())
            .collect()
    }

    #[test]
    fn rows_compare_as_a_multiset_with_numbers_by_value() {
        let e = rows(json!([{"a": 1, "b": "x"}, {"a": 2.0, "b": "y"}]));
        let a = rows(json!([{"a": 2, "b": "y"}, {"a": 1, "b": "x"}]));
        assert!(compare_rows(&e, &a, &TableRules::default()).is_ok());
        let twice = rows(json!([{"a": 1, "b": "x"}, {"a": 1, "b": "x"}]));
        assert!(compare_rows(&twice, &a, &TableRules::default()).is_err());
    }

    #[test]
    fn a_changed_row_names_its_columns() {
        let e = rows(json!([{"id": 1, "name": "A", "n": 3}, {"id": 2, "name": "B", "n": 4}]));
        let a = rows(
            json!([{"id": 1, "name": "A", "n": 5}, {"id": 2, "name": "B", "n": 4}, {"id": 3, "name": "C", "n": 1}]),
        );
        let d = compare_rows(
            &e,
            &a,
            &TableRules {
                key: &["id"],
                ..Default::default()
            },
        )
        .unwrap_err();
        assert!(d.contains("changed id=1"), "{d}");
        assert!(d.contains("n: expected 3, got 5"), "{d}");
        assert!(d.contains("+ extra"), "{d}");
    }

    #[test]
    fn json_columns_compare_parsed() {
        let e = rows(json!([{"m": "{\"a\":1,\"b\":[true]}"}]));
        let a = rows(json!([{"m": "{\"b\": [true], \"a\": 1.0}"}]));
        assert!(compare_rows(&e, &a, &TableRules::default()).is_err());
        assert!(
            compare_rows(
                &e,
                &a,
                &TableRules {
                    json_columns: &["m"],
                    ..Default::default()
                }
            )
            .is_ok()
        );
    }

    #[test]
    fn json_diff_gives_paths() {
        let d = json_diff(
            &json!({"a": {"b": [1, 2]}, "c": 1}),
            &json!({"a": {"b": [1, 3]}, "d": 1}),
        );
        assert_eq!(
            d,
            vec![
                "$.a.b[1]: expected 3, got 2",
                "$.d: expected 1, absent",
                "$.c: not expected, got 1"
            ]
        );
        assert!(json_diff(&json!({"x": 1e3}), &json!({"x": 1000})).is_empty());
    }

    #[test]
    fn html_normalises_only_the_csrf_value() {
        let a = "<head><meta name=\"csrf\" content=\"abc\"><p>1</p>";
        let b = "<head><meta name=\"csrf\" content=\"def\"><p>1</p>";
        assert_eq!(normalise_html(a), normalise_html(b));
        let d = text_diff("a\nb\nc", "a\nB\nc").unwrap();
        assert!(d.contains("line 2, column 1"), "{d}");
        assert!(d.contains("- b") && d.contains("+ B"), "{d}");
    }

    #[test]
    fn the_corpus_is_found() {
        assert!(path("README.md").is_file());
        assert!(!read_jsonl("derive/handmade/games.jsonl").is_empty());
    }
}
