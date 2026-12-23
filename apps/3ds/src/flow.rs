//! The app's core flow, behind two traits so it runs (and is tested) on the Mac:
//!
//! - [`System`]: what the console gives us (play history, name cache, save data, HTTP, clock, Wi-Fi); `sys.rs` is the
//!   real one, the tests use a fake.
//! - [`Planner`]: turns the history and name cache into `import:3ds` observations and says how far it got. The shared
//!   crate `rust/crates/playd-3ds` implements it in S3b; until then [`NotYet`] says so.

use crate::clock::{Now, clock_problem};
use crate::pairing;
use crate::state::AppState;

/// An error from a system call, with the libctru result code when there is one.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SysError {
    pub what: String,
    pub code: Option<u32>,
}

impl SysError {
    pub fn new(what: impl Into<String>) -> SysError {
        SysError {
            what: what.into(),
            code: None,
        }
    }

    pub fn code(what: impl Into<String>, code: u32) -> SysError {
        SysError {
            what: what.into(),
            code: Some(code),
        }
    }
}

impl std::fmt::Display for SysError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self.code {
            Some(c) => write!(f, "{} ({})", self.what, describe_result(c)),
            None => f.write_str(&self.what),
        }
    }
}

/// The fields of a Horizon result code (module 17 is FS, for example), for the user to report.
pub fn describe_result(code: u32) -> String {
    let description = code & 0x3FF;
    let module = (code >> 10) & 0xFF;
    let summary = (code >> 21) & 0x3F;
    let level = code >> 27;
    format!("0x{code:08X}: level {level}, summary {summary}, module {module}, description {description}")
}

/// The play history as the console keeps it: 12-byte events, oldest first (the layout of `PlayHistory.dat`'s entries:
/// u32 title id high, u32 title id low, u32 `minutes << 4 | type`, little-endian).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct History {
    pub entries: Vec<u8>,
    /// Where it came from ("ptm:play" or the PTM save), and anything odd on the way, for the check screen.
    pub via: String,
}

impl History {
    pub const ENTRY_LEN: usize = 12;

    pub fn len(&self) -> usize {
        self.entries.len() / Self::ENTRY_LEN
    }

    /// (minutes since 2000, event type) of entry `i`.
    pub fn event(&self, i: usize) -> Option<(i64, u8)> {
        let e = self.entries.get(i * Self::ENTRY_LEN..(i + 1) * Self::ENTRY_LEN)?;
        let info = u32::from_le_bytes([e[8], e[9], e[10], e[11]]);
        Some(((info >> 4) as i64, (info & 0xF) as u8))
    }
}

/// The HOME Menu's play-log name cache (NAND shared extdata `F000000B`).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct NameCache {
    pub idbt: Vec<u8>,
    pub idb: Vec<u8>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Wifi {
    Off,
    NotConnected,
    Connected,
}

pub trait System {
    /// The whole play history, oldest first.
    fn history(&mut self) -> Result<History, SysError>;
    /// `/user/idbt.dat` and `/user/idb.dat` of the name cache, as plain bytes.
    fn name_cache(&mut self) -> Result<NameCache, SysError>;
    /// The state file's bytes, or None before the first save.
    fn load_state(&mut self) -> Result<Option<Vec<u8>>, SysError>;
    fn save_state(&mut self, bytes: &[u8]) -> Result<(), SysError>;
    /// A plain-HTTP POST of a JSON body; returns the status and the response body.
    fn post(&mut self, url: &str, token: Option<&str>, body: &[u8]) -> Result<(u16, Vec<u8>), SysError>;
    fn now(&self) -> Now;
    fn wifi(&self) -> Result<Wifi, SysError>;
}

/// What to send.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Plan {
    /// JSON arrays of observations, each one `POST /v1/observations` body.
    pub batches: Vec<Vec<u8>>,
    /// The position to keep once every batch is stored.
    pub new_position: String,
    /// Days (title-days) in the plan, for the status line.
    pub days: usize,
}

/// The upload logic; S3b implements it with the shared crate.
pub trait Planner {
    /// Days that the next upload would send (complete days after `position`), for the status screen.
    fn pending_days(&self, history: &History, position: Option<&str>, now: Now) -> Result<usize, String>;
    fn plan(&self, history: &History, names: &NameCache, position: Option<&str>, now: Now) -> Result<Plan, String>;
}

/// The planner until the shared crate is plugged in (S3b).
pub struct NotYet;

const NOT_YET: &str = "The upload logic arrives with the shared playd-3ds crate (WP17 S3b).";

impl Planner for NotYet {
    fn pending_days(&self, _: &History, _: Option<&str>, _: Now) -> Result<usize, String> {
        Err(NOT_YET.into())
    }
    fn plan(&self, _: &History, _: &NameCache, _: Option<&str>, _: Now) -> Result<Plan, String> {
        Err(NOT_YET.into())
    }
}

/// Reads the state; a missing file is an empty state, an unreadable one an error (never overwritten silently).
pub fn load(sys: &mut dyn System) -> Result<AppState, String> {
    match sys.load_state() {
        Ok(None) => Ok(AppState::default()),
        Ok(Some(bytes)) => AppState::decode(&bytes),
        Err(e) => Err(format!("Couldn't read the app's save data: {e}")),
    }
}

fn require_wifi(sys: &dyn System) -> Result<(), String> {
    match sys.wifi() {
        Ok(Wifi::Connected) => Ok(()),
        Ok(Wifi::Off) => {
            Err("Wi-Fi is off. Turn it on (the switch on the side, or HOME Menu settings) and try again.".into())
        }
        Ok(Wifi::NotConnected) => {
            Err("Not connected to a network yet. Wait a moment, or check the connection in System Settings.".into())
        }
        Err(e) => Err(format!("Couldn't read the Wi-Fi state: {e}")),
    }
}

/// Pairs with Playd: posts the code, keeps the address and token. The upload position is kept (resends are harmless).
pub fn pair(sys: &mut dyn System, state: &mut AppState, address: &str, code: &str) -> Result<String, String> {
    let address = pairing::normalise_address(address)?;
    let code = pairing::normalise_code(code)?;
    require_wifi(sys)?;
    let (status, body) = sys
        .post(&pairing::pair_url(&address), None, &pairing::pair_body(&code))
        .map_err(|e| format!("Couldn't reach Playd at {address}: {e}"))?;
    match status {
        200 => {
            let token = pairing::json_string_field(&body, "token")
                .filter(|t| !t.is_empty())
                .ok_or("Playd answered without a token.")?;
            let mut next = state.clone();
            next.address = Some(address.clone());
            next.token = Some(token);
            sys.save_state(&next.encode())
                .map_err(|e| format!("Paired, but couldn't save it: {e}"))?;
            *state = next;
            Ok(format!("Paired with {address}."))
        }
        401 => Err("Wrong or expired code. Make a new one in Playd and try again.".into()),
        404 => Err(format!("{address} doesn't know pairing: is it Playd, and up to date?")),
        s => Err(format!("Playd answered {s}: {}", snippet(&body))),
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Uploaded {
    pub days: usize,
    pub stored: u64,
    pub duplicates: u64,
}

/// Uploads what's new. The position moves only after every batch is stored, so a failure resends next time.
pub fn upload(sys: &mut dyn System, planner: &dyn Planner, state: &mut AppState) -> Result<Uploaded, String> {
    let (Some(address), Some(token)) = (state.address.clone(), state.token.clone()) else {
        return Err("Not paired yet: press X to pair with Playd.".into());
    };
    let now = sys.now();
    if let Some(problem) = clock_problem(now, state.last_upload_minutes) {
        return Err(problem);
    }
    require_wifi(sys)?;
    let history = sys
        .history()
        .map_err(|e| format!("Couldn't read the play history: {e}"))?;
    let names = sys
        .name_cache()
        .map_err(|e| format!("Couldn't read the name cache: {e}"))?;
    let plan = planner.plan(&history, &names, state.position.as_deref(), now)?;
    let url = pairing::observations_url(&address);
    let mut done = Uploaded {
        days: plan.days,
        ..Uploaded::default()
    };
    for (i, batch) in plan.batches.iter().enumerate() {
        let (status, body) = sys.post(&url, Some(&token), batch).map_err(|e| {
            format!(
                "Couldn't reach Playd at {address} (batch {} of {}): {e}",
                i + 1,
                plan.batches.len()
            )
        })?;
        match status {
            200 => {
                done.stored += pairing::json_number_field(&body, "stored").unwrap_or(0);
                done.duplicates += pairing::json_number_field(&body, "duplicates").unwrap_or(0);
            }
            401 | 403 => return Err(format!("Playd refused the token ({status}): press X to pair again.")),
            s => return Err(format!("Playd answered {s}: {}", snippet(&body))),
        }
    }
    let mut next = state.clone();
    next.position = Some(plan.new_position);
    next.last_upload_minutes = Some(now.minutes_since_2000);
    next.last_summary = Some(format!(
        "{}: {} days, {} new, {} already there",
        now.display(),
        done.days,
        done.stored,
        done.duplicates
    ));
    sys.save_state(&next.encode())
        .map_err(|e| format!("Uploaded, but couldn't save the position: {e}"))?;
    *state = next;
    Ok(done)
}

/// The check screen (Y): each piece of system access in turn, so the user can confirm them on the console.
pub fn check(sys: &mut dyn System) -> Vec<String> {
    let mut out = Vec::new();
    let now = sys.now();
    out.push(match clock_problem(now, None) {
        None => format!("Clock: {} ok", now.display()),
        Some(p) => format!("Clock: {p}"),
    });
    out.push(match sys.wifi() {
        Ok(w) => format!("Wi-Fi: {w:?}"),
        Err(e) => format!("Wi-Fi: FAILED {e}"),
    });
    out.push(match sys.history() {
        Ok(h) => {
            let span = match (h.event(0), h.len().checked_sub(1).and_then(|i| h.event(i))) {
                (Some((first, _)), Some((last, _))) => format!(
                    ", {} to {}",
                    Now {
                        minutes_since_2000: first
                    }
                    .display(),
                    Now {
                        minutes_since_2000: last
                    }
                    .display()
                ),
                _ => String::new(),
            };
            format!("History: {} events via {}{span}", h.len(), h.via)
        }
        Err(e) => format!("History: FAILED {e}"),
    });
    out.push(match sys.name_cache() {
        Ok(n) => {
            let titles = n.idbt.get(0..4).map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]));
            format!(
                "Names: idbt.dat {} B ({} titles), idb.dat {} B",
                n.idbt.len(),
                titles.map_or("?".into(), |t| t.to_string()),
                n.idb.len()
            )
        }
        Err(e) => format!("Names: FAILED {e}"),
    });
    out.push(match sys.load_state() {
        Ok(None) => "Save data: ok, no state yet".into(),
        Ok(Some(b)) => format!("Save data: ok, state {} B", b.len()),
        Err(e) => format!("Save data: FAILED {e}"),
    });
    out
}

fn snippet(body: &[u8]) -> String {
    let text = String::from_utf8_lossy(body);
    let text = text.trim();
    if text.chars().count() > 100 {
        format!("{}…", text.chars().take(100).collect::<String>())
    } else {
        text.into()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clock::{Date, days_since_2000};

    struct Fake {
        state: Option<Vec<u8>>,
        wifi: Wifi,
        now: Now,
        replies: Vec<(u16, &'static str)>,
        posts: Vec<(String, Option<String>, Vec<u8>)>,
        save_fails: bool,
    }

    impl Fake {
        fn new() -> Fake {
            Fake {
                state: None,
                wifi: Wifi::Connected,
                now: Now {
                    minutes_since_2000: days_since_2000(Date { y: 2026, m: 12, d: 23 }) * 1440 + 600,
                },
                replies: vec![],
                posts: vec![],
                save_fails: false,
            }
        }
    }

    fn event(tid: u64, minutes: u32, kind: u32) -> Vec<u8> {
        let mut e = Vec::new();
        e.extend(((tid >> 32) as u32).to_le_bytes());
        e.extend((tid as u32).to_le_bytes());
        e.extend((minutes << 4 | kind).to_le_bytes());
        e
    }

    impl System for Fake {
        fn history(&mut self) -> Result<History, SysError> {
            let mut entries = event(0x0004000000055D00, 6_000_000, 0);
            entries.extend(event(0x0004000000055D00, 6_000_090, 1));
            Ok(History {
                entries,
                via: "fake".into(),
            })
        }
        fn name_cache(&mut self) -> Result<NameCache, SysError> {
            Ok(NameCache {
                idbt: vec![2, 0, 0, 0],
                idb: vec![0; 4],
            })
        }
        fn load_state(&mut self) -> Result<Option<Vec<u8>>, SysError> {
            Ok(self.state.clone())
        }
        fn save_state(&mut self, bytes: &[u8]) -> Result<(), SysError> {
            if self.save_fails {
                return Err(SysError::code("write", 0xC8804478));
            }
            self.state = Some(bytes.to_vec());
            Ok(())
        }
        fn post(&mut self, url: &str, token: Option<&str>, body: &[u8]) -> Result<(u16, Vec<u8>), SysError> {
            self.posts.push((url.into(), token.map(str::to_string), body.to_vec()));
            let (s, b) = self.replies.remove(0);
            Ok((s, b.as_bytes().to_vec()))
        }
        fn now(&self) -> Now {
            self.now
        }
        fn wifi(&self) -> Result<Wifi, SysError> {
            Ok(self.wifi)
        }
    }

    struct TwoBatches;
    impl Planner for TwoBatches {
        fn pending_days(&self, _: &History, _: Option<&str>, _: Now) -> Result<usize, String> {
            Ok(2)
        }
        fn plan(&self, h: &History, _: &NameCache, position: Option<&str>, _: Now) -> Result<Plan, String> {
            assert_eq!(position, Some("old"));
            Ok(Plan {
                batches: vec![b"[1]".to_vec(), b"[2]".to_vec()],
                new_position: h.len().to_string(),
                days: 2,
            })
        }
    }

    fn paired() -> AppState {
        AppState {
            address: Some("http://192.168.1.20:8473".into()),
            token: Some("t0k".into()),
            position: Some("old".into()),
            ..AppState::default()
        }
    }

    #[test]
    fn pairs_and_keeps_the_token() {
        let mut sys = Fake::new();
        sys.replies = vec![(401, ""), (200, r#"{"token":"abc"}"#)];
        let mut state = AppState {
            position: Some("p".into()),
            ..AppState::default()
        };
        assert!(
            pair(&mut sys, &mut state, "192.168.1.20", "abcd efgh")
                .unwrap_err()
                .contains("Wrong")
        );
        assert!(!state.is_paired());
        pair(&mut sys, &mut state, "192.168.1.20", "abcd efgh").unwrap();
        assert_eq!(sys.posts[1].0, "http://192.168.1.20:8473/v1/pair-3ds");
        assert_eq!(sys.posts[1].1, None);
        assert_eq!(sys.posts[1].2, br#"{"code":"ABCDEFGH"}"#);
        assert_eq!(state.token.as_deref(), Some("abc"));
        assert_eq!(state.position.as_deref(), Some("p"));
        assert_eq!(load(&mut sys).unwrap(), state);
    }

    #[test]
    fn pairing_checks_input_and_wifi_before_posting() {
        let mut sys = Fake::new();
        let mut state = AppState::default();
        assert!(pair(&mut sys, &mut state, "https://x", "ABCDEFGH").is_err());
        assert!(pair(&mut sys, &mut state, "x", "ABC").is_err());
        sys.wifi = Wifi::Off;
        assert!(
            pair(&mut sys, &mut state, "x", "ABCDEFGH")
                .unwrap_err()
                .contains("Wi-Fi is off")
        );
        assert!(sys.posts.is_empty());
    }

    #[test]
    fn uploads_every_batch_then_moves_the_position() {
        let mut sys = Fake::new();
        sys.replies = vec![
            (200, r#"{"stored":3,"duplicates":1}"#),
            (200, r#"{"stored":2,"duplicates":0}"#),
        ];
        let mut state = paired();
        let done = upload(&mut sys, &TwoBatches, &mut state).unwrap();
        assert_eq!(
            done,
            Uploaded {
                days: 2,
                stored: 5,
                duplicates: 1
            }
        );
        assert_eq!(sys.posts.len(), 2);
        assert_eq!(sys.posts[0].0, "http://192.168.1.20:8473/v1/observations");
        assert_eq!(sys.posts[0].1.as_deref(), Some("t0k"));
        assert_eq!(state.position.as_deref(), Some("2"));
        assert_eq!(state.last_upload_minutes, Some(sys.now.minutes_since_2000));
        assert_eq!(load(&mut sys).unwrap(), state);
    }

    #[test]
    fn a_failed_batch_keeps_the_position() {
        let mut sys = Fake::new();
        sys.replies = vec![(200, r#"{"stored":3,"duplicates":0}"#), (500, "boom")];
        let mut state = paired();
        assert!(
            upload(&mut sys, &TwoBatches, &mut state)
                .unwrap_err()
                .contains("500: boom")
        );
        assert_eq!(state, paired());
        assert_eq!(sys.state, None);

        sys.replies = vec![(403, "")];
        assert!(
            upload(&mut sys, &TwoBatches, &mut state)
                .unwrap_err()
                .contains("pair again")
        );
    }

    #[test]
    fn refuses_without_pairing_a_clock_or_wifi() {
        let mut sys = Fake::new();
        assert!(
            upload(&mut sys, &TwoBatches, &mut AppState::default())
                .unwrap_err()
                .contains("Not paired")
        );
        sys.now = Now {
            minutes_since_2000: days_since_2000(Date { y: 2011, m: 1, d: 1 }) * 1440,
        };
        assert!(
            upload(&mut sys, &TwoBatches, &mut paired())
                .unwrap_err()
                .contains("System Settings")
        );
        let mut behind = paired();
        behind.last_upload_minutes = Some(Fake::new().now.minutes_since_2000 + 60);
        let mut sys = Fake::new();
        assert!(
            upload(&mut sys, &TwoBatches, &mut behind)
                .unwrap_err()
                .contains("behind the last upload")
        );
        sys.wifi = Wifi::NotConnected;
        assert!(
            upload(&mut sys, &TwoBatches, &mut paired())
                .unwrap_err()
                .contains("Not connected")
        );
        assert!(sys.posts.is_empty());
        assert!(
            upload(&mut Fake::new(), &NotYet, &mut paired())
                .unwrap_err()
                .contains("S3b")
        );
    }

    #[test]
    fn check_reports_each_piece() {
        let mut sys = Fake::new();
        sys.save_fails = true;
        let lines = check(&mut sys);
        assert!(lines[0].starts_with("Clock: 2026-12-23 10:00 ok"), "{lines:?}");
        assert_eq!(lines[1], "Wi-Fi: Connected");
        assert!(lines[2].starts_with("History: 2 events via fake, 2011-"), "{lines:?}");
        assert_eq!(lines[3], "Names: idbt.dat 4 B (2 titles), idb.dat 4 B");
        assert_eq!(lines[4], "Save data: ok, no state yet");
        assert_eq!(
            SysError::code("open", 0xC8804478).to_string(),
            "open (0xC8804478: level 25, summary 4, module 17, description 120)"
        );
    }
}
