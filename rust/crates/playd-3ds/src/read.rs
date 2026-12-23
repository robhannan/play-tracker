//! Little-endian reads and slices with offsets taken from a file. Offsets stay `u64` until they are checked against the
//! slice, so nothing overflows `usize` on a 32-bit target. A slice clamps to the data, as the TypeScript `subarray` did
//! (the same answer on every real file); a read past the end is an error.

use crate::{Result, bad};

pub(crate) const TRUNCATED: &str = "the container is truncated or corrupt";

fn index(b: &[u8], o: u64, n: usize) -> Result<&[u8]> {
    let start = usize::try_from(o).ok();
    match start.and_then(|s| b.get(s..s.checked_add(n)?)) {
        Some(s) => Ok(s),
        None => bad(TRUNCATED),
    }
}

pub(crate) fn u8_at(b: &[u8], o: u64) -> Result<u8> {
    Ok(index(b, o, 1)?[0])
}

pub(crate) fn u32_at(b: &[u8], o: u64) -> Result<u32> {
    let s = index(b, o, 4)?;
    Ok(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}

pub(crate) fn u64_at(b: &[u8], o: u64) -> Result<u64> {
    let s = index(b, o, 8)?;
    let mut a = [0; 8];
    a.copy_from_slice(s);
    Ok(u64::from_le_bytes(a))
}

fn clamp(b: &[u8], x: u64) -> usize {
    usize::try_from(x).map_or(b.len(), |x| x.min(b.len()))
}

/// `b[start..end]`, clamped to `b` (empty when `end <= start`).
pub(crate) fn sub(b: &[u8], start: u64, end: u64) -> &[u8] {
    let s = clamp(b, start);
    let e = clamp(b, end).max(s);
    &b[s..e]
}

/// `len` bytes from `start`, clamped to `b`.
pub(crate) fn sub_len(b: &[u8], start: u64, len: u64) -> &[u8] {
    sub(b, start, start.saturating_add(len))
}

/// The bytes before the first zero byte, one char per byte (latin-1), as a filesystem entry's name is stored.
pub(crate) fn latin1_name(b: &[u8]) -> String {
    b.iter().take_while(|&&c| c != 0).map(|&c| char::from(c)).collect()
}
