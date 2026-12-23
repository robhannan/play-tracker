//! The Nintendo 3DS's play history as Playd's `import:3ds` daily observations (WP17; formats in docs/LEGACY-CONSOLES.md,
//! "3DS"). One crate for both readers: the uploader on the console (`armv6k-nintendo-3ds`, step S3) and the Mac tool
//! `tools/import-3ds` (through this crate's `playd-3ds` binary), so the play-time rules exist once.
//!
//! Standard library only, and no file system, network or clock: every function takes bytes or values and returns values.
//! Offsets read from a file are `u64` and every slice is bounds-checked, so it runs the same on a 32-bit console.
//!
//! - [`container`]: the PTM save (DISA) and extdata (DIFF) containers, their DIFI/IVFC/DPFS partition, the SAVE and VSXE
//!   filesystems, and [`container::play_history_file`].
//! - [`history`]: the events ([`history::events`], or [`history::entries`] for the bare 12-byte entries `ptm:play`'s
//!   `GetPlayHistory` gives), the time in front per title and day ([`history::credit`]) and the days to send ([`history::plan`]).
//! - [`names`]: the HOME Menu's play-log cache (`idbt.dat`/`idb.dat` in extdata `f000000b`).
//! - [`observations`]: the JSON the receiver takes ([`observations::build`]) and per-title totals.
//! - [`upload`]: what an upload after an earlier one sends ([`upload::pending`]).

pub mod container;
pub mod date;
pub mod history;
pub mod names;
pub mod observations;
mod read;
pub mod sha256;
pub mod upload;

pub use date::Date;
pub use history::{Day, Event, Plan};
pub use names::Names;

use std::fmt;

/// Why a file could not be read. The messages are `tools/import-3ds`'s.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Error {
    /// The file is not what it should be, or is damaged.
    Bad(String),
    /// [`names::console_names_from_extdata`]: the extdata folder has no DIFF file with this number.
    MissingFile(u32),
    /// [`names::console_names_from_extdata`]: the extdata's directory lists no `/user/idb.dat` and `/user/idbt.dat`.
    NoNameCache,
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Bad(m) => f.write_str(m),
            Error::MissingFile(n) => write!(f, "{n:08x} is missing (is it the extdata folder f000000b?)"),
            Error::NoNameCache => {
                f.write_str("the extdata has no /user/idb.dat and /user/idbt.dat (is it the extdata folder f000000b?)")
            }
        }
    }
}

impl std::error::Error for Error {}

pub type Result<T> = std::result::Result<T, Error>;

pub(crate) fn bad<T>(msg: impl Into<String>) -> Result<T> {
    Err(Error::Bad(msg.into()))
}

/// A title id as the tools and dedupe keys write it: 16 lower-case hex digits.
pub fn tid_hex(tid: u64) -> String {
    format!("{tid:016x}")
}
