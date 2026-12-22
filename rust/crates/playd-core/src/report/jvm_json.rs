//! JSON text as `org.json` writes it on the JVM, key order included, for JSON the pages embed (`data-` attributes and
//! `<script>` data). `JSONObject` keeps its keys in a `java.util.HashMap` there, so `toString()` lists them in the map's
//! iteration order: by bucket (the spread `String.hashCode` masked to the table size), and in a bucket by insertion.
//! [`Obj`] records insertion order and writes that order; arrays keep theirs. Android's `org.json` uses insertion order
//! instead, so the SHIELD's pages already differ from the server's here; the corpus is the server's.
//!
//! A bucket of 8 or more keys in a table of 64 or more becomes a tree in Java, ordered differently; no page object comes
//! near that (they have a handful of keys).

use serde_json::Value;

use crate::json::org_json_string;

/// A JSON value as `org.json` holds it.
#[derive(Clone, Debug, PartialEq)]
pub enum J {
    /// A string, number, boolean or null (written as `org.json` writes it).
    V(Value),
    O(Obj),
    A(Vec<J>),
}

impl From<Value> for J {
    fn from(v: Value) -> J {
        J::V(v)
    }
}

impl From<Obj> for J {
    fn from(o: Obj) -> J {
        J::O(o)
    }
}

impl From<Vec<J>> for J {
    fn from(a: Vec<J>) -> J {
        J::A(a)
    }
}

impl From<&str> for J {
    fn from(s: &str) -> J {
        J::V(Value::String(s.into()))
    }
}

impl From<String> for J {
    fn from(s: String) -> J {
        J::V(Value::String(s))
    }
}

impl From<i32> for J {
    fn from(n: i32) -> J {
        J::V(Value::from(n))
    }
}

impl From<i64> for J {
    fn from(n: i64) -> J {
        J::V(Value::from(n))
    }
}

impl From<bool> for J {
    fn from(b: bool) -> J {
        J::V(Value::Bool(b))
    }
}

/// A `JSONObject`: keys in insertion order, written in the JVM `HashMap`'s order.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Obj(Vec<(String, J)>);

impl Obj {
    pub fn new() -> Obj {
        Obj(Vec::new())
    }

    /// `put(key, value)`: a new key goes last; an existing one keeps its place (as in a `HashMap`).
    pub fn put(&mut self, k: &str, v: impl Into<J>) -> &mut Obj {
        let v = v.into();
        match self.0.iter_mut().find(|(key, _)| key == k) {
            Some(e) => e.1 = v,
            None => self.0.push((k.to_string(), v)),
        }
        self
    }

    /// `put(key, value)` with a value that may be null: `JSONObject.put(key, null)` removes the key.
    pub fn put_opt(&mut self, k: &str, v: Option<impl Into<J>>) -> &mut Obj {
        match v {
            Some(v) => {
                self.put(k, v);
            }
            None => self.0.retain(|(key, _)| key != k),
        }
        self
    }

    pub fn len(&self) -> usize {
        self.0.len()
    }

    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }

    /// The keys in the order `toString()` writes them.
    pub fn jvm_order(&self) -> Vec<&(String, J)> {
        let cap = table_size(self.0.len());
        let mut v: Vec<(usize, u32, &(String, J))> = self
            .0
            .iter()
            .enumerate()
            .map(|(i, e)| (i, bucket(&e.0, cap), e))
            .collect();
        v.sort_by_key(|(i, b, _)| (*b, *i));
        v.into_iter().map(|(_, _, e)| e).collect()
    }
}

/// `String.hashCode` over UTF-16 units.
pub fn string_hash(s: &str) -> i32 {
    s.encode_utf16()
        .fold(0i32, |h, c| h.wrapping_mul(31).wrapping_add(i32::from(c)))
}

fn bucket(s: &str, cap: u32) -> u32 {
    let h = string_hash(s) as u32;
    (h ^ (h >> 16)) & (cap - 1)
}

/// The table size of a `new HashMap()` after `n` puts: 16, doubled whenever the size passes three quarters of it.
fn table_size(n: usize) -> u32 {
    let mut cap = 16u32;
    while n > (cap as usize) * 3 / 4 {
        cap *= 2;
    }
    cap
}

/// `toString()`.
pub fn write(j: &J) -> String {
    let mut s = String::new();
    write_to(&mut s, j);
    s
}

fn write_to(s: &mut String, j: &J) {
    match j {
        J::V(v) => s.push_str(&org_json_string(v)),
        J::A(a) => {
            s.push('[');
            for (i, x) in a.iter().enumerate() {
                if i > 0 {
                    s.push(',');
                }
                write_to(s, x);
            }
            s.push(']');
        }
        J::O(o) => {
            s.push('{');
            for (i, (k, v)) in o.jvm_order().into_iter().enumerate() {
                if i > 0 {
                    s.push(',');
                }
                s.push_str(&org_json_string(&Value::String(k.clone())));
                s.push(':');
                write_to(s, v);
            }
            s.push('}');
        }
    }
}

impl std::fmt::Display for Obj {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&write(&J::O(self.clone())))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hash_codes_are_javas() {
        assert_eq!(string_hash(""), 0);
        assert_eq!(string_hash("a"), 97);
        assert_eq!(string_hash("title"), 110_371_416);
        assert_eq!(string_hash("Aa"), string_hash("BB"));
    }

    #[test]
    fn keys_come_out_in_hashmap_order() {
        // org.json 20240303 on JDK 27 prints this object as {"add":true,"igdbId":7,"coverId":"c","year":2020,"title":"x"}.
        let mut o = Obj::new();
        o.put("title", "x")
            .put("add", true)
            .put("igdbId", 7)
            .put("coverId", "c")
            .put("year", 2020);
        assert_eq!(
            o.to_string(),
            r#"{"add":true,"igdbId":7,"coverId":"c","year":2020,"title":"x"}"#
        );
        assert_eq!(o.put_opt("year", None::<i32>).len(), 4);
    }
}
