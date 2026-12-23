//! The app's state, kept in its own save data (`/playd.state`): a tiny text format of our own.
//!
//! ```text
//! playd-3ds-state 1
//! address=http://192.168.1.20:8473
//! token=…
//! position=…            opaque to this module: the shared crate's "uploaded up to here" (S3b)
//! last_upload=…         minutes since 2000-01-01 on the console clock
//! last_summary=…        one line for the status screen
//! ```
//!
//! One `key=value` per line, values without line breaks; unknown keys are ignored so a newer app can add some.

const MAGIC: &str = "playd-3ds-state 1";

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct AppState {
    pub address: Option<String>,
    pub token: Option<String>,
    pub position: Option<String>,
    pub last_upload_minutes: Option<i64>,
    pub last_summary: Option<String>,
}

impl AppState {
    pub fn is_paired(&self) -> bool {
        self.address.is_some() && self.token.is_some()
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = String::from(MAGIC);
        out.push('\n');
        let mut put = |key: &str, value: Option<&str>| {
            if let Some(v) = value {
                out.push_str(key);
                out.push('=');
                out.push_str(&one_line(v));
                out.push('\n');
            }
        };
        put("address", self.address.as_deref());
        put("token", self.token.as_deref());
        put("position", self.position.as_deref());
        put(
            "last_upload",
            self.last_upload_minutes.map(|m| m.to_string()).as_deref(),
        );
        put("last_summary", self.last_summary.as_deref());
        out.into_bytes()
    }

    pub fn decode(bytes: &[u8]) -> Result<AppState, String> {
        let text = std::str::from_utf8(bytes).map_err(|_| "the state file isn't text".to_string())?;
        let mut lines = text.lines();
        if lines.next() != Some(MAGIC) {
            return Err("the state file has an unknown format".into());
        }
        let mut state = AppState::default();
        for line in lines {
            let Some((key, value)) = line.split_once('=') else {
                continue;
            };
            let value = Some(value.to_string()).filter(|v| !v.is_empty());
            match key {
                "address" => state.address = value,
                "token" => state.token = value,
                "position" => state.position = value,
                "last_upload" => state.last_upload_minutes = value.and_then(|v| v.parse().ok()),
                "last_summary" => state.last_summary = value,
                _ => {}
            }
        }
        Ok(state)
    }
}

fn one_line(v: &str) -> String {
    v.replace(['\n', '\r'], " ")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trips() {
        let state = AppState {
            address: Some("http://192.168.1.20:8473".into()),
            token: Some("tok=en".into()),
            position: Some("19842".into()),
            last_upload_minutes: Some(14_188_165),
            last_summary: Some("12 days\nsent".into()),
        };
        let back = AppState::decode(&state.encode()).unwrap();
        assert_eq!(back.last_summary.as_deref(), Some("12 days sent"));
        assert_eq!(
            back,
            AppState {
                last_summary: Some("12 days sent".into()),
                ..state
            }
        );
        assert!(back.is_paired());
    }

    #[test]
    fn empty_state_and_bad_files() {
        let empty = AppState::default();
        assert_eq!(AppState::decode(&empty.encode()).unwrap(), empty);
        assert!(!empty.is_paired());
        assert!(AppState::decode(b"something else\naddress=x").is_err());
        assert!(AppState::decode(&[0xff, 0xfe]).is_err());
        let newer = AppState::decode(b"playd-3ds-state 1\nfuture=1\ntoken=t\nlast_upload=x\n").unwrap();
        assert_eq!(
            newer,
            AppState {
                token: Some("t".into()),
                ..AppState::default()
            }
        );
    }
}
