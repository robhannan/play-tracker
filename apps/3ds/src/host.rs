//! The app's flow on the Mac, for the end-to-end check against a real Playd server (`apps/3ds/e2e.sh`): a [`System`]
//! over files and `std::net`, and a small command line. The console build doesn't have it.
//!
//! ```text
//! Playd --state DIR (--history FILE | --entries FILE) [--names DIR] [--now "YYYY-MM-DD HH:MM"] COMMAND
//!   pair ADDRESS CODE   pair, as X does
//!   upload              upload, as A does
//!   pending             the pending days, as the status screen shows them
//!   entries OUT         write the history's bare 12-byte entries to OUT (to add made-up events to)
//! ```
//!
//! `--history` is the PTM save as GodMode9 copies it (or `PlayHistory.dat`), `--entries` bare 12-byte entries as
//! `ptm:play` gives them, `--names` the extdata folder `f000000b` (or its `00000000`); without it, or when it can't be
//! read, the name cache is "unreadable", as on a console where FS refuses it. The state is `DIR/playd.state`.

use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::{Path, PathBuf};
use std::time::Duration;

use playd_3ds::Date;

use crate::clock::Now;
use crate::flow::{self, History, NameCache, Planner, SysError, System, Wifi};
use crate::planner::Shared;

pub struct HostSystem {
    state: PathBuf,
    history: Result<History, String>,
    names: Option<PathBuf>,
    now: Now,
}

impl HostSystem {
    fn names_dir(&self) -> Option<PathBuf> {
        let d = self.names.as_ref()?;
        Some(if d.join("00000000").join("00000001").exists() {
            d.join("00000000")
        } else {
            d.clone()
        })
    }
}

impl System for HostSystem {
    fn history(&mut self) -> Result<History, SysError> {
        self.history.clone().map_err(SysError::new)
    }

    fn name_cache(&mut self) -> Result<NameCache, SysError> {
        let dir = self.names_dir().ok_or_else(|| SysError::new("no --names folder"))?;
        NameCache::from_extdata(|n| std::fs::read(dir.join(format!("{n:08x}"))).ok())
            .map_err(|e| SysError::new(e.to_string()))
    }

    fn load_state(&mut self) -> Result<Option<Vec<u8>>, SysError> {
        match std::fs::read(&self.state) {
            Ok(b) => Ok(Some(b)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(SysError::new(e.to_string())),
        }
    }

    fn save_state(&mut self, bytes: &[u8]) -> Result<(), SysError> {
        std::fs::write(&self.state, bytes).map_err(|e| SysError::new(e.to_string()))
    }

    fn post(&mut self, url: &str, token: Option<&str>, body: &[u8]) -> Result<(u16, Vec<u8>), SysError> {
        request(url, token, Some(body)).map_err(SysError::new)
    }

    fn get(&mut self, url: &str) -> Result<(u16, Vec<u8>), SysError> {
        request(url, None, None).map_err(SysError::new)
    }

    fn now(&self) -> Now {
        self.now
    }

    fn wifi(&self) -> Result<Wifi, SysError> {
        Ok(Wifi::Connected)
    }
}

/// An HTTP/1.1 request over a plain socket, as httpc sends it on the console: a POST of JSON (a GET without a body), an
/// optional bearer token, no keep-alive, 15 s timeouts.
pub fn request(url: &str, token: Option<&str>, body: Option<&[u8]>) -> Result<(u16, Vec<u8>), String> {
    let rest = url.strip_prefix("http://").ok_or("only http:// addresses")?;
    let (authority, path) = rest.split_at(rest.find('/').unwrap_or(rest.len()));
    let mut s = TcpStream::connect(authority).map_err(|e| format!("connect {authority}: {e}"))?;
    let timeout = Some(Duration::from_secs(15));
    s.set_read_timeout(timeout)
        .and(s.set_write_timeout(timeout))
        .map_err(|e| e.to_string())?;
    let mut req = match body {
        Some(body) => format!(
            "POST {path} HTTP/1.1\r\nHost: {authority}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\
             Connection: close\r\nUser-Agent: Playd-3DS\r\n",
            body.len()
        ),
        None => format!("GET {path} HTTP/1.1\r\nHost: {authority}\r\nConnection: close\r\nUser-Agent: Playd-3DS\r\n"),
    };
    if let Some(t) = token {
        req += &format!("Authorization: Bearer {t}\r\n");
    }
    req += "\r\n";
    s.write_all(req.as_bytes())
        .and(s.write_all(body.unwrap_or_default()))
        .map_err(|e| format!("send: {e}"))?;
    let mut answer = Vec::new();
    s.read_to_end(&mut answer).map_err(|e| format!("receive: {e}"))?;
    let split = answer
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .ok_or("no HTTP header in the answer")?;
    let head = String::from_utf8_lossy(&answer[..split]);
    let status = head
        .split(' ')
        .nth(1)
        .and_then(|s| s.parse().ok())
        .ok_or("no status in the answer")?;
    Ok((status, answer[split + 4..].to_vec()))
}

const USAGE: &str = "usage: Playd --state DIR (--history FILE | --entries FILE) [--names DIR] [--now \"YYYY-MM-DD HH:MM\"] \
                     pair ADDRESS CODE | upload | pending | entries OUT";

fn parse_now(s: &str) -> Option<Now> {
    let (date, time) = s.split_once(' ')?;
    let (h, m) = time.split_once(':')?;
    let (h, m): (i64, i64) = (h.parse().ok()?, m.parse().ok()?);
    Some(Now {
        minutes_since_2000: i64::from(Date::parse(date)?.days()) * 1440 + h * 60 + m,
    })
}

fn system_now() -> Now {
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64);
    Now {
        minutes_since_2000: secs / 60 - 10_957 * 1440,
    }
}

fn read_history(history: Option<&str>, entries: Option<&str>) -> Result<History, String> {
    match (history, entries) {
        (Some(f), None) => {
            let bytes = std::fs::read(f).map_err(|e| format!("{f}: {e}"))?;
            History::from_ptm_save(&bytes, "PTM save file").map_err(|e| format!("{f}: {e}"))
        }
        (None, Some(f)) => Ok(History {
            entries: std::fs::read(f).map_err(|e| format!("{f}: {e}"))?,
            via: "entries file".into(),
        }),
        _ => Err(USAGE.into()),
    }
}

pub fn main() -> std::process::ExitCode {
    match run(std::env::args().skip(1).collect()) {
        Ok(out) => {
            println!("{out}");
            std::process::ExitCode::SUCCESS
        }
        Err(e) => {
            eprintln!("{e}");
            std::process::ExitCode::FAILURE
        }
    }
}

fn run(args: Vec<String>) -> Result<String, String> {
    let (mut state, mut history, mut entries, mut names, mut now) = (None, None, None, None, None);
    let mut command = Vec::new();
    let mut it = args.into_iter();
    while let Some(a) = it.next() {
        let mut value = || it.next().ok_or_else(|| USAGE.to_string());
        match a.as_str() {
            "--state" => state = Some(value()?),
            "--history" => history = Some(value()?),
            "--entries" => entries = Some(value()?),
            "--names" => names = Some(value()?),
            "--now" => now = Some(parse_now(&value()?).ok_or("--now must be \"YYYY-MM-DD HH:MM\"")?),
            _ => command.push(a),
        }
    }
    let state = state.ok_or(USAGE)?;
    let mut sys = HostSystem {
        state: Path::new(&state).join("playd.state"),
        history: read_history(history.as_deref(), entries.as_deref()),
        names: names.map(PathBuf::from),
        now: now.unwrap_or_else(system_now),
    };
    let mut app = flow::load(&mut sys)?;
    let command: Vec<&str> = command.iter().map(String::as_str).collect();
    match command[..] {
        ["pair", address, code] => flow::pair(&mut sys, &mut app, address, code),
        ["upload"] => flow::upload(&mut sys, &Shared, &mut app).map(|done| done.message()),
        ["pending"] => {
            let h = sys.history()?;
            Shared.pending_days(&h, app.position.as_deref(), sys.now).map(|n| {
                format!(
                    "{n} pending days after {}",
                    app.position.as_deref().unwrap_or("nothing")
                )
            })
        }
        ["entries", out] => {
            let h = sys.history()?;
            std::fs::write(out, &h.entries).map_err(|e| format!("{out}: {e}"))?;
            Ok(format!("{} entries written", h.len()))
        }
        _ => Err(USAGE.into()),
    }
}

impl From<SysError> for String {
    fn from(e: SysError) -> String {
        e.to_string()
    }
}
