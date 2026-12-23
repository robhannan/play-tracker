//! Backup validation and the JVM's legacy hash for rows without a key.
use crate::model::{InvalidObservation, Observation, RESTORE_SOURCES, is_import_source};
use crate::report::jvm_json::{self, J, Obj};
use serde_json::Value;

pub fn parse(text: &str) -> Result<Vec<Observation>, InvalidObservation> {
    let raw: Vec<Value> = serde_json::from_str(text).map_err(|_| bad())?;
    let mut rows = Observation::parse_rows(&raw, false)?;
    for (i, o) in rows.iter().enumerate() {
        if !RESTORE_SOURCES.contains(&o.source.as_str()) && !is_import_source(&o.source) {
            return Err(InvalidObservation(format!("observation {i}: source is not recognised")));
        }
    }
    if rows.iter().any(|o| o.dedupe_key.is_none()) {
        // serde_json sorts keys. Recover insertion order for ties within each Java HashMap bucket.
        let mut keys = object_keys(text);
        for (o, v) in rows.iter_mut().zip(&raw) {
            let map = v.as_object().ok_or_else(bad)?;
            for _ in 0..map.len() {
                let key = keys.next().ok_or_else(bad)?;
                let value = map.get(&key).ok_or_else(bad)?;
                if key == "payload" && o.dedupe_key.is_none() {
                    let payload = jvm_json::write(&ordered(value, &mut keys)?);
                    let fields = [
                        o.source.as_str(),
                        o.kind.wire(),
                        &o.observed_at,
                        o.source_game_id.as_deref().unwrap_or_default(),
                        o.title.as_deref().unwrap_or_default(),
                        o.platform.as_deref().unwrap_or_default(),
                        &payload,
                    ];
                    o.dedupe_key = Some(format!("restore:{}", crate::receiver::sha256_hex(fields.join("\x1f"))));
                } else {
                    skip_keys(value, &mut keys)?;
                }
            }
        }
        if keys.next().is_some() {
            return Err(bad());
        }
    }
    Ok(rows)
}

fn bad() -> InvalidObservation {
    InvalidObservation("body is not a JSON array".into())
}

// Walk strings in already validated JSON. Only object keys have a following colon.
fn object_keys(mut text: &str) -> impl Iterator<Item = String> + '_ {
    std::iter::from_fn(move || {
        loop {
            text = &text[text.find('"')?..];
            let mut stream = serde_json::Deserializer::from_str(text).into_iter::<String>();
            let name = stream.next()?.ok()?;
            text = text[stream.byte_offset()..].trim_start();
            if text.starts_with(':') {
                return Some(name);
            }
        }
    })
}

// Unknown fields are permitted. Advance past them without rebuilding their objects.
fn skip_keys(value: &Value, keys: &mut impl Iterator<Item = String>) -> Result<(), InvalidObservation> {
    match value {
        Value::Object(map) => {
            for _ in 0..map.len() {
                let key = keys.next().ok_or_else(bad)?;
                skip_keys(map.get(&key).ok_or_else(bad)?, keys)?;
            }
        }
        Value::Array(a) => {
            for v in a {
                skip_keys(v, keys)?
            }
        }
        _ => (),
    }
    Ok(())
}

fn ordered(v: &Value, keys: &mut impl Iterator<Item = String>) -> Result<J, InvalidObservation> {
    Ok(match v {
        Value::Object(map) => {
            let mut obj = Obj::new();
            for _ in 0..map.len() {
                let key = keys.next().ok_or_else(bad)?;
                obj.put(&key, ordered(map.get(&key).ok_or_else(bad)?, keys)?);
            }
            J::O(obj)
        }
        Value::Array(a) => J::A(a.iter().map(|v| ordered(v, keys)).collect::<Result<_, _>>()?),
        _ => J::V(v.clone()),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_key_uses_jvm_bucket_order_and_ignores_backup_id() {
        // q and a are in the same bucket, so the order on the wire breaks the tie.
        let body = r#"[{"id":999,"source":"manual","kind":"art","observed_at":"2026-12-18T21:00:00Z",
            "payload":{"q":1.0,"a":2},"dedupe_key":null}]"#;
        let key = parse(body).unwrap().remove(0).dedupe_key;
        assert_eq!(
            key.as_deref(),
            Some("restore:0735361bc2439cdaf5e2097219293051a99430a05100429d15f006e6c4f3879f")
        );
        assert_eq!(parse(&body.replace("999", "1")).unwrap()[0].dedupe_key, key);
    }

    #[test]
    fn validate_all_fields_before_checking_stored_sources() {
        let body = r#"[{"source":"other","kind":"total","observed_at":"2026-12-18T21:00:00Z","payload":{}},1]"#;
        assert_eq!(parse(body).unwrap_err().0, "observation 1: not an object");
        assert_eq!(
            parse(&body.replace(",1]", "]")).unwrap_err().0,
            "observation 0: source is not recognised"
        );
    }
}
