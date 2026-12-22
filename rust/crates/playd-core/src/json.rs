//! `org.json` 20240303's meanings over `serde_json` values (the Kotlin code's JSON library, `org.json` on the JVM and its
//! fork on Android). The Kotlin code leans on its coercions everywhere, so they are reproduced exactly here:
//!
//! - **Numbers** ([`JNum`]): org.json turns a number's text into an `Integer`, `Long`, `BigInteger`, `BigDecimal` or (only
//!   for a negative zero) `Double`, and `optInt` and friends then use Java's `Number.intValue()`, which wraps a `Long` or
//!   `BigInteger` to its low 32 bits and truncates a `BigDecimal`. The workspace enables `serde_json`'s
//!   `arbitrary_precision`, so every number keeps its text and [`JNum::of`] sees what org.json saw.
//! - **`opt*`** ([`OrgJson`]): `optString` writes any non-null value as text, `optInt` / `optLong` / `optDouble` read numbers
//!   and numeric strings, `optBoolean` reads booleans and the strings `"true"`/`"false"` in any case; JSON null and a
//!   missing key both give the default. The type checks the Kotlin code writes as `opt(k) as? String`, `as? Number`,
//!   `as? Boolean` and `as? JSONObject` are [`OrgJson::opt_str`], [`OrgJson::opt_number`], [`OrgJson::opt_bool`] and
//!   [`OrgJson::opt_object`]: no coercion.
//! - **Writing** ([`org_json_string`]): org.json's compact text (its escaping of `</`, control and some Unicode characters,
//!   and its number forms). Keys come out sorted, not in org.json's `HashMap` order: only the length and the parsed value
//!   are meant to match (see "WP16 · R2a" in PLAN.md section 8).
//! - **Order-free text** ([`canonical`]): one text per value, for tie-breaks that the Kotlin code makes on
//!   `payload.toString()` (the rule is in PLAN.md section 8, "WP16 · R2a").
//!
//! Not reproduced: org.json's lenient parser (unquoted strings, single quotes, comments) and its refusal of duplicate keys;
//! `serde_json` is strict and keeps the last duplicate. Numeric strings with non-ASCII digits and hex floats, which Java's
//! number parsers accept, are not numbers here.

use std::cmp::Ordering;

pub use serde_json::{Map, Number, Value};

/// A JSON object, as org.json's `JSONObject`.
pub type JsonObject = Map<String, Value>;

/// The Java number org.json makes of a number's text (`JSONObject.stringToNumber`).
#[derive(Clone, Debug, PartialEq)]
pub enum JNum {
    /// Fits in 31 bits plus sign.
    Integer(i32),
    /// Fits in 63 bits plus sign, not in 31.
    Long(i64),
    /// Bigger: the decimal digits, with a leading `-` when negative.
    BigInteger(String),
    /// Any text with `.`, `e` or `E`: unscaled magnitude digits (no leading zeros; `"0"` for zero) and Java's scale.
    BigDecimal { negative: bool, digits: String, scale: i64 },
    /// Only `-0`, `-0.0` and the like (BigDecimal has no negative zero), and numeric strings Java's `Double.valueOf` reads
    /// but `BigDecimal` does not (`"1.5f"`).
    Double(f64),
}

impl JNum {
    /// `JSONObject.stringToNumber`: `None` where it throws.
    pub fn parse(val: &str) -> Option<JNum> {
        let b = val.as_bytes();
        let initial = *b.first()?;
        if !(initial.is_ascii_digit() || initial == b'-') {
            return None;
        }
        if val.contains(['.', 'e', 'E']) || val == "-0" {
            if let Some((negative, digits, scale)) = big_decimal(val) {
                if initial == b'-' && digits == "0" {
                    return Some(JNum::Double(-0.0));
                }
                return Some(JNum::BigDecimal {
                    negative,
                    digits,
                    scale,
                });
            }
            // Double.valueOf: trims, takes a trailing f/F/d/D (hex floats are not read here).
            let t = val.trim_matches(|c: char| c <= ' ');
            let t = t.strip_suffix(['f', 'F', 'd', 'D']).unwrap_or(t);
            big_decimal(t)?;
            let d: f64 = t.parse().ok()?;
            return d.is_finite().then_some(JNum::Double(d));
        }
        // Java number parsers treat 00, 01, -01 … as octal, so org.json refuses them.
        if initial == b'0' && b.len() > 1 && b[1].is_ascii_digit() {
            return None;
        }
        if initial == b'-' && b.len() > 2 && b[1] == b'0' && b[2].is_ascii_digit() {
            return None;
        }
        let (negative, digits) = match b[0] {
            b'-' => (true, &val[1..]),
            _ => (false, val),
        };
        if digits.is_empty() || !digits.bytes().all(|c| c.is_ascii_digit()) {
            return None;
        }
        if let Ok(n) = val.parse::<i64>() {
            return Some(match i32::try_from(n) {
                Ok(i) => JNum::Integer(i),
                Err(_) => JNum::Long(n),
            });
        }
        let trimmed = digits.trim_start_matches('0');
        Some(JNum::BigInteger(format!(
            "{}{}",
            if negative { "-" } else { "" },
            trimmed
        )))
    }

    /// What org.json holds for a parsed JSON number.
    pub fn of(n: &Number) -> JNum {
        let text = n.to_string();
        JNum::parse(&text).unwrap_or_else(|| JNum::Double(n.as_f64().unwrap_or(f64::NAN)))
    }

    /// `Number.intValue()`: an `Integer` as is; a `Long`, `BigInteger` or (truncated) `BigDecimal` cut to its low 32 bits;
    /// a `Double` saturating.
    pub fn int_value(&self) -> i32 {
        match self {
            JNum::Integer(i) => *i,
            JNum::Double(d) => *d as i32,
            _ => self.long_value() as i32,
        }
    }

    /// `Number.longValue()`: low 64 bits of the (truncated) integer; a `Double` saturating.
    pub fn long_value(&self) -> i64 {
        match self {
            JNum::Integer(i) => i64::from(*i),
            JNum::Long(l) => *l,
            JNum::BigInteger(s) => {
                let (neg, d) = s.strip_prefix('-').map_or((false, s.as_str()), |d| (true, d));
                low_bits(neg, d, 0)
            }
            JNum::BigDecimal {
                negative,
                digits,
                scale,
            } => low_bits(*negative, digits, -*scale),
            JNum::Double(d) => *d as i64,
        }
    }

    /// `Number.doubleValue()`: the nearest double (infinite when out of range).
    pub fn double_value(&self) -> f64 {
        match self {
            JNum::Integer(i) => f64::from(*i),
            JNum::Long(l) => *l as f64,
            JNum::BigInteger(s) => s.parse().unwrap_or(f64::NAN),
            JNum::BigDecimal {
                negative,
                digits,
                scale,
            } => {
                let v: f64 = format!("{digits}e{}", -scale).parse().unwrap_or(f64::NAN);
                if *negative { -v } else { v }
            }
            JNum::Double(d) => *d,
        }
    }

    /// `Number.toString()`: what `optString` gives for a number (`1E+3`, `1.50`, `-0.0`).
    pub fn to_java_string(&self) -> String {
        match self {
            JNum::Integer(i) => i.to_string(),
            JNum::Long(l) => l.to_string(),
            JNum::BigInteger(s) => s.clone(),
            JNum::BigDecimal {
                negative,
                digits,
                scale,
            } => big_decimal_string(*negative, digits, *scale),
            JNum::Double(d) => java_double_string(*d),
        }
    }

    /// The text org.json writes for this number (`JSONObject.numberToString`): trailing zeros after a point dropped, so
    /// `2.0` is written `2` and `1.50` is `1.5`.
    pub fn to_json_text(&self) -> String {
        let s = self.to_java_string();
        if s.find('.').is_some_and(|i| i > 0) && !s.contains(['e', 'E']) {
            let t = s.trim_end_matches('0');
            return t.strip_suffix('.').unwrap_or(t).to_string();
        }
        s
    }
}

/// `new BigDecimal(String)` over ASCII: sign, digits with at most one point (at least one digit), optional exponent.
/// Gives (negative, unscaled magnitude without leading zeros, scale).
fn big_decimal(s: &str) -> Option<(bool, String, i64)> {
    let (negative, rest) = match s.as_bytes().first()? {
        b'-' => (true, &s[1..]),
        b'+' => (false, &s[1..]),
        _ => (false, s),
    };
    let (mantissa, exp) = match rest.find(['e', 'E']) {
        Some(i) => (&rest[..i], Some(&rest[i + 1..])),
        None => (rest, None),
    };
    let (int, frac) = match mantissa.find('.') {
        Some(i) => (&mantissa[..i], &mantissa[i + 1..]),
        None => (mantissa, ""),
    };
    if int.len() + frac.len() == 0 || !int.bytes().chain(frac.bytes()).all(|c| c.is_ascii_digit()) {
        return None;
    }
    let exp: i64 = match exp {
        None => 0,
        Some(e) => {
            let d = e.strip_prefix(['+', '-']).unwrap_or(e);
            if d.is_empty() || d.len() > 10 || !d.bytes().all(|c| c.is_ascii_digit()) {
                return None;
            }
            e.parse().ok()?
        }
    };
    let scale = frac.len() as i64 - exp;
    if scale < i64::from(i32::MIN) || scale > i64::from(i32::MAX) {
        return None;
    }
    let all = format!("{int}{frac}");
    let digits = all.trim_start_matches('0');
    let digits = if digits.is_empty() {
        "0".to_string()
    } else {
        digits.to_string()
    };
    Some((negative, digits, scale))
}

/// The low 64 bits of the integer part of ±digits × 10^exp (two's complement), as `BigInteger.longValue()`.
fn low_bits(negative: bool, digits: &str, exp: i64) -> i64 {
    let keep = if exp >= 0 {
        digits.len()
    } else {
        digits.len().saturating_sub(exp.unsigned_abs() as usize)
    };
    let mut v: u64 = 0;
    for c in digits[..keep].bytes() {
        v = v.wrapping_mul(10).wrapping_add(u64::from(c - b'0'));
    }
    // Multiplying by 10 sixty-four times makes the low 64 bits zero (10^64 has 2^64 as a factor).
    for _ in 0..exp.clamp(0, 64) {
        v = v.wrapping_mul(10);
    }
    let v = if negative { v.wrapping_neg() } else { v };
    v as i64
}

/// `BigDecimal.toString()`: plain when the scale is positive and the exponent at least -6, else scientific (`1E+3`).
fn big_decimal_string(negative: bool, coeff: &str, scale: i64) -> String {
    let sign = if negative && coeff != "0" { "-" } else { "" };
    if scale == 0 {
        return format!("{sign}{coeff}");
    }
    let adjusted = -scale + (coeff.len() as i64 - 1);
    if scale > 0 && adjusted >= -6 {
        let scale = scale as usize;
        return if coeff.len() > scale {
            let (a, b) = coeff.split_at(coeff.len() - scale);
            format!("{sign}{a}.{b}")
        } else {
            format!("{sign}0.{}{coeff}", "0".repeat(scale - coeff.len()))
        };
    }
    let mut s = format!("{sign}{}", &coeff[..1]);
    if coeff.len() > 1 {
        s.push('.');
        s.push_str(&coeff[1..]);
    }
    if adjusted != 0 {
        s.push('E');
        if adjusted > 0 {
            s.push('+');
        }
        s.push_str(&adjusted.to_string());
    }
    s
}

/// `Double.toString(d)`: `125.0`, `0.001`, `1.0E7`, `1.5E-4`, `-0.0`, `NaN`, `Infinity` (shortest digits, as JDK 19 and later).
pub fn java_double_string(x: f64) -> String {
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

// ---- opt* ----

/// Where a value is looked up: an object by key, an array by index.
pub trait OrgJson<K> {
    /// `opt(k)`: `None` when absent (or out of range). JSON null is `Some(Value::Null)` (org.json's `JSONObject.NULL`).
    fn opt(&self, k: K) -> Option<&Value>;

    /// `has(k)`: present, even as null.
    fn has(&self, k: K) -> bool {
        self.opt(k).is_some()
    }

    /// `isNull(k)`: absent or JSON null.
    fn is_null(&self, k: K) -> bool {
        matches!(self.opt(k), None | Some(Value::Null))
    }

    /// `opt(k) as? String`: a JSON string only.
    fn opt_str(&self, k: K) -> Option<&str> {
        self.opt(k).and_then(Value::as_str)
    }

    /// `opt(k) as? Number`: a JSON number only (strings are not numbers here).
    fn opt_number(&self, k: K) -> Option<JNum> {
        match self.opt(k) {
            Some(Value::Number(n)) => Some(JNum::of(n)),
            _ => None,
        }
    }

    /// `opt(k) as? Boolean`: a JSON boolean only (`opt(k) == true` is `opt_bool(k) == Some(true)`).
    fn opt_bool(&self, k: K) -> Option<bool> {
        self.opt(k).and_then(Value::as_bool)
    }

    /// `optJSONObject(k)` (`opt(k) as? JSONObject`).
    fn opt_object(&self, k: K) -> Option<&JsonObject> {
        self.opt(k).and_then(Value::as_object)
    }

    /// `optJSONArray(k)` (`opt(k) as? JSONArray`).
    fn opt_array(&self, k: K) -> Option<&Vec<Value>> {
        self.opt(k).and_then(Value::as_array)
    }

    /// `optString(k)`: `""` for absent or null, else the value as text.
    fn opt_string(&self, k: K) -> String {
        self.opt_string_or(k, "")
    }

    /// `optString(k, default)`: a string as is, a number as Java writes it (`1E+3`), a boolean as `true`/`false`, an object
    /// or array as org.json's text (keys sorted here, `HashMap` order there); absent or null gives `default`.
    fn opt_string_or(&self, k: K, default: &str) -> String {
        match self.opt(k) {
            None | Some(Value::Null) => default.to_string(),
            Some(Value::String(s)) => s.clone(),
            Some(Value::Number(n)) => JNum::of(n).to_java_string(),
            Some(Value::Bool(b)) => b.to_string(),
            Some(v) => org_json_string(v),
        }
    }

    /// `optNumber(k)`: a number, or a string org.json reads as one (`"12"`, `"12.7"`, `"1e3"`; not `" 12"`, `"+5"`, `"012"`).
    fn opt_number_coerced(&self, k: K) -> Option<JNum> {
        match self.opt(k)? {
            Value::Number(n) => Some(JNum::of(n)),
            Value::String(s) => JNum::parse(s),
            _ => None,
        }
    }

    /// `optInt(k)`: 0 unless [`OrgJson::opt_number_coerced`] reads it; then `intValue()` (wraps, truncates).
    fn opt_int(&self, k: K) -> i32 {
        self.opt_int_or(k, 0)
    }

    fn opt_int_or(&self, k: K, default: i32) -> i32 {
        self.opt_number_coerced(k).map_or(default, |n| n.int_value())
    }

    /// `optLong(k)`.
    fn opt_long(&self, k: K) -> i64 {
        self.opt_long_or(k, 0)
    }

    fn opt_long_or(&self, k: K, default: i64) -> i64 {
        self.opt_number_coerced(k).map_or(default, |n| n.long_value())
    }

    /// `optDouble(k)`: NaN when not a number.
    fn opt_double(&self, k: K) -> f64 {
        self.opt_double_or(k, f64::NAN)
    }

    fn opt_double_or(&self, k: K, default: f64) -> f64 {
        self.opt_number_coerced(k).map_or(default, |n| n.double_value())
    }

    /// `optBoolean(k)`: false unless a boolean or the string `true`/`false` in any case.
    fn opt_boolean(&self, k: K) -> bool {
        self.opt_boolean_or(k, false)
    }

    fn opt_boolean_or(&self, k: K, default: bool) -> bool {
        match self.opt(k) {
            Some(Value::Bool(b)) => *b,
            Some(Value::String(s)) if equals_ignore_case(s, "true") => true,
            Some(Value::String(s)) if equals_ignore_case(s, "false") => false,
            _ => default,
        }
    }
}

impl OrgJson<&str> for JsonObject {
    fn opt(&self, k: &str) -> Option<&Value> {
        self.get(k)
    }
}

impl OrgJson<&str> for Value {
    fn opt(&self, k: &str) -> Option<&Value> {
        self.as_object()?.get(k)
    }
}

impl OrgJson<usize> for [Value] {
    fn opt(&self, i: usize) -> Option<&Value> {
        self.get(i)
    }
}

impl OrgJson<usize> for Vec<Value> {
    fn opt(&self, i: usize) -> Option<&Value> {
        self.get(i)
    }
}

impl OrgJson<usize> for Value {
    fn opt(&self, i: usize) -> Option<&Value> {
        self.as_array()?.get(i)
    }
}

/// `String.equalsIgnoreCase`: per UTF-16 unit, equal, or equal after upper-casing, or after lower-casing that.
fn equals_ignore_case(a: &str, b: &str) -> bool {
    fn up(c: char) -> char {
        let mut u = c.to_uppercase();
        match (u.next(), u.next()) {
            (Some(x), None) => x,
            _ => c,
        }
    }
    fn low(c: char) -> char {
        let mut u = c.to_lowercase();
        match (u.next(), u.next()) {
            (Some(x), None) => x,
            _ => c,
        }
    }
    a.chars().count() == b.chars().count()
        && a.chars()
            .zip(b.chars())
            .all(|(x, y)| x == y || up(x) == up(y) || low(up(x)) == low(up(y)))
}

// ---- writing ----

/// org.json's compact text of `v` (`JSONObject.toString()`), keys in sorted order. Its length in UTF-16 units equals
/// org.json's whatever the key order ([`utf16_len`]).
pub fn org_json_string(v: &Value) -> String {
    let mut s = String::new();
    write_org(v, &mut s);
    s
}

fn write_org(v: &Value, s: &mut String) {
    match v {
        Value::Null => s.push_str("null"),
        Value::Bool(b) => s.push_str(if *b { "true" } else { "false" }),
        Value::Number(n) => {
            let t = JNum::of(n).to_json_text();
            if is_json_number(&t) {
                s.push_str(&t);
            } else {
                quote_into(&t, s);
            }
        }
        Value::String(t) => quote_into(t, s),
        Value::Array(a) => {
            s.push('[');
            for (i, x) in a.iter().enumerate() {
                if i > 0 {
                    s.push(',');
                }
                write_org(x, s);
            }
            s.push(']');
        }
        Value::Object(o) => {
            s.push('{');
            for (i, (k, x)) in o.iter().enumerate() {
                if i > 0 {
                    s.push(',');
                }
                quote_into(k, s);
                s.push(':');
                write_org(x, s);
            }
            s.push('}');
        }
    }
}

/// org.json's `NUMBER_PATTERN`: `-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?`.
fn is_json_number(t: &str) -> bool {
    let b = t.as_bytes();
    let mut i = usize::from(b.first() == Some(&b'-'));
    let digits = |i: &mut usize| {
        let s = *i;
        while *i < b.len() && b[*i].is_ascii_digit() {
            *i += 1;
        }
        *i - s
    };
    match b.get(i) {
        Some(b'0') => i += 1,
        Some(c) if c.is_ascii_digit() => {
            digits(&mut i);
        }
        _ => return false,
    }
    if b.get(i) == Some(&b'.') {
        i += 1;
        if digits(&mut i) == 0 {
            return false;
        }
    }
    if matches!(b.get(i), Some(b'e' | b'E')) {
        i += 1;
        if matches!(b.get(i), Some(b'+' | b'-')) {
            i += 1;
        }
        if digits(&mut i) == 0 {
            return false;
        }
    }
    i == b.len()
}

/// `JSONObject.quote`: `"` and `\` escaped, `/` only after `<`, the usual control escapes, and `\uXXXX` for other
/// characters below a space, U+0080 to U+009F and U+2000 to U+20FF.
pub fn quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    quote_into(s, &mut out);
    out
}

fn quote_into(t: &str, s: &mut String) {
    s.push('"');
    let mut prev = '\0';
    for c in t.chars() {
        match c {
            '\\' | '"' => {
                s.push('\\');
                s.push(c);
            }
            '/' => {
                if prev == '<' {
                    s.push('\\');
                }
                s.push(c);
            }
            '\u{8}' => s.push_str("\\b"),
            '\t' => s.push_str("\\t"),
            '\n' => s.push_str("\\n"),
            '\u{c}' => s.push_str("\\f"),
            '\r' => s.push_str("\\r"),
            c if c < ' ' || ('\u{80}'..'\u{a0}').contains(&c) || ('\u{2000}'..'\u{2100}').contains(&c) => {
                s.push_str(&format!("\\u{:04x}", c as u32));
            }
            c => s.push(c),
        }
        prev = c;
    }
    s.push('"');
}

/// A Kotlin `String.length`: UTF-16 code units.
pub fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

// ---- order-free text ----

/// One text per JSON value, whatever the key order it was written in: keys sorted, compact, numbers in org.json's
/// written form. Used where the Kotlin code sorts by `payload.toString()` (PLAN.md section 8, "WP16 · R2a").
pub fn canonical(v: &Value) -> String {
    org_json_string(v)
}

/// The order of two payloads where the Kotlin code compares `payload.toString()`: their [`canonical`] texts, compared as
/// Kotlin compares strings ([`crate::text::cmp_utf16`]).
pub fn cmp_canonical(a: &Value, b: &Value) -> Ordering {
    crate::text::cmp_utf16(&canonical(a), &canonical(b))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn obj(text: &str) -> JsonObject {
        serde_json::from_str(text).unwrap()
    }

    /// One row of `rust/golden`-free evidence: what org.json 20240303 does with `{"k": <json>}` (run on JDK 27 with
    /// `org.json:json:20240303`, 2026-12-22): optString(k, "<d>"), optInt(k, -99), optLong(k, -99), optDouble(k),
    /// optBoolean(k, false), optBoolean(k, true), the boxed type, and `toString()`.
    struct Case {
        json: &'static str,
        string: &'static str,
        int: i32,
        long: i64,
        double: &'static str,
        bool_false: bool,
        bool_true: bool,
        boxed: &'static str,
        written: &'static str,
    }

    const CASES: &[Case] = &[
        Case {
            json: "5",
            string: "5",
            int: 5,
            long: 5,
            double: "5.0",
            bool_false: false,
            bool_true: true,
            boxed: "Integer:5",
            written: "5",
        },
        Case {
            json: "-5",
            string: "-5",
            int: -5,
            long: -5,
            double: "-5.0",
            bool_false: false,
            bool_true: true,
            boxed: "Integer:-5",
            written: "-5",
        },
        Case {
            json: "2147483647",
            string: "2147483647",
            int: 2147483647,
            long: 2147483647,
            double: "2.147483647E9",
            bool_false: false,
            bool_true: true,
            boxed: "Integer:2147483647",
            written: "2147483647",
        },
        Case {
            json: "2147483648",
            string: "2147483648",
            int: -2147483648,
            long: 2147483648,
            double: "2.147483648E9",
            bool_false: false,
            bool_true: true,
            boxed: "Long:2147483648",
            written: "2147483648",
        },
        Case {
            json: "-2147483649",
            string: "-2147483649",
            int: 2147483647,
            long: -2147483649,
            double: "-2.147483649E9",
            bool_false: false,
            bool_true: true,
            boxed: "Long:-2147483649",
            written: "-2147483649",
        },
        Case {
            json: "9223372036854775807",
            string: "9223372036854775807",
            int: -1,
            long: 9223372036854775807,
            double: "9.223372036854776E18",
            bool_false: false,
            bool_true: true,
            boxed: "Long:9223372036854775807",
            written: "9223372036854775807",
        },
        Case {
            json: "9223372036854775808",
            string: "9223372036854775808",
            int: 0,
            long: -9223372036854775808,
            double: "9.223372036854776E18",
            bool_false: false,
            bool_true: true,
            boxed: "BigInteger:9223372036854775808",
            written: "9223372036854775808",
        },
        Case {
            json: "18446744073709551621",
            string: "18446744073709551621",
            int: 5,
            long: 5,
            double: "1.8446744073709552E19",
            bool_false: false,
            bool_true: true,
            boxed: "BigInteger:18446744073709551621",
            written: "18446744073709551621",
        },
        Case {
            json: "1.5",
            string: "1.5",
            int: 1,
            long: 1,
            double: "1.5",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:1.5",
            written: "1.5",
        },
        Case {
            json: "-1.5",
            string: "-1.5",
            int: -1,
            long: -1,
            double: "-1.5",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:-1.5",
            written: "-1.5",
        },
        Case {
            json: "1.50",
            string: "1.50",
            int: 1,
            long: 1,
            double: "1.5",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:1.50",
            written: "1.5",
        },
        Case {
            json: "2.0",
            string: "2.0",
            int: 2,
            long: 2,
            double: "2.0",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:2.0",
            written: "2",
        },
        Case {
            json: "1e3",
            string: "1E+3",
            int: 1000,
            long: 1000,
            double: "1000.0",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:1E+3",
            written: "1E+3",
        },
        Case {
            json: "1E3",
            string: "1E+3",
            int: 1000,
            long: 1000,
            double: "1000.0",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:1E+3",
            written: "1E+3",
        },
        Case {
            json: "1e400",
            string: "1E+400",
            int: 0,
            long: 0,
            double: "Infinity",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:1E+400",
            written: "1E+400",
        },
        Case {
            json: "1.5e-7",
            string: "1.5E-7",
            int: 0,
            long: 0,
            double: "1.5E-7",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:1.5E-7",
            written: "1.5E-7",
        },
        Case {
            json: "0.0000001",
            string: "1E-7",
            int: 0,
            long: 0,
            double: "1.0E-7",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:1E-7",
            written: "1E-7",
        },
        Case {
            json: "0.000001",
            string: "0.000001",
            int: 0,
            long: 0,
            double: "1.0E-6",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:0.000001",
            written: "0.000001",
        },
        Case {
            json: "-0",
            string: "-0.0",
            int: 0,
            long: 0,
            double: "-0.0",
            bool_false: false,
            bool_true: true,
            boxed: "Double:-0.0",
            written: "-0",
        },
        Case {
            json: "-0.0",
            string: "-0.0",
            int: 0,
            long: 0,
            double: "-0.0",
            bool_false: false,
            bool_true: true,
            boxed: "Double:-0.0",
            written: "-0",
        },
        Case {
            json: "0",
            string: "0",
            int: 0,
            long: 0,
            double: "0.0",
            bool_false: false,
            bool_true: true,
            boxed: "Integer:0",
            written: "0",
        },
        Case {
            json: "0.00",
            string: "0.00",
            int: 0,
            long: 0,
            double: "0.0",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:0.00",
            written: "0",
        },
        Case {
            json: "0e5",
            string: "0E+5",
            int: 0,
            long: 0,
            double: "0.0",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:0E+5",
            written: "0E+5",
        },
        Case {
            json: "12345678901.9",
            string: "12345678901.9",
            int: -539222987,
            long: 12345678901,
            double: "1.23456789019E10",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:12345678901.9",
            written: "12345678901.9",
        },
        Case {
            json: "-7.9",
            string: "-7.9",
            int: -7,
            long: -7,
            double: "-7.9",
            bool_false: false,
            bool_true: true,
            boxed: "BigDecimal:-7.9",
            written: "-7.9",
        },
        Case {
            json: "4294967301",
            string: "4294967301",
            int: 5,
            long: 4294967301,
            double: "4.294967301E9",
            bool_false: false,
            bool_true: true,
            boxed: "Long:4294967301",
            written: "4294967301",
        },
        Case {
            json: "true",
            string: "true",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: true,
            bool_true: true,
            boxed: "Boolean:true",
            written: "true",
        },
        Case {
            json: "false",
            string: "false",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: false,
            boxed: "Boolean:false",
            written: "false",
        },
        Case {
            json: "null",
            string: "<d>",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "Null:null",
            written: "null",
        },
        Case {
            json: "\"12\"",
            string: "12",
            int: 12,
            long: 12,
            double: "12.0",
            bool_false: false,
            bool_true: true,
            boxed: "String:12",
            written: "\"12\"",
        },
        Case {
            json: "\" 12\"",
            string: " 12",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "String: 12",
            written: "\" 12\"",
        },
        Case {
            json: "\"12.7\"",
            string: "12.7",
            int: 12,
            long: 12,
            double: "12.7",
            bool_false: false,
            bool_true: true,
            boxed: "String:12.7",
            written: "\"12.7\"",
        },
        Case {
            json: "\"abc\"",
            string: "abc",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "String:abc",
            written: "\"abc\"",
        },
        Case {
            json: "\"0x1F\"",
            string: "0x1F",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "String:0x1F",
            written: "\"0x1F\"",
        },
        Case {
            json: "\"+5\"",
            string: "+5",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "String:+5",
            written: "\"+5\"",
        },
        Case {
            json: "\"012\"",
            string: "012",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "String:012",
            written: "\"012\"",
        },
        Case {
            json: "\"-012\"",
            string: "-012",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "String:-012",
            written: "\"-012\"",
        },
        Case {
            json: "\"1e3\"",
            string: "1e3",
            int: 1000,
            long: 1000,
            double: "1000.0",
            bool_false: false,
            bool_true: true,
            boxed: "String:1e3",
            written: "\"1e3\"",
        },
        Case {
            json: "\"1.5f\"",
            string: "1.5f",
            int: 1,
            long: 1,
            double: "1.5",
            bool_false: false,
            bool_true: true,
            boxed: "String:1.5f",
            written: "\"1.5f\"",
        },
        Case {
            json: "\"-0\"",
            string: "-0",
            int: 0,
            long: 0,
            double: "-0.0",
            bool_false: false,
            bool_true: true,
            boxed: "String:-0",
            written: "\"-0\"",
        },
        Case {
            json: "\"TRUE\"",
            string: "TRUE",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: true,
            bool_true: true,
            boxed: "String:TRUE",
            written: "\"TRUE\"",
        },
        Case {
            json: "\"False\"",
            string: "False",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: false,
            boxed: "String:False",
            written: "\"False\"",
        },
        Case {
            json: "\"yes\"",
            string: "yes",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "String:yes",
            written: "\"yes\"",
        },
        Case {
            json: "\"\"",
            string: "",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "String:",
            written: "\"\"",
        },
        Case {
            json: "\"9999999999\"",
            string: "9999999999",
            int: 1410065407,
            long: 9999999999,
            double: "9.999999999E9",
            bool_false: false,
            bool_true: true,
            boxed: "String:9999999999",
            written: "\"9999999999\"",
        },
        Case {
            json: "{\"x\":1}",
            string: "{\"x\":1}",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "JSONObject:{\"x\":1}",
            written: "{\"x\":1}",
        },
        Case {
            json: "[1,2]",
            string: "[1,2]",
            int: -99,
            long: -99,
            double: "NaN",
            bool_false: false,
            bool_true: true,
            boxed: "JSONArray:[1,2]",
            written: "[1,2]",
        },
    ];

    fn boxed(v: &Value) -> String {
        match v {
            Value::Null => "Null:null".into(),
            Value::Bool(b) => format!("Boolean:{b}"),
            Value::String(s) => format!("String:{s}"),
            Value::Object(_) => format!("JSONObject:{}", org_json_string(v)),
            Value::Array(_) => format!("JSONArray:{}", org_json_string(v)),
            Value::Number(n) => {
                let j = JNum::of(n);
                let t = match j {
                    JNum::Integer(_) => "Integer",
                    JNum::Long(_) => "Long",
                    JNum::BigInteger(_) => "BigInteger",
                    JNum::BigDecimal { .. } => "BigDecimal",
                    JNum::Double(_) => "Double",
                };
                format!("{t}:{}", j.to_java_string())
            }
        }
    }

    #[test]
    fn opt_meanings_match_org_json_20240303() {
        for c in CASES {
            let o = obj(&format!("{{\"k\":{}}}", c.json));
            let what = c.json;
            assert_eq!(o.opt_string_or("k", "<d>"), c.string, "optString {what}");
            assert_eq!(o.opt_int_or("k", -99), c.int, "optInt {what}");
            assert_eq!(o.opt_long_or("k", -99), c.long, "optLong {what}");
            assert_eq!(java_double_string(o.opt_double("k")), c.double, "optDouble {what}");
            assert_eq!(o.opt_boolean_or("k", false), c.bool_false, "optBoolean(false) {what}");
            assert_eq!(o.opt_boolean_or("k", true), c.bool_true, "optBoolean(true) {what}");
            assert_eq!(boxed(o.opt("k").unwrap()), c.boxed, "opt {what}");
            assert_eq!(
                org_json_string(&Value::Object(o.clone())),
                format!("{{\"k\":{}}}", c.written),
                "toString {what}"
            );
            assert!(!o.is_null("k") || c.json == "null");
        }
    }

    #[test]
    fn missing_keys_and_arrays() {
        let m = JsonObject::new();
        assert_eq!(m.opt_string("k"), "");
        assert_eq!(m.opt_int("k"), 0);
        assert!(!m.opt_boolean("k"));
        assert!(m.opt_double("k").is_nan());
        assert!(m.is_null("k") && !m.has("k"));
        // JSONArray("[\"7\", 8, null, {\"a\":1}]"): optInt(0)=7, optString(1)=8, optString(2)="", optInt(9,-1)=-1,
        // optJSONObject(3)={"a":1}, optJSONObject(0)=null, optString(9)="".
        let a: Vec<Value> = serde_json::from_str("[\"7\", 8, null, {\"a\":1}]").unwrap();
        assert_eq!(a.opt_int(0), 7);
        assert_eq!(a.opt_string(1), "8");
        assert_eq!(a.opt_string(2), "");
        assert_eq!(a.opt_int_or(9, -1), -1);
        assert_eq!(
            a.opt_object(3).map(|o| org_json_string(&Value::Object(o.clone()))),
            Some("{\"a\":1}".into())
        );
        assert!(a.opt_object(0).is_none());
        assert_eq!(a.opt_string(9), "");
        // Type checks don't coerce.
        let o = obj(r#"{"n":"5","b":"true","s":5}"#);
        assert_eq!(o.opt_number("n"), None);
        assert_eq!(o.opt_bool("b"), None);
        assert_eq!(o.opt_str("s"), None);
        assert_eq!(o.opt_int("n"), 5);
    }

    #[test]
    fn strings_are_escaped_as_org_json_does() {
        // org.json 20240303: {"s":"a</b>\u0001\u0085\u00a0\u2028\u20ac\u2100/\"\\\t\u007f"} is written as below.
        let v = serde_json::json!({"s": "a</b>\u{1}\u{85}\u{a0}\u{2028}\u{20ac}\u{2100}/\"\\\t\u{7f}"});
        assert_eq!(
            org_json_string(&v),
            "{\"s\":\"a<\\/b>\\u0001\\u0085\u{a0}\\u2028\\u20ac\u{2100}/\\\"\\\\\\t\u{7f}\"}"
        );
    }

    #[test]
    fn canonical_text_ignores_key_order() {
        let a: Value = serde_json::from_str(r#"{"b":1,"a":{"y":2,"x":[1,"</"]}}"#).unwrap();
        let b: Value = serde_json::from_str(r#"{"a":{"x":[1,"</"],"y":2},"b":1}"#).unwrap();
        assert_eq!(canonical(&a), canonical(&b));
        assert_eq!(canonical(&a), r#"{"a":{"x":[1,"<\/"],"y":2},"b":1}"#);
        assert_eq!(cmp_canonical(&a, &b), Ordering::Equal);
    }

    #[test]
    fn utf16_lengths() {
        assert_eq!(utf16_len("abc"), 3);
        assert_eq!(utf16_len("é"), 1);
        assert_eq!(utf16_len("😀"), 2);
    }
}
