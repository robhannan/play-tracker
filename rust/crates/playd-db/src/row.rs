//! Rows read whole, with getters that convert between types as Android's cursor (and `JdbcSql`'s `RowsCursor`) does.

use rusqlite::Connection;
use rusqlite::types::Value;

use crate::Result;

/// Runs `sql` with `args` bound as text (Android's `rawQuery`: SQLite's column affinity converts them) and reads every
/// row. The report's queries return at most a few thousand rows.
pub fn query(conn: &Connection, sql: &str, args: &[&str]) -> Result<Vec<Row>> {
    let mut st = conn.prepare(sql)?;
    let n = st.column_count();
    let mut rows = st.query(rusqlite::params_from_iter(args.iter()))?;
    let mut out = Vec::new();
    while let Some(r) = rows.next()? {
        let mut values = Vec::with_capacity(n);
        for i in 0..n {
            values.push(r.get::<_, Value>(i)?);
        }
        out.push(Row(values));
    }
    Ok(out)
}

/// One row. The getters take a column index, as a cursor does, and panic on an index past the row's end.
#[derive(Clone, Debug, PartialEq)]
pub struct Row(pub Vec<Value>);

impl Row {
    pub fn len(&self) -> usize {
        self.0.len()
    }

    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }

    pub fn is_null(&self, i: usize) -> bool {
        matches!(self.0[i], Value::Null)
    }

    /// Text; an integer or real as its decimal text, a blob as UTF-8; null as `None`.
    pub fn string(&self, i: usize) -> Option<String> {
        match &self.0[i] {
            Value::Null => None,
            Value::Integer(n) => Some(n.to_string()),
            Value::Real(x) => Some(real_text(*x)),
            Value::Text(s) => Some(s.clone()),
            Value::Blob(b) => Some(String::from_utf8_lossy(b).into_owned()),
        }
    }

    /// A whole number; text as its longest leading number (SQLite's rule), else 0; null as 0.
    pub fn long(&self, i: usize) -> i64 {
        match &self.0[i] {
            Value::Null => 0,
            Value::Integer(n) => *n,
            Value::Real(x) => *x as i64,
            Value::Text(s) => leading_number(s) as i64,
            Value::Blob(b) => leading_number(&String::from_utf8_lossy(b)) as i64,
        }
    }

    /// [`Row::long`] cut to 32 bits, as a cursor's `getInt`.
    pub fn int(&self, i: usize) -> i32 {
        self.long(i) as i32
    }

    pub fn double(&self, i: usize) -> f64 {
        match &self.0[i] {
            Value::Null => 0.0,
            Value::Integer(n) => *n as f64,
            Value::Real(x) => *x,
            Value::Text(s) => leading_number(s),
            Value::Blob(b) => leading_number(&String::from_utf8_lossy(b)),
        }
    }

    /// Bytes; text as its UTF-8, a number as its text; null as `None`.
    pub fn blob(&self, i: usize) -> Option<Vec<u8>> {
        match &self.0[i] {
            Value::Blob(b) => Some(b.clone()),
            _ => self.string(i).map(String::into_bytes),
        }
    }
}

/// SQLite's text-to-number rule, as `RowsCursor.leadingNumber`: the longest leading number (after leading whitespace),
/// else 0.
fn leading_number(s: &str) -> f64 {
    let t = s.trim_start();
    let b = t.as_bytes();
    let mut end = 0;
    if end < b.len() && (b[end] == b'+' || b[end] == b'-') {
        end += 1;
    }
    let int_start = end;
    while end < b.len() && b[end].is_ascii_digit() {
        end += 1;
    }
    let int_digits = end - int_start;
    let mut frac_digits = 0;
    if end < b.len() && b[end] == b'.' {
        let mut k = end + 1;
        while k < b.len() && b[k].is_ascii_digit() {
            k += 1;
        }
        frac_digits = k - end - 1;
        if int_digits > 0 || frac_digits > 0 {
            end = k;
        }
    }
    if int_digits == 0 && frac_digits == 0 {
        return 0.0;
    }
    if end < b.len() && (b[end] == b'e' || b[end] == b'E') {
        let mut k = end + 1;
        if k < b.len() && (b[k] == b'+' || b[k] == b'-') {
            k += 1;
        }
        let exp_start = k;
        while k < b.len() && b[k].is_ascii_digit() {
            k += 1;
        }
        if k > exp_start {
            end = k;
        }
    }
    t[..end].parse().unwrap_or(0.0)
}

/// A real's text as the JVM writes a `Double` (what `JdbcSql`, which made the corpus, returns): `125.0`, `0.001`,
/// `1.0E7`, `1.5E-4`.
fn real_text(x: f64) -> String {
    if !x.is_finite() {
        return if x.is_nan() {
            "NaN".into()
        } else if x > 0.0 {
            "Infinity".into()
        } else {
            "-Infinity".into()
        };
    }
    let a = x.abs();
    if a == 0.0 || (1e-3..1e7).contains(&a) {
        return format!("{x:?}");
    }
    let e = format!("{x:e}");
    let (mantissa, exp) = e.split_once('e').unwrap_or((&e, "0"));
    let mantissa = if mantissa.contains('.') {
        mantissa.to_string()
    } else {
        format!("{mantissa}.0")
    };
    format!("{mantissa}E{exp}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn leading_numbers_as_sqlite_reads_them() {
        assert_eq!(leading_number("42"), 42.0);
        assert_eq!(leading_number("  -7abc"), -7.0);
        assert_eq!(leading_number("3.5x"), 3.5);
        assert_eq!(leading_number(".5"), 0.5);
        assert_eq!(leading_number("5."), 5.0);
        assert_eq!(leading_number("1e3"), 1000.0);
        assert_eq!(leading_number("1e"), 1.0);
        assert_eq!(leading_number("2026-12-15"), 2026.0);
        assert_eq!(leading_number("abc"), 0.0);
        assert_eq!(leading_number("."), 0.0);
        assert_eq!(leading_number("-"), 0.0);
        assert_eq!(leading_number(""), 0.0);
    }

    #[test]
    fn reals_as_the_jvm_writes_them() {
        assert_eq!(real_text(125.0), "125.0");
        assert_eq!(real_text(0.25), "0.25");
        assert_eq!(real_text(0.001), "0.001");
        assert_eq!(real_text(-3.5), "-3.5");
        assert_eq!(real_text(0.0), "0.0");
        assert_eq!(real_text(1e7), "1.0E7");
        assert_eq!(real_text(1.5e-4), "1.5E-4");
        assert_eq!(real_text(12345678.9), "1.23456789E7");
    }

    #[test]
    fn getters_convert_like_a_cursor() {
        let r = Row(vec![
            Value::Null,
            Value::Integer(7),
            Value::Real(2.5),
            Value::Text("12 minutes".into()),
            Value::Blob(b"hi".to_vec()),
        ]);
        assert!(r.is_null(0));
        assert_eq!(r.string(0), None);
        assert_eq!(r.long(0), 0);
        assert_eq!(r.string(1).as_deref(), Some("7"));
        assert_eq!(r.double(1), 7.0);
        assert_eq!(r.long(2), 2);
        assert_eq!(r.string(2).as_deref(), Some("2.5"));
        assert_eq!(r.long(3), 12);
        assert_eq!(r.int(3), 12);
        assert_eq!(r.string(4).as_deref(), Some("hi"));
        assert_eq!(r.blob(3), Some(b"12 minutes".to_vec()));
        assert_eq!(r.blob(0), None);
    }
}
