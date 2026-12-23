//! Made-up inputs: a history, a DISA image with a SAVE filesystem, extdata DIFF files with a VSXE directory and a name
//! cache, built the way the console lays them out (the same builders tools/import-3ds.test.ts had). Made-up title ids only.
#![allow(dead_code)]

use playd_3ds::names::IDB_ENTRY;
use playd_3ds::sha256::sha256;
use playd_3ds::{Date, Event};

pub const SYS: u64 = u64::MAX;
pub const HOME_MENU: u64 = playd_3ds::history::HOME_MENU;
pub const GAME: u64 = 0x0004_0000_0001_2300;
pub const GAME2: u64 = 0x0004_0000_0004_5600;
pub const SETTINGS: u64 = 0x0004_0010_0002_2000;
pub const DS: u64 = 0x0004_8000_4142_4344;
pub const CAMERA: u64 = 0x0004_0030_0000_9d02;
pub const CART: u64 = 0x0004_0000_0007_8900;
pub const DSI: u64 = 0x0004_8004_4142_4344;

/// Minutes since 2000-01-01 for a local date and time.
pub fn at(d: &str, hm: &str) -> u32 {
    let (h, m) = hm.split_once(':').unwrap();
    Date::parse(d).unwrap().days() * 1440 + h.parse::<u32>().unwrap() * 60 + m.parse::<u32>().unwrap()
}

pub fn ev(tid: u64, d: &str, hm: &str, kind: u8) -> Event {
    Event {
        tid,
        minute: at(d, hm),
        kind,
    }
}

pub fn d(s: &str) -> Date {
    Date::parse(s).unwrap()
}

pub fn put32(b: &mut [u8], o: usize, v: u32) {
    b[o..o + 4].copy_from_slice(&v.to_le_bytes());
}

pub fn put64(b: &mut [u8], o: usize, v: u64) {
    b[o..o + 8].copy_from_slice(&v.to_le_bytes());
}

fn get32(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes(b[o..o + 4].try_into().unwrap())
}

fn put_str(b: &mut [u8], o: usize, s: &str) {
    b[o..o + s.len()].copy_from_slice(s.as_bytes());
}

/// UTF-16LE, cut at the end of the buffer.
fn put_utf16(b: &mut [u8], o: usize, s: &str) {
    for (i, u) in s.encode_utf16().enumerate() {
        if o + 2 * i + 2 > b.len() {
            break;
        }
        b[o + 2 * i..o + 2 * i + 2].copy_from_slice(&u.to_le_bytes());
    }
}

/// A `PlayHistory.dat` with room for `capacity` entries; garbage past the used ones, as on the console.
pub fn play_history(evs: &[Event], capacity: usize) -> Vec<u8> {
    let mut b = vec![0xee; 8 + capacity * 12];
    put32(&mut b, 0, 0);
    put32(&mut b, 4, evs.len() as u32);
    for (i, e) in evs.iter().enumerate() {
        b[8 + i * 12..20 + i * 12].copy_from_slice(&e.to_bytes());
    }
    b
}

pub const BS: usize = 0x200;

/// A SAVE (or VSXE) filesystem image. Data region blocks: 0 the directory table, 1 the file table, then each file; the
/// first file of three blocks or more is split into two chain nodes with a free block between. With `dir`, the files are
/// in that directory (index 2) instead of the root.
pub fn save_image(files: &[(&str, Vec<u8>)], magic: &str, dir: Option<&str>) -> Vec<u8> {
    let mut blocks: Vec<Vec<u8>> = vec![vec![0; BS], vec![0; BS]];
    let mut fat: Vec<(u32, u32)> = vec![(0, 0)];
    let set_fat = |fat: &mut Vec<(u32, u32)>, i: usize, u: usize, v: usize| {
        while fat.len() <= i + 1 {
            fat.push((0, 0));
        }
        fat[i + 1] = (u as u32, v as u32);
    };
    set_fat(&mut fat, 0, 0x8000_0000, 0);
    set_fat(&mut fat, 1, 0x8000_0000, 0);
    for (n, (name, data)) in files.iter().enumerate() {
        let count = data.len().div_ceil(BS).max(1);
        let first = blocks.len();
        let split = if n == 0 && count >= 3 { 2 } else { count };
        for i in 0..count {
            if i == split {
                blocks.push(vec![0xaa; BS]);
            }
            let mut blk = vec![0; BS];
            let s = &data[(i * BS).min(data.len())..((i + 1) * BS).min(data.len())];
            blk[..s.len()].copy_from_slice(s);
            blocks.push(blk);
        }
        let node1_end = first + split - 1;
        if split < count {
            let node2 = node1_end + 2;
            let node2_end = node2 + (count - split) - 1;
            set_fat(
                &mut fat,
                first,
                0x8000_0000,
                (if split > 1 { 0x8000_0000 } else { 0 }) | (node2 + 1),
            );
            if split > 1 {
                set_fat(&mut fat, first + 1, first + 1, node1_end + 1);
            }
            set_fat(
                &mut fat,
                node2,
                first + 1,
                if node2_end > node2 { 0x8000_0000 } else { 0 },
            );
            if node2_end > node2 {
                set_fat(&mut fat, node2 + 1, node2 + 1, node2_end + 1);
            }
        } else {
            set_fat(&mut fat, first, 0x8000_0000, if count > 1 { 0x8000_0000 } else { 0 });
            if count > 1 {
                set_fat(&mut fat, first + 1, first + 1, node1_end + 1);
            }
        }
        let e = &mut blocks[1][(n + 1) * 0x30..(n + 2) * 0x30];
        put32(e, 0, if dir.is_some() { 2 } else { 1 });
        put_str(e, 4, name);
        put32(e, 0x1c, first as u32);
        put64(e, 0x20, data.len() as u64);
    }
    put32(&mut blocks[0], 0x28, 0); // the root
    if let Some(dir) = dir {
        put32(&mut blocks[0], 0x50, 1); // directory 2, in the root
        put_str(&mut blocks[0], 0x54, dir);
    }
    let mut fat_bytes = vec![0; ((blocks.len() + 1) * 8).div_ceil(BS) * BS];
    for i in 0..=blocks.len() {
        let (u, v) = fat.get(i).copied().unwrap_or((0, 0));
        put32(&mut fat_bytes, i * 8, u);
        put32(&mut fat_bytes, i * 8 + 4, v);
    }
    let mut header = vec![0; BS];
    put_str(&mut header, 0, magic);
    put32(&mut header, 4, 0x40000);
    put64(&mut header, 8, 0x20);
    let (fat_offset, data_offset) = (BS, BS + fat_bytes.len());
    let f = &mut header[0x20..0x88];
    put32(f, 0x04, BS as u32);
    put64(f, 0x28, fat_offset as u64);
    put32(f, 0x30, blocks.len() as u32);
    put64(f, 0x38, data_offset as u64);
    put32(f, 0x40, blocks.len() as u32);
    put32(f, 0x48, 0);
    put32(f, 0x4c, 1);
    put32(f, 0x50, 4);
    put32(f, 0x58, 1);
    put32(f, 0x5c, 1);
    put32(f, 0x60, files.len() as u32 + 2);
    let mut out = header;
    out.extend_from_slice(&fat_bytes);
    for b in blocks {
        out.extend_from_slice(&b);
    }
    out
}

fn lvl(b: &mut [u8], o: usize, offset: usize, size: usize, log2: u32) {
    put64(b, o, offset as u64);
    put64(b, o + 8, size as u64);
    put32(b, o + 16, log2);
}

/// A partition (DPFS-mirrored levels with IVFC level 4 inside) and the DIFI/IVFC/DPFS descriptor that describes it.
/// Level 1 selects its second copy; odd level 3 blocks live in the second copy, and the stale copies hold wrong bits.
pub fn partition(lv4: &[u8]) -> (Vec<u8>, Vec<u8>) {
    const L3BS: usize = 0x200;
    let lv4_offset = 0x400;
    let lv3_size = (lv4_offset + lv4.len()).div_ceil(L3BS) * L3BS;
    let mut lv3 = vec![0x55; lv3_size];
    lv3[lv4_offset..lv4_offset + lv4.len()].copy_from_slice(lv4);
    let lv3_blocks = lv3_size / L3BS;
    let (lv2_size, lv2_block_size) = (lv3_blocks.div_ceil(32) * 4, 4);
    let mut lv2_bits = vec![0; lv2_size];
    for b in (1..lv3_blocks).step_by(2) {
        let w = get32(&lv2_bits, (b >> 5) * 4) | (1 << (31 - (b & 31)));
        put32(&mut lv2_bits, (b >> 5) * 4, w);
    }
    let (lv1_offset, lv2_offset, lv3_offset) = (0, 8, 0x200);
    let mut part = vec![0x33; lv3_offset + 2 * lv3_size];
    put32(&mut part, lv1_offset, 0);
    put32(&mut part, lv1_offset + 4, 0x8000_0000); // level 2 block 0 is in the second copy
    part[lv2_offset..lv2_offset + lv2_size].fill(0xff); // the stale copy of level 2: all wrong bits
    let mut b = 0;
    while b * lv2_block_size < lv2_size {
        let dst = lv2_offset + if b == 0 { lv2_size } else { 0 } + b * lv2_block_size;
        part[dst..dst + lv2_block_size].copy_from_slice(&lv2_bits[b * lv2_block_size..(b + 1) * lv2_block_size]);
        b += 1;
    }
    for b in 0..lv3_blocks {
        let dst = lv3_offset + if b % 2 == 1 { lv3_size } else { 0 } + b * L3BS;
        part[dst..dst + L3BS].copy_from_slice(&lv3[b * L3BS..(b + 1) * L3BS]);
    }
    let (mut difi, mut ivfc, mut dpfs) = (vec![0; 0x44], vec![0; 0x78], vec![0; 0x50]);
    put_str(&mut difi, 0, "DIFI\0\0\x01\0");
    put64(&mut difi, 0x08, 0x44);
    put64(&mut difi, 0x10, 0x78);
    put64(&mut difi, 0x18, 0xbc);
    put64(&mut difi, 0x20, 0x50);
    put64(&mut difi, 0x28, 0x10c);
    put64(&mut difi, 0x30, 0x20);
    difi[0x39] = 1;
    put_str(&mut ivfc, 0, "IVFC\0\0\x02\0");
    lvl(&mut ivfc, 0x10 + 3 * 0x18, lv4_offset, lv4.len(), 9);
    put_str(&mut dpfs, 0, "DPFS\0\0\x01\0");
    lvl(&mut dpfs, 0x08, lv1_offset, 4, 0);
    lvl(&mut dpfs, 0x20, lv2_offset, lv2_size, 2);
    lvl(&mut dpfs, 0x38, lv3_offset, lv3_size, 9);
    let mut parttable = difi;
    parttable.extend_from_slice(&ivfc);
    parttable.extend_from_slice(&dpfs);
    parttable.extend_from_slice(&[0; 0x20]);
    (parttable, part)
}

/// A DISA image with one partition holding `lv4`.
pub fn disa(lv4: &[u8]) -> Vec<u8> {
    let (parttable, part) = partition(lv4);
    let (table_offset, part_offset) = (0x200, 0x400);
    let mut file = vec![0; part_offset + part.len()];
    let h = &mut file[0x100..0x200];
    put_str(h, 0, "DISA\0\0\x04\0");
    put32(h, 0x08, 1);
    put64(h, 0x10, 0xdead);
    put64(h, 0x18, table_offset as u64);
    put64(h, 0x20, parttable.len() as u64);
    put64(h, 0x28, 0);
    put64(h, 0x30, parttable.len() as u64);
    put64(h, 0x48, part_offset as u64);
    put64(h, 0x50, part.len() as u64);
    h[0x68] = 0;
    h[0x6c..0x8c].copy_from_slice(&sha256(&parttable));
    file[table_offset..table_offset + parttable.len()].copy_from_slice(&parttable);
    file[part_offset..].copy_from_slice(&part);
    file
}

/// An extdata DIFF file: two partition table slots (the stale one first), the hash naming the current one.
pub fn diff(data: &[u8]) -> Vec<u8> {
    let (parttable, part) = partition(data);
    let (stale, current, part_offset) = (0x200, 0x400, 0x600);
    let mut file = vec![0; part_offset + part.len()];
    let h = &mut file[0x100..0x200];
    put_str(h, 0, "DIFF\0\0\x03\0");
    put64(h, 0x08, stale as u64);
    put64(h, 0x10, current as u64);
    put64(h, 0x18, parttable.len() as u64);
    put64(h, 0x20, part_offset as u64);
    put64(h, 0x28, part.len() as u64);
    h[0x34..0x54].copy_from_slice(&sha256(&parttable));
    file[stale..stale + parttable.len()].fill(0x77);
    file[current..current + parttable.len()].copy_from_slice(&parttable);
    file[part_offset..].copy_from_slice(&part);
    file
}

/// One title of a name cache: its id and, per SMDH language, (short name, long name).
pub type CacheTitle = (u64, Vec<(usize, &'static str, &'static str)>);

/// `idbt.dat` and `idb.dat` with `slots` slots for these titles.
pub fn name_cache(titles: &[CacheTitle], slots: usize) -> (Vec<u8>, Vec<u8>) {
    let mut idbt = vec![0; 8 + slots * 16];
    let mut idb = vec![0; slots * IDB_ENTRY];
    put32(&mut idbt, 0, titles.len() as u32);
    for (i, (tid, langs)) in titles.iter().enumerate() {
        put32(&mut idbt, 8 + i * 16, *tid as u32);
        put32(&mut idbt, 12 + i * 16, (tid >> 32) as u32);
        for &(lang, short, long) in langs {
            let o = i * IDB_ENTRY + 0x20 + lang * 0x200;
            put_utf16(&mut idb[..o + 0x200], o, short);
            put_utf16(&mut idb[..o + 0x200], o + 0x80, long);
            put_utf16(&mut idb[..o + 0x200], o + 0x180, "Publisher");
        }
    }
    (idbt, idb)
}

/// The test cache: English wins over Japanese; a DS long name ends with its publisher; no English takes the first
/// language that has a name; no long name takes the short one; a title seen again takes the later slot.
pub fn cache() -> Vec<CacheTitle> {
    vec![
        (
            GAME,
            vec![(0, "ゲーム", "ゲーム"), (1, "Example", "The Example\nHunter 3D")],
        ),
        (DS, vec![(1, "", "Example DS\nVersion\nPublisher")]),
        (DSI, vec![(2, "", "Exemple\nÉditeur")]),
        (CART, vec![(1, "Short Only", "")]),
        (GAME2, vec![(1, "Old", "Old Name")]),
        (GAME2, vec![(1, "New", "New Name")]),
    ]
}

/// The f000000b extdata folder for a name cache: `00000000/00000001` the VSXE directory, `00000003` idb.dat,
/// `00000004` idbt.dat (and an `icon` as file 2), plus a Quota.dat beside `00000000`.
pub fn extdata_folder(dir: &std::path::Path, idbt: &[u8], idb: &[u8]) {
    let vsxe = vsxe();
    std::fs::create_dir_all(dir.join("00000000")).unwrap();
    std::fs::write(dir.join("Quota.dat"), b"").unwrap();
    std::fs::write(dir.join("00000000/00000001"), diff(&vsxe)).unwrap();
    std::fs::write(dir.join("00000000/00000003"), diff(idb)).unwrap();
    std::fs::write(dir.join("00000000/00000004"), diff(idbt)).unwrap();
}

/// The VSXE directory of the test extdata: `/user/icon`, `/user/idb.dat`, `/user/idbt.dat` (files 2, 3, 4).
pub fn vsxe() -> Vec<u8> {
    save_image(
        &[("icon", vec![0]), ("idb.dat", vec![]), ("idbt.dat", vec![])],
        "VSXE",
        Some("user"),
    )
}

/// The sample day: a game played 18:00 to 19:30, suspended under the HOME Menu for ten minutes, then to 20:00; power
/// off the next morning.
pub fn sample() -> Vec<Event> {
    vec![
        ev(HOME_MENU, "2013-10-14", "18:00", 2),
        ev(HOME_MENU, "2013-10-14", "18:00", 7),
        ev(GAME, "2013-10-14", "18:00", 0),
        ev(GAME, "2013-10-14", "19:30", 5),
        ev(HOME_MENU, "2013-10-14", "19:30", 6),
        ev(HOME_MENU, "2013-10-14", "19:40", 7),
        ev(GAME, "2013-10-14", "19:40", 4),
        ev(GAME, "2013-10-14", "20:00", 1),
        ev(SYS, "2013-10-15", "09:00", 10),
    ]
}

/// A fresh scratch folder under the target directory.
pub fn scratch(name: &str) -> std::path::PathBuf {
    let dir = std::path::Path::new(env!("CARGO_TARGET_TMPDIR")).join(name);
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
}
