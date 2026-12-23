//! WP17 S1: pairing the 3DS uploader by a short code. The 3DS cannot read a QR code and typing 64 hex digits on it is
//! impractical, so the user asks for a code where the phone is paired (Settings "This server" on the home server, the
//! status screen on the SHIELD) and types it, with the address shown beside it, on the 3DS. `POST /v1/pair-3ds`
//! exchanges the code for [`TOKEN`], which the receiver accepts only for `import:3ds` daily batches (4.4).
//!
//! A code is [`LENGTH`] characters from [`ALPHABET`] (no 0/O/1/I/L), shown as two groups of four, valid [`VALID`]
//! seconds, used once; a new one replaces the old. Only a hash is kept (in the secrets store, [`CODE_KEY`]), with its
//! expiry and the wrong tries so far: after [`MAX_TRIES`] the code is void. Every try while a code exists also counts
//! towards [`MAX_PER_MINUTE`] ([`LIMIT_KEY`], across codes), so the code cannot be guessed by replacing it often
//! either. Input ignores case, spaces and dashes. The caller holds [`LOCK`] around [`issue`] and [`redeem`].
//! Never log a code or the token.

use std::sync::Mutex;

use sha2::{Digest, Sha256};

use super::SetupStore;
use super::sign_in_code::{ALPHABET, normalise};
use crate::json::{JsonObject, OrgJson, Value, org_json_string};
use crate::kt::MINUTE;
use crate::zone::Instant;

/// The 3DS's token: 32 random bytes as hex, made with the first code.
pub const TOKEN: &str = "3ds.token";
pub const CODE_KEY: &str = "3ds.pair.code";
pub const LIMIT_KEY: &str = "3ds.pair.limit";
pub const PATH: &str = "/v1/pair-3ds";
pub const MAX_BODY: usize = 1024;
pub const LENGTH: usize = 8;
pub const MAX_TRIES: i32 = 5;
pub const MAX_PER_MINUTE: i32 = 10;
/// Seconds.
pub const VALID: i64 = 10 * MINUTE;

/// Issuing and redeeming never interleave, on either host (the SHIELD's status screen and receiver share a process).
pub static LOCK: Mutex<()> = Mutex::new(());

/// What a try at the code gave.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Redeemed {
    /// The code was right: the 3DS's token.
    Token(String),
    /// Wrong, expired, used up or never made: the same answer for each.
    Refused,
    /// Over [`MAX_PER_MINUTE`] tries in the last minute.
    Limited,
}

fn epoch_milli(i: Instant) -> i64 {
    i.second * 1000 + i64::from(i.nano / 1_000_000)
}

fn object(store: &dyn SetupStore, key: &str) -> Option<JsonObject> {
    store
        .get(key)
        .and_then(|t| serde_json::from_str::<Value>(&t).ok())
        .and_then(|v| v.as_object().cloned())
}

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// A token of the right shape: 64 lower-case hex characters.
pub fn is_token(t: &str) -> bool {
    t.len() == 64 && t.bytes().all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

/// Makes [`TOKEN`] unless a valid one exists; true when it made one.
pub fn ensure_token(store: &mut dyn SetupStore, random: &mut dyn FnMut(&mut [u8])) -> bool {
    if store.get(TOKEN).is_some_and(|t| is_token(&t)) {
        return false;
    }
    let mut b = [0u8; 32];
    random(&mut b);
    store.put(TOKEN, &hex(&b));
    true
}

/// A uniform index below `n` (at most 256) from random bytes, rejecting the bytes that would bias it.
fn pick(random: &mut dyn FnMut(&mut [u8]), n: usize) -> usize {
    let limit = 256 - 256 % n;
    loop {
        let mut b = [0u8; 1];
        random(&mut b);
        if usize::from(b[0]) < limit {
            return usize::from(b[0]) % n;
        }
    }
}

/// Makes a new code, replacing any other, and the token if there is none yet. Returns the code as shown (`ABCD-EFGH`).
pub fn issue(store: &mut dyn SetupStore, now: Instant, random: &mut dyn FnMut(&mut [u8])) -> String {
    ensure_token(store, random);
    let alphabet = ALPHABET.as_bytes();
    let code: String = (0..LENGTH)
        .map(|_| char::from(alphabet[pick(random, alphabet.len())]))
        .collect();
    let mut o = JsonObject::new();
    o.insert("hash".into(), hash(&code).into());
    o.insert("expires".into(), (epoch_milli(now) + VALID * 1000).into());
    o.insert("tries".into(), 0.into());
    store.put(CODE_KEY, &org_json_string(&Value::Object(o)));
    format!("{}-{}", &code[..4], &code[4..])
}

/// `MessageDigest.isEqual`: compares every byte whatever the first difference.
fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0_u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// Counts one try in the current minute; false when the minute's tries are used up (nothing is written then).
fn count_try(store: &mut dyn SetupStore, now: Instant) -> bool {
    let now = epoch_milli(now);
    let o = object(store, LIMIT_KEY).unwrap_or_default();
    let start = o.opt_long_or("start", 0);
    let (start, count) = if now >= start && now - start < MINUTE * 1000 {
        (start, o.opt_int_or("count", 0))
    } else {
        (now, 0)
    };
    if count >= MAX_PER_MINUTE {
        return false;
    }
    let mut o = JsonObject::new();
    o.insert("start".into(), start.into());
    o.insert("count".into(), (count + 1).into());
    store.put(LIMIT_KEY, &org_json_string(&Value::Object(o)));
    true
}

/// One try at the code. With no code made nothing is counted or written.
pub fn redeem(store: &mut dyn SetupStore, input: &str, now: Instant) -> Redeemed {
    let Some(mut o) = object(store, CODE_KEY) else {
        return Redeemed::Refused;
    };
    if !count_try(store, now) {
        return Redeemed::Limited;
    }
    if epoch_milli(now) >= o.opt_long_or("expires", 0) {
        store.remove(CODE_KEY);
        return Redeemed::Refused;
    }
    let given = normalise(input);
    let ok = given.chars().count() == LENGTH && same(hash(&given).as_bytes(), o.opt_string("hash").as_bytes());
    if !ok {
        let tries = o.opt_int_or("tries", 0) + 1;
        if tries >= MAX_TRIES {
            store.remove(CODE_KEY);
        } else {
            o.insert("tries".into(), tries.into());
            store.put(CODE_KEY, &org_json_string(&Value::Object(o)));
        }
        return Redeemed::Refused;
    }
    store.remove(CODE_KEY);
    match store.get(TOKEN).filter(|t| is_token(t)) {
        Some(t) => Redeemed::Token(t),
        None => Redeemed::Refused,
    }
}

/// SHA-256 of `playd 3ds pair\n<code>`, lower-case hex.
fn hash(code: &str) -> String {
    hex(&Sha256::digest(format!("playd 3ds pair\n{code}").as_bytes()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    #[derive(Default)]
    struct Map(HashMap<String, String>);
    impl SetupStore for Map {
        fn get(&self, key: &str) -> Option<String> {
            self.0.get(key).cloned()
        }
        fn put(&mut self, key: &str, value: &str) {
            self.0.insert(key.into(), value.into());
        }
        fn remove(&mut self, key: &str) {
            self.0.remove(key);
        }
    }

    fn at(s: i64) -> Instant {
        Instant {
            second: 1_800_000_000 + s,
            nano: 0,
        }
    }

    /// A counter as the random source: every byte differs, so codes and tokens vary.
    fn counter() -> impl FnMut(&mut [u8]) {
        let mut n = 0u8;
        move |b: &mut [u8]| {
            for x in b {
                *x = n;
                n = n.wrapping_add(7);
            }
        }
    }

    #[test]
    fn a_code_works_once_ignoring_case_and_dashes() {
        let mut s = Map::default();
        let mut r = counter();
        let code = issue(&mut s, at(0), &mut r);
        assert_eq!(code.len(), 9);
        assert_eq!(&code[4..5], "-");
        assert!(code.chars().filter(|c| *c != '-').all(|c| ALPHABET.contains(c)));
        for bad in ['0', 'O', '1', 'I', 'L'] {
            assert!(!ALPHABET.contains(bad));
        }
        let token = s.get(TOKEN).unwrap();
        assert!(is_token(&token));
        assert!(
            !s.0.values().any(|v| v.contains(&code.replace('-', ""))),
            "only a hash is kept"
        );
        let typed = format!(" {} ", code.to_lowercase().replace('-', " "));
        assert_eq!(redeem(&mut s, &typed, at(30)), Redeemed::Token(token));
        assert_eq!(redeem(&mut s, &code, at(31)), Redeemed::Refused, "used");
    }

    #[test]
    fn a_code_expires_after_ten_minutes() {
        let mut s = Map::default();
        let code = issue(&mut s, at(0), &mut counter());
        assert_eq!(redeem(&mut s, &code, at(VALID)), Redeemed::Refused);
        assert!(s.get(CODE_KEY).is_none());
        let code = issue(&mut s, at(1000), &mut counter());
        assert!(matches!(
            redeem(&mut s, &code, at(1000 + VALID - 1)),
            Redeemed::Token(_)
        ));
    }

    #[test]
    fn a_new_code_replaces_the_old_and_keeps_the_token() {
        let mut s = Map::default();
        let mut r = counter();
        let first = issue(&mut s, at(0), &mut r);
        let token = s.get(TOKEN).unwrap();
        let second = issue(&mut s, at(1), &mut r);
        assert_ne!(first, second);
        assert_eq!(s.get(TOKEN).unwrap(), token);
        assert_eq!(redeem(&mut s, &first, at(2)), Redeemed::Refused);
        assert_eq!(redeem(&mut s, &second, at(3)), Redeemed::Token(token));
    }

    #[test]
    fn five_wrong_tries_void_the_code() {
        let mut s = Map::default();
        let code = issue(&mut s, at(0), &mut counter());
        let wrong = if code.starts_with('A') {
            "BBBB-BBBB"
        } else {
            "AAAA-AAAA"
        };
        for i in 0..MAX_TRIES - 1 {
            assert_eq!(redeem(&mut s, wrong, at(i64::from(i))), Redeemed::Refused);
        }
        assert!(s.get(CODE_KEY).is_some());
        assert_eq!(redeem(&mut s, "", at(10)), Redeemed::Refused);
        assert!(s.get(CODE_KEY).is_none());
        assert_eq!(redeem(&mut s, &code, at(11)), Redeemed::Refused);
    }

    #[test]
    fn at_most_ten_tries_a_minute_across_codes() {
        let mut s = Map::default();
        let mut r = counter();
        let mut code = String::new();
        for i in 0..MAX_PER_MINUTE {
            if i % 4 == 0 {
                code = issue(&mut s, at(0), &mut r);
            }
            assert_eq!(redeem(&mut s, "WRONG", at(1)), Redeemed::Refused);
        }
        assert_eq!(redeem(&mut s, &code, at(59)), Redeemed::Limited);
        assert!(matches!(redeem(&mut s, &code, at(61)), Redeemed::Token(_)));
    }

    #[test]
    fn no_code_counts_nothing() {
        let mut s = Map::default();
        for _ in 0..20 {
            assert_eq!(redeem(&mut s, "ABCD-EFGH", at(0)), Redeemed::Refused);
        }
        assert!(s.0.is_empty());
    }

    #[test]
    fn a_pushed_token_is_kept_and_a_bad_one_replaced() {
        let mut s = Map::default();
        s.put(TOKEN, &"a".repeat(64));
        issue(&mut s, at(0), &mut counter());
        assert_eq!(s.get(TOKEN).unwrap(), "a".repeat(64));
        s.put(TOKEN, "short");
        assert!(ensure_token(&mut s, &mut counter()));
        assert!(is_token(&s.get(TOKEN).unwrap()));
    }
}
