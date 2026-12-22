//! `setup/SignInCode.kt`: the home server's way into the report without a Mac or adb. `playd setup-code` makes a
//! one-time code; the sign-in page takes it and sets the same cookie as the token link. The first code ever used also
//! shows the receiver token once.
//!
//! A code is [`LENGTH`] characters from [`ALPHABET`], shown as two groups of four. Only a hash is kept (in the secrets
//! store), with its expiry and the wrong tries so far: after [`MAX_TRIES`] the code is gone. Input ignores case, spaces
//! and dashes. Kotlin's `@Synchronized`: the caller holds one lock around [`issue`] and [`redeem`].

use sha2::{Digest, Sha256};

use super::SetupStore;
use crate::json::{JsonObject, OrgJson, Value, org_json_string};
use crate::kt::MINUTE;
use crate::text::uppercase;
use crate::zone::Instant;

pub const KEY: &str = "signin.code";
/// Set the first time a code is used: from then on a code signs a browser in without showing the token again.
pub const OWNER: &str = "signin.owner";
pub const LENGTH: usize = 8;
pub const MAX_TRIES: i32 = 5;
/// Seconds.
pub const VALID: i64 = 15 * MINUTE;
pub const ALPHABET: &str = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

/// `SignInCode.Result`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Redeemed {
    /// The code was right; `first` when this is the first sign-in ever (show the token once).
    Ok { first: bool },
    /// Wrong, expired, used up or never made: the page says the same for each.
    Refused,
}

fn epoch_milli(i: Instant) -> i64 {
    i.second * 1000 + i64::from(i.nano / 1_000_000)
}

/// `issue`: makes a new code, replacing any other, and returns it as shown (`ABCD-EFGH`). `random(n)` is a uniform
/// number below `n` (`SecureRandom.nextInt`).
pub fn issue(store: &mut dyn SetupStore, now: Instant, random: &mut dyn FnMut(u32) -> u32) -> String {
    let alphabet: Vec<char> = ALPHABET.chars().collect();
    let code: String = (0..LENGTH)
        .map(|_| alphabet[random(alphabet.len() as u32) as usize % alphabet.len()])
        .collect();
    let mut o = JsonObject::new();
    o.insert("hash".into(), hash(&code).into());
    o.insert("expires".into(), (epoch_milli(now) + VALID * 1000).into());
    o.insert("tries".into(), 0.into());
    store.put(KEY, &org_json_string(&Value::Object(o)));
    format!("{}-{}", &code[..4], &code[4..])
}

/// `normalise`: letters upper-cased, everything but `A`-`Z` and `0`-`9` dropped.
pub fn normalise(input: &str) -> String {
    uppercase(input)
        .chars()
        .filter(|c| c.is_ascii_uppercase() || c.is_ascii_digit())
        .collect()
}

/// `MessageDigest.isEqual`: compares every byte whatever the first difference.
fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0_u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// `redeem`.
pub fn redeem(store: &mut dyn SetupStore, input: &str, now: Instant) -> Redeemed {
    let Some(mut o) = store
        .get(KEY)
        .and_then(|t| serde_json::from_str::<Value>(&t).ok())
        .and_then(|v| v.as_object().cloned())
    else {
        return Redeemed::Refused;
    };
    if epoch_milli(now) >= o.opt_long_or("expires", 0) {
        store.remove(KEY);
        return Redeemed::Refused;
    }
    let given = normalise(input);
    let ok = given.chars().count() == LENGTH && same(hash(&given).as_bytes(), o.opt_string("hash").as_bytes());
    if !ok {
        let tries = o.opt_int_or("tries", 0) + 1;
        if tries >= MAX_TRIES {
            store.remove(KEY);
        } else {
            o.insert("tries".into(), tries.into());
            store.put(KEY, &org_json_string(&Value::Object(o)));
        }
        return Redeemed::Refused;
    }
    store.remove(KEY);
    let first = store.get(OWNER).is_none();
    if first {
        store.put(OWNER, &now.to_string());
    }
    Redeemed::Ok { first }
}

/// SHA-256 of `playd sign-in\n<code>`, lower-case hex.
fn hash(code: &str) -> String {
    let d = Sha256::digest(format!("playd sign-in\n{code}").as_bytes());
    d.iter().map(|b| format!("{b:02x}")).collect()
}
