//! `core/sources/`: the pure parsing and diffing of each remote source (WP16 R2b). Each module is named after its Kotlin file:
//! [`steam`] (`SteamParse`), [`psn`] (`PsnParse`, with `PsnAuth` and `PsnSchedule`), [`psn_token`] (`PsnTokenCall`), [`xbox`]
//! (`XboxParse`, `XboxEdition`), [`nintendo`] (`NintendoParse`), [`ea`] (`EaSource` and `EaSignIn`, whose parsing lives in the
//! collect run, so the run is here behind [`crate::http::Http`]) and [`fake`] (`FakeSource`).
//!
//! The other sources' `collect` (requests, spacing, budgets, logging, the art and achievement sinks) is R5's, in
//! `playd-host`; it calls these functions.

pub mod art_hint;
pub mod ea;
pub mod fake;
pub mod nintendo;
pub mod psn;
pub mod psn_token;
pub mod steam;
pub mod xbox;

use std::fmt;

use crate::json::{JsonObject, Value};
use crate::model::Observation;
use crate::text::is_digit;

/// A response a parser does not understand: Kotlin's `IllegalArgumentException` from a `parse*` function (the source turns
/// it into a [`crate::model::SourceException`] naming what it fetched).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BadResponse(pub String);

impl fmt::Display for BadResponse {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for BadResponse {}

pub(crate) fn bad(msg: &str) -> BadResponse {
    BadResponse(msg.to_string())
}

/// `Secrets` (`Model.kt`): the store a source reads its keys from. The SHIELD's is Keystore-backed, the server's AES-GCM files.
pub trait Secrets {
    fn get(&self, key: &str) -> Option<String>;
    fn put(&mut self, key: &str, value: &str);
}

/// What a diff returns: the observations and the new source state.
pub type Diff = (Vec<Observation>, JsonObject);

/// `JSONObject(body)`: the text must be a JSON object.
pub(crate) fn parse_object(body: &str) -> Option<JsonObject> {
    match serde_json::from_str::<Value>(body) {
        Ok(Value::Object(o)) => Some(o),
        _ => None,
    }
}

/// Kotlin's `s.all { it.isDigit() }` over UTF-16 units: a character outside the BMP is two surrogates, never a digit.
pub(crate) fn all_digits(s: &str) -> bool {
    s.chars().all(|c| c.len_utf16() == 1 && is_digit(c))
}

/// `ifEmpty { null }`.
pub(crate) fn non_empty(s: String) -> Option<String> {
    (!s.is_empty()).then_some(s)
}

/// A JSON value from an optional string (`?: JSONObject.NULL`).
pub(crate) fn str_or_null(s: Option<&str>) -> Value {
    s.map_or(Value::Null, |s| Value::String(s.to_string()))
}

/// Builds a [`JsonObject`] from pairs, as a chain of `put`s.
pub(crate) fn obj<const N: usize>(pairs: [(&str, Value); N]) -> JsonObject {
    pairs.into_iter().map(|(k, v)| (k.to_string(), v)).collect()
}
