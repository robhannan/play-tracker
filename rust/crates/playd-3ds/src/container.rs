//! The containers the console keeps its saves and extdata in, read with no keys: NAND saves and extdata carry no
//! encryption of their own once GodMode9 has decrypted the NAND (and the console's own archive API gives the plain files).
//!
//! A DISA save image (the PTM save, `sysdata/00010022`) → its active partition table → DIFI/IVFC/DPFS descriptors →
//! DPFS level 3 (the active copy of each block) → IVFC level 4 → a SAVE filesystem (FAT-chained blocks) →
//! `/PlayHistory.dat`. An extdata DIFF file holds the same partition; extdata file `00000001` is a VSXE filesystem (the
//! SAVE filesystem's tables) naming the other DIFF files.

use std::collections::BTreeMap;

use crate::read::{TRUNCATED, latin1_name, sub, sub_len, u8_at, u32_at, u64_at};
use crate::sha256::sha256;
use crate::{Result, bad};

const DISA: &[u8] = b"DISA\0\0\x04\0";
const DIFF: &[u8] = b"DIFF\0\0\x03\0";
const DIFI: &[u8] = b"DIFI\0\0\x01\0";
const IVFC: &[u8] = b"IVFC\0\0\x02\0";
const DPFS: &[u8] = b"DPFS\0\0\x01\0";

/// The data (IVFC level 4) of each partition of a DISA image: one or two.
pub fn disa_partitions(file: &[u8]) -> Result<Vec<Vec<u8>>> {
    if file.len() < 0x200 || &file[0x100..0x108] != DISA {
        return bad("not a DISA save image");
    }
    let h = &file[0x100..0x200];
    let count = u32_at(h, 0x08)?;
    let table = if h[0x68] == 0 {
        u64_at(h, 0x18)?
    } else {
        u64_at(h, 0x10)?
    };
    let parttable = sub_len(file, table, u64_at(h, 0x20)?);
    if sha256(parttable) != h[0x6c..0x8c] {
        return bad("the save's partition table is corrupt");
    }
    let desc = |o: u64| -> Result<&[u8]> { Ok(sub_len(parttable, u64_at(h, o)?, u64_at(h, o + 8)?)) };
    let mut out = vec![partition(file, desc(0x28)?, u64_at(h, 0x48)?, u64_at(h, 0x50)?)?];
    if count == 2 {
        out.push(partition(file, desc(0x38)?, u64_at(h, 0x58)?, u64_at(h, 0x60)?)?);
    }
    Ok(out)
}

/// The data inside an extdata DIFF file.
pub fn diff_data(file: &[u8]) -> Result<Vec<u8>> {
    if file.len() < 0x200 || &file[0x100..0x108] != DIFF {
        return bad("not a DIFF extdata file");
    }
    let h = &file[0x100..0x200];
    let size = u64_at(h, 0x18)?;
    let hash = &h[0x34..0x54];
    for o in [u64_at(h, 0x10)?, u64_at(h, 0x08)?] {
        let table = sub_len(file, o, size);
        if sha256(table) == hash {
            return partition(file, table, u64_at(h, 0x20)?, u64_at(h, 0x28)?);
        }
    }
    bad("the extdata file's partition table is corrupt")
}

struct Level {
    offset: u64,
    size: u64,
    block_size: u64,
}

fn level(d: &[u8], o: u64) -> Result<Level> {
    let log2 = u32_at(d, o + 16)?;
    if log2 >= 32 {
        return bad(TRUNCATED);
    }
    Ok(Level {
        offset: u64_at(d, o)?,
        size: u64_at(d, o + 8)?,
        block_size: 1 << log2,
    })
}

/// Bit `i` of a DPFS bitmap (32-bit little-endian words, most significant bit first).
fn bit(words: &[u8], i: u64) -> Result<bool> {
    Ok((u32_at(words, (i >> 5) * 4)? >> (31 - (i & 31))) & 1 == 1)
}

/// A DPFS level: each block from the copy its bit in the level above names.
fn current_copy(part: &[u8], lv: &Level, bits: &[u8]) -> Result<Vec<u8>> {
    // Both copies lie inside the partition, so a size beyond it is a damaged descriptor (and not worth the memory).
    if lv.size > part.len() as u64 {
        return bad(TRUNCATED);
    }
    let mut out = vec![0u8; lv.size as usize];
    let mut b = 0u64;
    while b * lv.block_size < lv.size {
        let at = b * lv.block_size;
        let src = lv
            .offset
            .saturating_add(if bit(bits, b)? { lv.size } else { 0 })
            .saturating_add(at);
        let s = sub_len(part, src, lv.block_size.min(lv.size - at));
        out[at as usize..at as usize + s.len()].copy_from_slice(s);
        b += 1;
    }
    Ok(out)
}

/// A partition's data (IVFC level 4), from its DIFI/IVFC/DPFS descriptor and where it lies in the file.
fn partition(file: &[u8], desc: &[u8], offset: u64, size: u64) -> Result<Vec<u8>> {
    let part = sub_len(file, offset, size);
    if desc.get(..8) != Some(DIFI) {
        return bad("the container has no DIFI descriptor");
    }
    let ivfc = sub_len(desc, u64_at(desc, 0x08)?, u64_at(desc, 0x10)?);
    let dpfs = sub_len(desc, u64_at(desc, 0x18)?, u64_at(desc, 0x20)?);
    if ivfc.get(..8) != Some(IVFC) || dpfs.get(..8) != Some(DPFS) {
        return bad("the container's descriptors are not IVFC/DPFS");
    }
    let external_lv4 = u8_at(desc, 0x38)? != 0;
    let lv1_selector = u8_at(desc, 0x39)? != 0;
    let external_offset = u64_at(desc, 0x3c)?;
    let (lv1, lv2, lv3) = (level(dpfs, 0x08)?, level(dpfs, 0x20)?, level(dpfs, 0x38)?);
    let lv4 = level(ivfc, 0x10 + 3 * 0x18)?;
    // DPFS: every level is stored twice; a bit in the level above says which copy of each block is current.
    let lv1_start = lv1.offset.saturating_add(if lv1_selector { lv1.size } else { 0 });
    let lv1_bits = sub_len(part, lv1_start, lv1.size);
    let lv2_data = current_copy(part, &lv2, lv1_bits)?;
    let lv3_data = current_copy(part, &lv3, &lv2_data)?;
    Ok(if external_lv4 {
        sub_len(part, external_offset, lv4.size)
    } else {
        sub_len(&lv3_data, lv4.offset, lv4.size)
    }
    .to_vec())
}

/// A filesystem entry: its path, file-table index, first block and size.
struct FsEntry {
    path: String,
    index: u32,
    first: u32,
    size: u64,
}

/// A SAVE or VSXE filesystem: the file table and the block reader.
struct Fs<'a> {
    a: &'a [u8],
    data: &'a [u8],
    block_size: u64,
    fat_offset: u64,
    fat_count: u64,
}

impl Fs<'_> {
    fn fat(&self, i: u64) -> Result<u32> {
        u32_at(
            self.a,
            self.fat_offset.saturating_add(i.saturating_mul(8)).saturating_add(4),
        )
    }

    /// The blocks of the chain starting at `first`, cut to `size`.
    fn chain(&self, first: u32, size: Option<u64>) -> Result<Vec<u8>> {
        let mut out = Vec::new();
        let (mut block, mut guard) = (u64::from(first), 0u64);
        loop {
            guard += 1;
            if block >= self.fat_count || guard > self.fat_count {
                return bad("the container's block chain is broken");
            }
            let v = self.fat(block + 1)?;
            // A node of more than one block: the next entry holds its last block (+1).
            let end = if v & 0x8000_0000 != 0 {
                i64::from(self.fat(block + 2)? & 0x7fff_ffff) - 1
            } else {
                block as i64
            };
            let stop = if end < 0 {
                0
            } else {
                (end as u64 + 1).saturating_mul(self.block_size)
            };
            out.extend_from_slice(sub(self.data, block.saturating_mul(self.block_size), stop));
            let next = v & 0x7fff_ffff;
            if next == 0 {
                break;
            }
            block = u64::from(next) - 1;
        }
        if let Some(s) = size {
            out.truncate(usize::try_from(s).unwrap_or(usize::MAX));
        }
        Ok(out)
    }
}

/// The file table of a SAVE or VSXE filesystem and its block reader. `b` is a SAVE's second partition, which holds the
/// data region when there is one (its tables are then in `a`, at the offsets given).
fn fs<'a>(a: &'a [u8], b: Option<&'a [u8]>, magic: &str) -> Result<(Vec<FsEntry>, Fs<'a>)> {
    if a.get(..4) != Some(magic.as_bytes()) {
        return bad(format!("the container has no {magic} filesystem"));
    }
    let f = sub_len(a, u64_at(a, 8)?, 0x68);
    let block_size = u64::from(u32_at(f, 0x04)?);
    let data = match b {
        Some(b) => b,
        None => {
            let start = u64_at(f, 0x38)?;
            sub_len(a, start, u64::from(u32_at(f, 0x40)?) * block_size)
        }
    };
    let fs = Fs {
        a,
        data,
        block_size,
        fat_offset: u64_at(f, 0x28)?,
        fat_count: u64::from(u32_at(f, 0x30)?),
    };
    let table = |o: u64| -> Result<Vec<u8>> {
        match b {
            Some(_) => Ok(sub(a, u64_at(f, o)?, u64::MAX).to_vec()),
            None => fs.chain(u32_at(f, o)?, None),
        }
    };
    let (dirs, files, max_files) = (table(0x48)?, table(0x58)?, u64::from(u32_at(f, 0x60)?));
    let mut entries = Vec::new();
    let mut i = 1u64;
    while i <= max_files + 1 && (i + 1) * 0x30 <= files.len() as u64 {
        let e = &files[i as usize * 0x30..(i as usize + 1) * 0x30];
        let name = latin1_name(&e[4..20]);
        if !name.is_empty() {
            let path = format!("{}/{name}", dir_name(&dirs, u32_at(e, 0)?, 0)?);
            entries.push(FsEntry {
                path,
                index: i as u32,
                first: u32_at(e, 0x1c)?,
                size: u64_at(e, 0x20)?,
            });
        }
        i += 1;
    }
    Ok((entries, fs))
}

/// The path of directory `i` (1 is the root).
fn dir_name(dirs: &[u8], i: u32, depth: u32) -> Result<String> {
    if i <= 1 || depth > 64 {
        return Ok(String::new());
    }
    let e = sub_len(dirs, u64::from(i) * 0x28, 0x28);
    let parent = u32_at(e, 0)?;
    Ok(format!(
        "{}/{}",
        dir_name(dirs, parent, depth + 1)?,
        latin1_name(sub(e, 4, 20))
    ))
}

/// The files of a SAVE filesystem, by path. `b` is the second partition, which holds the data region when there is one.
pub fn save_files(a: &[u8], b: Option<&[u8]>) -> Result<BTreeMap<String, Vec<u8>>> {
    let (entries, fs) = fs(a, b, "SAVE")?;
    let mut out = BTreeMap::new();
    for e in entries {
        let data = if e.size == 0 || e.first == 0x8000_0000 {
            Vec::new()
        } else {
            fs.chain(e.first, Some(e.size))?
        };
        out.insert(e.path, data);
    }
    Ok(out)
}

/// The files of an extdata VSXE filesystem (the data of its DIFF file `00000001`), by path: the number of the DIFF file
/// holding each (its file-table index + 1).
pub fn extdata_files(vsxe: &[u8]) -> Result<BTreeMap<String, u32>> {
    Ok(fs(vsxe, None, "VSXE")?
        .0
        .into_iter()
        .map(|e| (e.path, e.index + 1))
        .collect())
}

/// `PlayHistory.dat` from a file that is either the PTM save container or `PlayHistory.dat` itself.
pub fn play_history_file(file: &[u8]) -> Result<std::borrow::Cow<'_, [u8]>> {
    if file.len() >= 0x108 && &file[0x100..0x104] == b"DISA" {
        let parts = disa_partitions(file)?;
        let mut files = save_files(&parts[0], parts.get(1).map(Vec::as_slice))?;
        return match files.remove("/PlayHistory.dat") {
            Some(ph) => Ok(ph.into()),
            None => bad("the save has no PlayHistory.dat (is it sysdata/00010022?)"),
        };
    }
    Ok(file.into())
}
