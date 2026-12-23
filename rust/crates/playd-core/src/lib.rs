//! Playd's logic without I/O (WP16): the model, the parsers of every source, derive, achievements, story, goals, prefs,
//! art and IGDB matching, the report's HTML and HTTP receiver rules. Ported from `android/core` in R2 to R4.
//!
//! No file, network, database or clock access here: that is `playd-db` and `playd-host`.
//!
//! Module names follow the Kotlin packages (`core/derive/` is [`derive`]). The foundations every port builds on (R2a):
//! - [`model`]: `Model.kt` ([`model::Observation`], [`model::Kind`], [`model::GameKey`]).
//! - [`json`]: `org.json`'s `opt*` meanings, number types and text over `serde_json` values.
//! - [`zone`]: `LocalZone.kt` and the `java.time` calls ([`zone::Zone`], [`zone::Instant`], [`zone::LocalDate`]).
//! - [`text`]: Kotlin's string meanings (order, trim, case, character classes), name folding, and Java-regex-like patterns.

pub mod ach;
pub mod derive;
pub mod http;
pub mod json;
pub mod model;
pub mod sources;
pub mod text;
pub mod zone;

// R2d: goals, prefs, art, IGDB and setup.
pub mod art;
pub mod goals;
pub mod igdb;
pub mod kt;
pub mod prefs;
pub mod report;
pub mod setup;

// R4: receiver protocol and authentication.
pub mod receiver;
pub mod refresh;
pub mod restore;

// R5a: the host foundation's pure rules.
pub mod inbox;
