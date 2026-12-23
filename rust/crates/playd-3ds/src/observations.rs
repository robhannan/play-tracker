//! The observations the receiver takes (`POST /v1/observations`, PLAN 4.4).
//!
//! Each (title, day) is one `daily` observation, source `import:3ds`, `source_game_id` `3ds:<16 hex digits>`, platform
//! `nintendo3ds` (the id is a CSS class, which can't start with a digit), payload `{"date","minutes","sessions"}`
//! (sessions = launches that day), `dedupe_key` `import:3ds:<title id>:<date>`: a resend stores nothing (the receiver
//! keeps the first row for a dedupe key and counts the rest as duplicates).

use std::fmt::Write;

use crate::date::Date;
use crate::history::Day;
use crate::names::Names;
use crate::tid_hex;

pub const SOURCE: &str = "import:3ds";
pub const PLATFORM: &str = "nintendo3ds";
/// Observations per request.
pub const CHUNK: usize = 500;

/// A day's dedupe key.
pub fn dedupe_key(tid: u64, date: Date) -> String {
    format!("{SOURCE}:{}:{date}", tid_hex(tid))
}

/// `s` as a JSON string, escaped as `JSON.stringify` does.
pub fn json_string(out: &mut String, s: &str) {
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\u{8}' => out.push_str("\\b"),
            '\u{c}' => out.push_str("\\f"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if c < ' ' => {
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

/// The observations for `days` as a JSON array, observed at noon UTC on `import_date` (`YYYY-MM-DD`). A title with no
/// name gets `"title":null`. The same bytes `tools/import-3ds` sent before this crate (key order included).
pub fn build(days: &[Day], names: &Names, import_date: &str) -> String {
    let mut out = String::from("[");
    for (i, d) in days.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        let tid = tid_hex(d.tid);
        out.push_str("{\"source\":");
        json_string(&mut out, SOURCE);
        out.push_str(",\"kind\":\"daily\",\"observed_at\":");
        json_string(&mut out, &format!("{import_date}T12:00:00Z"));
        out.push_str(",\"source_game_id\":");
        json_string(&mut out, &format!("3ds:{tid}"));
        out.push_str(",\"title\":");
        match names.get(&d.tid) {
            Some(n) => json_string(&mut out, n),
            None => out.push_str("null"),
        }
        out.push_str(",\"platform\":");
        json_string(&mut out, PLATFORM);
        let _ = write!(
            out,
            ",\"payload\":{{\"date\":\"{}\",\"minutes\":{},\"sessions\":{}}}",
            d.date,
            d.minutes(),
            d.sessions
        );
        out.push_str(",\"dedupe_key\":");
        json_string(&mut out, &dedupe_key(d.tid, d.date));
        out.push('}');
    }
    out.push(']');
    out
}

/// One title's totals.
#[derive(Debug, Clone, PartialEq)]
pub struct TitleTotal {
    pub tid: u64,
    pub seconds: u64,
    /// The sum of each day's `seconds / 3600`, in the days' order (what the TypeScript tool summed and printed).
    pub hours: f64,
    pub days: u32,
    pub first: Date,
    pub last: Date,
}

/// Hours per title, most first (then by title id).
pub fn per_title(days: &[Day]) -> Vec<TitleTotal> {
    let mut m: Vec<TitleTotal> = Vec::new();
    let mut at: std::collections::BTreeMap<u64, usize> = std::collections::BTreeMap::new();
    for d in days {
        let i = *at.entry(d.tid).or_insert_with(|| {
            m.push(TitleTotal {
                tid: d.tid,
                seconds: 0,
                hours: 0.0,
                days: 0,
                first: d.date,
                last: d.date,
            });
            m.len() - 1
        });
        let t = &mut m[i];
        t.seconds += d.seconds;
        t.hours += d.seconds as f64 / 3600.0;
        t.days += 1;
        t.first = t.first.min(d.date);
        t.last = t.last.max(d.date);
    }
    m.sort_by(|a, b| b.hours.total_cmp(&a.hours).then(a.tid.cmp(&b.tid)));
    m
}
