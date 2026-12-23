//! The PTM play history and the time each game was in front, per day.
//!
//! `PlayHistory.dat`: u32 0, u32 used-entry count, then 12-byte entries: u32 title id high, u32 title id low, u32 info, with
//! `info >> 4` minutes since 2000-01-01 (console local time) and `info & 0xF` the event type. `ptm:play`'s
//! `GetPlayHistory` gives the same entries without the header ([`entries`]). Event types, worked out against the Activity
//! Log's own hourly totals (pld.dat; 97.5 % of hours agree within a minute, totals within 1 %):
//!   0 app launched, 1 app closed, 4 app resumed, 5 app suspended (HOME Menu shown over it),
//!   2/3 applet started/stopped (HOME Menu itself, camera, browser, ...), 6/7 HOME Menu shown/hidden,
//!   8 sleep (lid closed), 9 wake, 10 power off or reboot, 11/12 the clock about to change / changed (old time, new time).
//! A DS game is launched (0) and the console reboots into DS mode (10); the DS session then shows as system events 0 … 1.
//! Play time is the time an app is in front and the console awake. Nothing counts across a clock change, a power off, a
//! clock that went backwards, or a HOME Menu start that follows no applet (a boot after the battery ran out).
//!
//! Only games are sent: title id high 00040000 (applications), 00040002 (demos), 00048000 (DS cartridges, game code in
//! the low word) and 00048004 (DSiWare). System apps, applets, the HOME Menu and Playd's own uploader ([`PLAYD_APP`])
//! are counted, not sent. Days before the 3DS
//! launch (2011-02-26) or after the history's last day are a wrong clock (a reset clock reads 2011-01-01). The history's
//! last day is incomplete and is not sent either, so a later run adds it.

use std::collections::BTreeMap;

use crate::date::Date;
use crate::read::u32_at;
use crate::{Result, bad};

/// The title id of system events (sleep, wake, power off, clock changes, the DS-mode session).
pub const SYSTEM: u64 = u64::MAX;
/// The HOME Menu's title id.
pub const HOME_MENU: u64 = 0x0004_0030_0000_9802;
/// The 3DS's launch; earlier days are a wrong clock.
pub const LAUNCH: Date = match Date::from_ymd(2011, 2, 26) {
    Some(d) => d,
    None => panic!(),
};
/// The title id highs of games: applications, demos, DS cartridges, DSiWare.
pub const GAME_HIGH: [u32; 4] = [0x0004_0000, 0x0004_0002, 0x0004_8000, 0x0004_8004];
/// The title id highs of DS titles (cartridges, DSiWare, DSi system apps): their launch reboots into DS mode.
pub const DS_HIGH: [u32; 3] = [0x0004_8000, 0x0004_8004, 0x0004_8005];

/// One history entry.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Event {
    pub tid: u64,
    /// Minutes since 2000-01-01 00:00, console local time.
    pub minute: u32,
    /// The event type, 0 to 15.
    pub kind: u8,
}

impl Event {
    /// The entry as stored: u32 title id high, u32 title id low, u32 `minute << 4 | kind`.
    pub fn to_bytes(self) -> [u8; 12] {
        let mut b = [0; 12];
        b[..4].copy_from_slice(&((self.tid >> 32) as u32).to_le_bytes());
        b[4..8].copy_from_slice(&(self.tid as u32).to_le_bytes());
        b[8..].copy_from_slice(&((self.minute << 4) | u32::from(self.kind & 0xf)).to_le_bytes());
        b
    }
}

fn high(tid: u64) -> u32 {
    (tid >> 32) as u32
}

/// An applet counts under its region-free id (low byte 00).
fn region_free(tid: u64) -> u64 {
    tid & !0xff
}

/// The events of a `PlayHistory.dat` (header, then entries; bytes past the used count are garbage and ignored).
pub fn events(ph: &[u8]) -> Result<Vec<Event>> {
    if ph.len() < 8 || u32_at(ph, 0)? != 0 {
        return bad("not a PlayHistory.dat");
    }
    let n = u64::from(u32_at(ph, 4)?);
    if 8 + n * 12 > ph.len() as u64 {
        return bad("PlayHistory.dat is shorter than its entry count");
    }
    entries(&ph[8..8 + n as usize * 12])
}

/// The events of bare 12-byte entries, as `ptm:play` `GetPlayHistory` writes them (no header).
pub fn entries(raw: &[u8]) -> Result<Vec<Event>> {
    let (all, rest) = raw.as_chunks::<12>();
    if !rest.is_empty() {
        return bad("the play history's entries are not 12 bytes each");
    }
    all.iter()
        .map(|e| {
            let info = u32_at(e, 8)?;
            Ok(Event {
                tid: u64::from(u32_at(e, 0)?) << 32 | u64::from(u32_at(e, 4)?),
                minute: info >> 4,
                kind: (info & 0xf) as u8,
            })
        })
        .collect()
}

/// Seconds in front and launches, per (title, date).
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct Credit {
    pub seconds: BTreeMap<(u64, Date), u64>,
    pub launches: BTreeMap<(u64, Date), u32>,
}

/// Seconds in front per (title, date), and launches per (title, date). Applets count under their region-free id.
pub fn credit(evs: &[Event]) -> Credit {
    let mut c = Credit::default();
    let give = |c: &mut Credit, tid: u64, from: u32, to: u32| {
        let mut a = from;
        while a < to {
            let end = to.min((a / 1440 + 1) * 1440);
            *c.seconds.entry((tid, Date::of_minute(a))).or_default() += u64::from(end - a) * 60;
            a = end;
        }
    };
    let launch =
        |c: &mut Credit, tid: u64, minute: u32| *c.launches.entry((tid, Date::of_minute(minute))).or_default() += 1;
    let (mut app, mut applet, mut ds): (Option<u64>, Option<u64>, Option<u64>) = (None, None, None);
    let (mut asleep, mut last): (bool, Option<u32>) = (false, None);
    for e in evs {
        let sys = e.tid == SYSTEM;
        let boot = e.tid == HOME_MENU && e.kind == 2 && applet.is_none();
        let front = if asleep { None } else { applet.or(app) };
        if let (Some(front), Some(l)) = (front, last)
            && e.minute > l
            && !boot
        {
            give(&mut c, front, l, e.minute);
        }
        match e.kind {
            11 => {
                last = None;
                continue;
            }
            12 => {
                last = Some(e.minute);
                continue;
            }
            _ => last = Some(e.minute),
        }
        if boot {
            app = None;
            asleep = false;
            continue;
        }
        if sys {
            match e.kind {
                0 => {
                    app = ds;
                    if let Some(ds) = ds {
                        launch(&mut c, ds, e.minute);
                    }
                }
                1 => app = None,
                8 => asleep = true,
                9 => asleep = false,
                10 => {
                    app = None;
                    applet = None;
                    asleep = false;
                }
                _ => {}
            }
            continue;
        }
        if e.tid == HOME_MENU {
            continue;
        }
        match e.kind {
            0 if DS_HIGH.contains(&high(e.tid)) => {
                ds = Some(e.tid);
                app = None;
            }
            0 => {
                app = Some(e.tid);
                launch(&mut c, e.tid, e.minute);
            }
            1 | 5 => {
                if app == Some(e.tid) {
                    app = None;
                }
            }
            4 => app = Some(e.tid),
            2 => applet = Some(region_free(e.tid)),
            3 if applet == Some(region_free(e.tid)) => applet = None,
            _ => {}
        }
    }
    c
}

/// One game's play on one day.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Day {
    pub tid: u64,
    pub date: Date,
    pub seconds: u64,
    /// Launches that day.
    pub sessions: u32,
}

impl Day {
    /// Whole minutes, rounded half up (`Math.round(seconds / 60)`).
    pub fn minutes(&self) -> u64 {
        (self.seconds + 30) / 60
    }
}

/// The game days to send, and the seconds left out.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Plan {
    /// By date, then title id; each at least a minute.
    pub days: Vec<Day>,
    /// The history's last (incomplete) day: the date of the last event not later than the latest time it reached
    /// (clock-change events aside). `None` for an empty history.
    pub last_date: Option<Date>,
    /// Seconds of system apps, applets and the HOME Menu.
    pub not_game: u64,
    /// Seconds of games before the 3DS launch or after the history's last day.
    pub wrong_clock: u64,
    /// Seconds of games on the history's last day.
    pub last_day: u64,
}

/// Playd's own 3DS app (`apps/3ds`, installed as a CIA): an application by its title id, logged like a game, but not
/// play.
pub const PLAYD_APP: u64 = 0x0004_0000_0FA7_D200;

/// Is `tid` a game (sent), rather than a system app, an applet or Playd's own app?
pub fn is_game(tid: u64) -> bool {
    GAME_HIGH.contains(&high(tid)) && tid != PLAYD_APP
}

/// The game days to send, and the seconds left out: not a game, a wrong clock, the history's last (incomplete) day.
pub fn plan(evs: &[Event]) -> Plan {
    let Credit { seconds, launches } = credit(evs);
    let clock = |e: &&Event| e.tid == SYSTEM && (e.kind == 11 || e.kind == 12);
    let latest = evs.iter().filter(|e| !clock(e)).map(|e| e.minute).max().unwrap_or(0);
    let last_date = evs
        .iter()
        .rev()
        .find(|e| e.minute <= latest)
        .map(|e| Date::of_minute(e.minute));
    let mut p = Plan {
        days: Vec::new(),
        last_date,
        not_game: 0,
        wrong_clock: 0,
        last_day: 0,
    };
    for (&(tid, date), &s) in &seconds {
        if !is_game(tid) {
            p.not_game += s;
        } else if date < LAUNCH || last_date.is_none_or(|l| date > l) {
            p.wrong_clock += s;
        } else if Some(date) == last_date {
            p.last_day += s;
        } else {
            let day = Day {
                tid,
                date,
                seconds: s,
                sessions: launches.get(&(tid, date)).copied().unwrap_or(0),
            };
            if day.minutes() > 0 {
                p.days.push(day);
            }
        }
    }
    p.days.sort_by_key(|d| (d.date, d.tid));
    p
}
