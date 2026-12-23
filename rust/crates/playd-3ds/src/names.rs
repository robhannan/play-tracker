//! Names: the history has none, but the HOME Menu's play-log cache names every title the console has run (cartridges,
//! DS games and deleted titles too). It is NAND shared extdata `00048000/f000000b`: DIFF files `00000000/0000000N`, where
//! file `00000001` is a VSXE directory giving `/user/idb.dat` and `/user/idbt.dat` their file numbers.
//!
//! The names are sent as the console has them: tidying, merging and hiding (homebrew installed as a CIA is logged like
//! a game) happen in Playd.

use std::collections::BTreeMap;

use crate::container::{diff_data, extdata_files};
use crate::history::DS_HIGH;
use crate::read::u32_at;
use crate::{Error, Result, bad};

/// Each title's name, by title id.
pub type Names = BTreeMap<u64, String>;

/// The size of an `idb.dat` entry.
pub const IDB_ENTRY: usize = 0x36a0;
/// English first; then the SMDH language order.
const LANGUAGES: [usize; 12] = [1, 0, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11];

/// UTF-16LE text up to its first NUL.
fn utf16(b: &[u8]) -> String {
    let units: Vec<u16> = b
        .as_chunks::<2>()
        .0
        .iter()
        .map(|&c| u16::from_le_bytes(c))
        .take_while(|&u| u != 0)
        .collect();
    String::from_utf16_lossy(&units)
}

/// JavaScript's `String.prototype.trim` white space (WhiteSpace and LineTerminator), which differs from Rust's
/// `char::is_whitespace` in U+FEFF (JavaScript's, not Rust's) and U+0085 and U+001C..U+001F (Rust's, not JavaScript's).
fn js_space(c: char) -> bool {
    matches!(
        c,
        '\u{9}' | '\u{a}' | '\u{b}' | '\u{c}' | '\u{d}' | ' ' | '\u{a0}' | '\u{1680}' | '\u{2000}'
            ..='\u{200a}' | '\u{2028}' | '\u{2029}' | '\u{202f}' | '\u{205f}' | '\u{3000}' | '\u{feff}'
    )
}

/// The names the console keeps for every title it has run: `idbt.dat` (u32 count, u32 0, then 16-byte entries: u64
/// title id, u32 time, u32 0) and `idb.dat` (one 0x36a0-byte entry per idbt slot: 0x20 bytes, then the title's SMDH
/// titles, 0x200 bytes a language: short name 0x80, long name 0x100, publisher 0x80, UTF-16; then its icons). The name is
/// the long name (or the short one when there is none) with its lines joined; a DS title's long name ends with a
/// publisher line, which is dropped. A title in two slots takes the later slot's name.
pub fn console_names(idbt: &[u8], idb: &[u8]) -> Result<Names> {
    if idbt.len() < 8 {
        return bad("idbt.dat is too short");
    }
    let n = u64::from(u32_at(idbt, 0)?);
    if 8 + n * 16 > idbt.len() as u64 || n * IDB_ENTRY as u64 > idb.len() as u64 {
        return bad("idbt.dat counts more titles than idbt.dat/idb.dat hold");
    }
    let mut m = Names::new();
    for i in 0..n as usize {
        let tid = u64::from(u32_at(idbt, 12 + i as u64 * 16)?) << 32 | u64::from(u32_at(idbt, 8 + i as u64 * 16)?);
        let ds = DS_HIGH.contains(&((tid >> 32) as u32));
        for lang in LANGUAGES {
            let o = i * IDB_ENTRY + 0x20 + lang * 0x200;
            let long = utf16(&idb[o + 0x80..o + 0x180]);
            let text = if long.is_empty() {
                utf16(&idb[o..o + 0x80])
            } else {
                long
            };
            let mut lines: Vec<&str> = text
                .split('\n')
                .map(|l| l.trim_matches(js_space))
                .filter(|l| !l.is_empty())
                .collect();
            if ds && lines.len() > 1 {
                lines.pop();
            }
            if !lines.is_empty() {
                m.insert(tid, lines.join(" "));
                break;
            }
        }
    }
    Ok(m)
}

/// [`console_names`] from the extdata folder `f000000b`: `file(n)` gives DIFF file `n` (`00000000/0000000n`, the number
/// in hex), or `None` when there is none.
pub fn console_names_from_extdata(mut file: impl FnMut(u32) -> Option<Vec<u8>>) -> Result<Names> {
    let mut read = |n: u32| match file(n) {
        Some(f) => diff_data(&f),
        None => Err(Error::MissingFile(n)),
    };
    let files = extdata_files(&read(1)?)?;
    let (Some(&idb), Some(&idbt)) = (files.get("/user/idb.dat"), files.get("/user/idbt.dat")) else {
        return Err(Error::NoNameCache);
    };
    console_names(&read(idbt)?, &read(idb)?)
}
