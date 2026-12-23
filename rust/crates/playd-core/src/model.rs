//! `core/Model.kt` (contract 4.3): [`Kind`], [`Observation`] and its wire shape, the receiver's validation, and the
//! shared [`GameKey`] (in Kotlin it lives in `derive/Games.kt`; every package uses it).
//!
//! Lengths are Kotlin's (`String.length`, UTF-16 units), so a title of 512 emoji halves is the same limit on both sides.

use std::fmt;

use crate::json::{JsonObject, OrgJson, Value, org_json_string, utf16_len};
use crate::zone::Instant;

/// What an observation reports (4.2). The wire name is the lower-case constant name.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Kind {
    Total,
    Daily,
    Session,
    ConsoleOn,
    Alias,
    Assign,
    /// A user's artwork choice (`POST /v1/art`); derive never reads it.
    Art,
    /// A manual story-completion decision; derive never reads it.
    Story,
    /// A manual hide or restore decision for the source keys of a game.
    Visibility,
    /// A game's custom goals and progress (`POST /v1/goals`); derive never reads it.
    Goal,
    /// A rating, favourite or bookmark (`POST /v1/prefs`); derive never reads it.
    Pref,
    /// A title added to or removed from Start Playing.
    Want,
    /// A drop or restore in Continue Playing.
    Drop,
    /// Historical play marked in Discover.
    Played,
}

impl Kind {
    /// Every kind, in the Kotlin enum's order (`Kind.entries`).
    pub const ALL: [Kind; 14] = [
        Kind::Total,
        Kind::Daily,
        Kind::Session,
        Kind::ConsoleOn,
        Kind::Alias,
        Kind::Assign,
        Kind::Art,
        Kind::Story,
        Kind::Visibility,
        Kind::Goal,
        Kind::Pref,
        Kind::Want,
        Kind::Drop,
        Kind::Played,
    ];

    /// The name in the database and on the wire.
    pub fn wire(self) -> &'static str {
        match self {
            Kind::Total => "total",
            Kind::Daily => "daily",
            Kind::Session => "session",
            Kind::ConsoleOn => "console_on",
            Kind::Alias => "alias",
            Kind::Assign => "assign",
            Kind::Art => "art",
            Kind::Story => "story",
            Kind::Visibility => "visibility",
            Kind::Goal => "goal",
            Kind::Pref => "pref",
            Kind::Want => "want",
            Kind::Drop => "drop",
            Kind::Played => "played",
        }
    }

    /// `Kind.parse`: the wire name exactly (`"Session"` is not a kind).
    pub fn parse(s: &str) -> Option<Kind> {
        Kind::ALL.into_iter().find(|k| k.wire() == s)
    }
}

impl fmt::Display for Kind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.wire())
    }
}

/// A source's id for a game (Steam appid, PSN titleId, Mac bundle id …). All platforms of one Steam appid share one key.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct GameKey {
    pub source: String,
    pub source_game_id: String,
}

impl GameKey {
    pub fn new(source: impl Into<String>, source_game_id: impl Into<String>) -> GameKey {
        GameKey {
            source: source.into(),
            source_game_id: source_game_id.into(),
        }
    }
}

/// A message safe to show: it names a field or position, never a value.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct InvalidObservation(pub String);

impl fmt::Display for InvalidObservation {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for InvalidObservation {}

fn invalid(m: impl Into<String>) -> InvalidObservation {
    InvalidObservation(m.into())
}

/// A failure in a source whose message is safe to store in `runs.error` and show on screen (no secrets, no URLs).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SourceException(pub String);

impl fmt::Display for SourceException {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for SourceException {}

/// What a source reported (4.2's `observations` row without its id).
#[derive(Clone, Debug, PartialEq)]
pub struct Observation {
    pub source: String,
    pub kind: Kind,
    pub observed_at: String,
    pub source_game_id: Option<String>,
    pub title: Option<String>,
    pub platform: Option<String>,
    pub payload: JsonObject,
    pub dedupe_key: Option<String>,
}

/// Sources the receiver accepts besides `import:<name>`.
pub const RECEIVER_SOURCES: [&str; 3] = ["mac", "tv", "android"];
/// Every source the app stores (4.2); `POST /v1/restore` accepts these and `import:<name>`.
pub const RESTORE_SOURCES: [&str; 10] = [
    "psn", "xbox", "steam", "ea", "nintendo", "mac", "tv", "android", "gpg", "manual",
];
pub const MAX_FIELD: usize = 512;
pub const MAX_KEY: usize = 256;
pub const MAX_PAYLOAD: usize = 8 * 1024;
pub const MAX_BATCH: usize = 5000;

/// `import:<name>` with name `[a-z0-9-]{1,32}`: a one-off import of a personal-data export or screen.
pub fn is_import_source(source: &str) -> bool {
    source.strip_prefix("import:").is_some_and(|n| {
        (1..=32).contains(&n.len())
            && n.bytes()
                .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
    })
}

impl Observation {
    /// The receiver's wire shape (`toJson`): snake_case, kind lower-case, absent optional fields as null.
    pub fn to_json(&self) -> JsonObject {
        let opt = |v: &Option<String>| v.clone().map_or(Value::Null, Value::String);
        let mut o = JsonObject::new();
        o.insert("source".into(), Value::String(self.source.clone()));
        o.insert("kind".into(), Value::String(self.kind.wire().into()));
        o.insert("observed_at".into(), Value::String(self.observed_at.clone()));
        o.insert("source_game_id".into(), opt(&self.source_game_id));
        o.insert("title".into(), opt(&self.title));
        o.insert("platform".into(), opt(&self.platform));
        o.insert("payload".into(), Value::Object(self.payload.clone()));
        o.insert("dedupe_key".into(), opt(&self.dedupe_key));
        o
    }

    /// `Observation.fromJson`: the wire shape, with the field checks every route shares.
    pub fn from_json(o: &JsonObject) -> Result<Observation, InvalidObservation> {
        let source = req(o, "source")?;
        let kind = Kind::parse(&req(o, "kind")?).ok_or_else(|| invalid("kind is not recognised"))?;
        let observed_at = req(o, "observed_at")?;
        if Instant::parse(&observed_at).is_none() {
            return Err(invalid("observed_at must be an ISO-8601 UTC time"));
        }
        let payload = match o.get("payload") {
            Some(Value::Object(p)) => p.clone(),
            _ => return Err(invalid("payload must be an object")),
        };
        if utf16_len(&org_json_string(&Value::Object(payload.clone()))) > MAX_PAYLOAD {
            return Err(invalid("payload is too large"));
        }
        let key = opt_field(o, "dedupe_key")?;
        if let Some(k) = &key
            && (k.is_empty() || utf16_len(k) > MAX_KEY)
        {
            return Err(invalid("dedupe_key has a bad length"));
        }
        Ok(Observation {
            source,
            kind,
            observed_at,
            source_game_id: opt_field(o, "source_game_id")?,
            title: opt_field(o, "title")?,
            platform: opt_field(o, "platform")?,
            payload,
            dedupe_key: key,
        })
    }

    /// `validateForReceiver`: source `mac`, `tv` or `android`, or `import:<name>` with kind `total` or `daily`; a dedupe
    /// key; never the report's list kinds.
    pub fn validate_for_receiver(&self) -> Result<(), InvalidObservation> {
        if matches!(self.kind, Kind::Want | Kind::Drop | Kind::Played) {
            return Err(invalid("use the report to edit game lists"));
        }
        if is_import_source(&self.source) {
            if !matches!(self.kind, Kind::Total | Kind::Daily) {
                return Err(invalid("an import source accepts only kind total or daily"));
            }
        } else if !RECEIVER_SOURCES.contains(&self.source.as_str()) {
            return Err(invalid("source must be mac, tv, android or import:<name>"));
        }
        if self.dedupe_key.as_deref().is_none_or(str::is_empty) {
            return Err(invalid("dedupe_key is required"));
        }
        Ok(())
    }

    /// `parseArray`: a JSON array body; the error names the position of the first bad element.
    pub fn parse_array(text: &str, for_receiver: bool) -> Result<Vec<Observation>, InvalidObservation> {
        let arr = match serde_json::from_str::<Value>(text) {
            Ok(Value::Array(a)) => a,
            _ => return Err(invalid("body is not a JSON array")),
        };
        Self::parse_rows(&arr, for_receiver)
    }

    pub(crate) fn parse_rows(arr: &[Value], for_receiver: bool) -> Result<Vec<Observation>, InvalidObservation> {
        if arr.len() > MAX_BATCH {
            return Err(invalid("too many observations"));
        }
        arr.iter()
            .enumerate()
            .map(|(i, v)| {
                let one = || -> Result<Observation, InvalidObservation> {
                    let o = v.as_object().ok_or_else(|| invalid("not an object"))?;
                    let obs = Observation::from_json(o)?;
                    if for_receiver {
                        obs.validate_for_receiver()?;
                    }
                    Ok(obs)
                };
                one().map_err(|e| invalid(format!("observation {i}: {}", e.0)))
            })
            .collect()
    }

    /// `toJsonArray`.
    pub fn to_json_array(list: &[Observation]) -> Value {
        Value::Array(list.iter().map(|o| Value::Object(o.to_json())).collect())
    }
}

fn req(o: &JsonObject, key: &str) -> Result<String, InvalidObservation> {
    match opt_field(o, key)? {
        Some(v) if !v.is_empty() => Ok(v),
        _ => Err(invalid(format!("{key} is required"))),
    }
}

/// A string or JSON null/absent; anything else (a number, an object) is refused rather than coerced.
fn opt_field(o: &JsonObject, key: &str) -> Result<Option<String>, InvalidObservation> {
    if o.is_null(key) {
        return Ok(None);
    }
    let v = o
        .opt_str(key)
        .ok_or_else(|| invalid(format!("{key} must be a string")))?;
    if utf16_len(v) > MAX_FIELD {
        return Err(invalid(format!("{key} is too long")));
    }
    Ok(Some(v.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn obs(source: &str, key: Option<&str>) -> Observation {
        Observation {
            source: source.into(),
            kind: Kind::Session,
            observed_at: "2026-12-15T10:00:00Z".into(),
            source_game_id: Some("com.example.game".into()),
            title: Some("Game".into()),
            platform: Some("mac".into()),
            payload: json!({"start": "2026-12-15T09:00:00Z", "end": null})
                .as_object()
                .unwrap()
                .clone(),
            dedupe_key: key.map(Into::into),
        }
    }

    #[test]
    fn round_trip() {
        let o = obs("mac", Some("k1"));
        let j = o.to_json();
        assert_eq!(j.opt_string("kind"), "session");
        assert_eq!(j.opt_string("dedupe_key"), "k1");
        let text = serde_json::to_string(&j).unwrap();
        let back = Observation::from_json(&serde_json::from_str(&text).unwrap()).unwrap();
        assert_eq!(back, o);
        assert!(back.payload.is_null("end"));
    }

    #[test]
    fn nulls_are_written_and_read_back() {
        let o = Observation {
            source_game_id: None,
            title: None,
            platform: None,
            dedupe_key: None,
            ..obs("mac", None)
        };
        let j = o.to_json();
        assert!(j.has("title") && j.is_null("title"));
        let back = Observation::from_json(&j).unwrap();
        assert_eq!(
            (back.title, back.source_game_id, back.platform, back.dedupe_key),
            (None, None, None, None)
        );
    }

    #[test]
    fn every_kind_round_trips() {
        for k in Kind::ALL {
            assert_eq!(Kind::parse(k.wire()), Some(k));
        }
        assert_eq!(Kind::ConsoleOn.wire(), "console_on");
        assert_eq!(Kind::parse("SESSION"), None);
    }

    #[test]
    fn rejects_bad_fields() {
        let bad = |f: &dyn Fn(&mut JsonObject)| {
            let mut j = obs("mac", Some("k1")).to_json();
            f(&mut j);
            assert!(Observation::from_json(&j).is_err(), "{j:?}");
        };
        bad(&|j| {
            j.remove("source");
        });
        bad(&|j| {
            j.insert("kind".into(), json!("bogus"));
        });
        bad(&|j| {
            j.insert("kind".into(), json!("Session"));
        });
        bad(&|j| {
            j.insert("observed_at".into(), json!("yesterday"));
        });
        bad(&|j| {
            j.remove("observed_at");
        });
        bad(&|j| {
            j.insert("payload".into(), json!("not an object"));
        });
        bad(&|j| {
            j.insert("title".into(), json!(5));
        });
        bad(&|j| {
            j.insert("dedupe_key".into(), json!(""));
        });
        bad(&|j| {
            j.insert("title".into(), json!("x".repeat(600)));
        });
        // The payload limit counts org.json's text: "</" is written "<\/".
        let mut j = obs("mac", Some("k1")).to_json();
        j.insert("payload".into(), json!({"s": "</".repeat(2730)}));
        assert!(Observation::from_json(&j).is_err());
        j.insert("payload".into(), json!({"s": "<<".repeat(2730)}));
        assert!(Observation::from_json(&j).is_ok());
    }

    #[test]
    fn receiver_rules() {
        obs("mac", Some("k1")).validate_for_receiver().unwrap();
        obs("tv", Some("k1")).validate_for_receiver().unwrap();
        assert!(obs("steam", Some("k1")).validate_for_receiver().is_err());
        assert!(obs("mac", None).validate_for_receiver().is_err());
    }

    #[test]
    fn receiver_accepts_import_totals_and_daily_only() {
        let imp = |source: &str, kind: Kind, key: Option<&str>| Observation {
            source: source.into(),
            kind,
            observed_at: "2026-12-15T12:00:00Z".into(),
            source_game_id: Some("title:x".into()),
            title: Some("X".into()),
            platform: Some("switch".into()),
            payload: json!({"minutes": 60, "at_least": true}).as_object().unwrap().clone(),
            dedupe_key: key.map(Into::into),
        };
        imp("import:switch-play-activity", Kind::Total, Some("k"))
            .validate_for_receiver()
            .unwrap();
        imp("import:a", Kind::Total, Some("k")).validate_for_receiver().unwrap();
        imp(&format!("import:{}", "a".repeat(32)), Kind::Total, Some("k"))
            .validate_for_receiver()
            .unwrap();
        let long = format!("import:{}", "a".repeat(33));
        for bad in [
            "import:",
            &long,
            "import:Upper",
            "import:a_b",
            "import:a b",
            "import:a:b",
            "import",
            "xximport:a",
            "import:a\n",
        ] {
            assert!(
                imp(bad, Kind::Total, Some("k")).validate_for_receiver().is_err(),
                "{bad}"
            );
        }
        imp("import:psn-gdpr", Kind::Daily, Some("k"))
            .validate_for_receiver()
            .unwrap();
        for k in [Kind::Session, Kind::ConsoleOn, Kind::Alias, Kind::Assign] {
            assert!(
                imp("import:switch-play-activity", k, Some("k"))
                    .validate_for_receiver()
                    .is_err(),
                "{k}"
            );
        }
        assert!(
            imp("import:switch-play-activity", Kind::Total, None)
                .validate_for_receiver()
                .is_err()
        );
        assert!(imp("manual", Kind::Total, Some("k")).validate_for_receiver().is_err());
    }

    #[test]
    fn parse_array_for_receiver() {
        let body = Observation::to_json_array(&[obs("mac", Some("a")), obs("tv", Some("b"))]).to_string();
        assert_eq!(Observation::parse_array(&body, true).unwrap().len(), 2);
        let mixed = Observation::to_json_array(&[obs("mac", Some("k1")), obs("psn", Some("k1"))]).to_string();
        let e = Observation::parse_array(&mixed, true).unwrap_err();
        assert!(e.0.starts_with("observation 1:"), "{e}");
        assert_eq!(Observation::parse_array(&mixed, false).unwrap().len(), 2);
        assert!(Observation::parse_array("{}", true).is_err());
        assert!(Observation::parse_array("[1]", true).is_err());
        assert_eq!(Observation::parse_array("[]", true).unwrap().len(), 0);
    }
}
