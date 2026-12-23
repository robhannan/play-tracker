//! The real [`System`]: thin calls into libctru (through ctru-sys), each with a clear error.
//!
//! What each call needs from the RSF and what can only be confirmed on the console is in `README.md`.
//!
//! - Play history: the `ptm:play` service (GetPlayHistoryStart 0x08080000, GetPlayHistoryLength 0x08090000,
//!   GetPlayHistory 0x08070082 with a write buffer), the same 12-byte events as `PlayHistory.dat`. Fallback: the PTM
//!   system save `00010022` read as a file through FS.
//! - Name cache: NAND shared extdata `0x00048000_F000000B` (`ARCHIVE_SHARED_EXTDATA`), files `/user/idbt.dat` and
//!   `/user/idb.dat`; FS unwraps the DIFF containers and VSXE directory.
//! - State: the app's own save data (`ARCHIVE_SAVEDATA`), file `/playd.state`, committed after each write. Only when
//!   installed as a CIA: a `.3dsx` runs under another title, so it keeps its state in memory instead.
//! - HTTP: `http:C` (httpc), plain http with timeouts. Wi-Fi: `ac:u`. Clock: `osGetTime()`.

use std::ffi::CString;
use std::ptr;

use ctru::services::ac::{Ac, NetworkStatus};
use ctru_sys as c;

use crate::clock::Now;
use crate::flow::{History, NameCache, SysError, System, Wifi};

/// Capacity of the PTM play history ring (`PTM_MAX_PLAY_EVENTS`, 73,000 events).
const RING: i32 = 0x11D28;
/// Events per `GetPlayHistory` call (24 KiB of buffer).
const CHUNK: i32 = 2048;

const NAND: u32 = 0; // MEDIATYPE_NAND
const PTM_SAVE_ID: u32 = 0x0001_0022;
const NAME_CACHE_LOW: u32 = 0xF000_000B;
const NAME_CACHE_HIGH: u32 = 0x0004_8000;
const STATE_FILE: &str = "/playd.state";
/// A save that was never formatted, as a fresh install opens it: 0xC8A04554 in Azahar, 0xC8A04555 on a real 3DS
/// (FS, invalid state, description 340/341).
const NOT_FORMATTED: [u32; 2] = [0xC8A0_4554, 0xC8A0_4555];

const CONNECT_TIMEOUT_NS: u64 = 15_000_000_000;
const READ_TIMEOUT_NS: u64 = 15_000_000_000;
const MAX_REPLY: usize = 64 * 1024;
/// http:C's shared memory, where a request body goes. With none (`httpcInit(0)`) a real 3DS refuses every body
/// (0xD8A0A003 at httpcAddPostDataRaw, WP17 S4); Azahar doesn't use it. A batch of 200 days is about 60 KB.
const HTTP_BODY_MAX: usize = 256 * 1024;

fn check(what: &str, rc: c::Result) -> Result<(), SysError> {
    if rc < 0 {
        Err(SysError::code(what, rc as u32))
    } else {
        Ok(())
    }
}

pub struct CtrSystem {
    ac: Option<Ac>,
    /// True when started as a `.3dsx` from the Homebrew Launcher.
    pub homebrew: bool,
    /// The `.3dsx` keeps its state here: ARCHIVE_SAVEDATA would be another title's save.
    memory_state: Option<Vec<u8>>,
}

impl CtrSystem {
    pub fn new() -> CtrSystem {
        // SAFETY: plain libctru calls; fsInit is reference-counted (the runtime has already opened fs:USER).
        let homebrew = unsafe { c::envIsHomebrew() };
        let _ = unsafe { c::fsInit() };
        CtrSystem {
            ac: Ac::new().ok(),
            homebrew,
            memory_state: None,
        }
    }

    fn history_from_ptm(&mut self) -> Result<History, SysError> {
        let ptm = PtmPlay::open()?;
        let start = ptm.history_start()?;
        let size = ptm.history_length()?;
        if !(0..=RING).contains(&size) || !(0..RING).contains(&start) {
            return Err(SysError::new(format!("ptm:play gave start {start}, length {size}")));
        }
        let mut entries = vec![0u8; size as usize * History::ENTRY_LEN];
        let mut notes = Vec::new();
        let mut done = 0i32;
        while done < size {
            let index = (start + done) % RING;
            // Never cross the end of the ring in one call.
            let count = CHUNK.min(size - done).min(RING - index);
            let at = done as usize * History::ENTRY_LEN;
            let end = ptm.history(index, &mut entries[at..at + count as usize * History::ENTRY_LEN])?;
            let expected = (index + count) % RING;
            if end != expected && notes.len() < 3 {
                notes.push(format!("end {end} after {index}+{count}"));
            }
            done += count;
        }
        let via = if notes.is_empty() {
            format!("ptm:play (start {start})")
        } else {
            format!("ptm:play (start {start}; {})", notes.join(", "))
        };
        Ok(History { entries, via })
    }

    /// Fallback: `PlayHistory.dat` in the PTM system save (header: u32 start, u32 count; then the ring).
    fn history_from_save(&mut self) -> Result<History, SysError> {
        let path = [NAND, PTM_SAVE_ID];
        let file = read_archive_file(c::ARCHIVE_SYSTEM_SAVEDATA2, &path, "/PlayHistory.dat")
            .or_else(|_| read_archive_file(c::ARCHIVE_SYSTEM_SAVEDATA, &path, "/PlayHistory.dat"))?;
        let word = |i: usize| {
            file.get(i * 4..i * 4 + 4)
                .map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
        };
        let (Some(start), Some(count)) = (word(0), word(1)) else {
            return Err(SysError::new("PlayHistory.dat is too short"));
        };
        let ring = &file[8..];
        let capacity = (ring.len() / History::ENTRY_LEN) as u32;
        if count > capacity || start >= capacity.max(1) {
            return Err(SysError::new(format!(
                "PlayHistory.dat: start {start}, count {count}, room {capacity}"
            )));
        }
        let mut entries = Vec::with_capacity(count as usize * History::ENTRY_LEN);
        for i in 0..count {
            let at = ((start + i) % capacity) as usize * History::ENTRY_LEN;
            entries.extend_from_slice(&ring[at..at + History::ENTRY_LEN]);
        }
        Ok(History {
            entries,
            via: format!("the PTM save (start {start})"),
        })
    }

    fn open_own_save() -> Result<c::FS_Archive, SysError> {
        let mut archive: c::FS_Archive = 0;
        // SAFETY: an empty path; the archive handle is closed by the caller.
        unsafe {
            let first = c::FSUSER_OpenArchive(&mut archive, c::ARCHIVE_SAVEDATA, empty_path());
            if first >= 0 {
                return Ok(archive);
            }
            // A fresh install has no save yet ("not formatted", [`NOT_FORMATTED`]): format it (256 KiB, the RSF's
            // SaveDataSize) and open again. Any other failure is reported, never answered by formatting.
            if !NOT_FORMATTED.contains(&(first as u32)) {
                return Err(SysError::code("open the app's save data", first as u32));
            }
            let formatted = c::FSUSER_FormatSaveData(c::ARCHIVE_SAVEDATA, empty_path(), 0x200, 10, 10, 11, 11, true);
            if formatted < 0 {
                return Err(SysError::code(
                    format!("open the app's save data (open: 0x{:08X}; format)", first as u32),
                    formatted as u32,
                ));
            }
            check(
                "open the app's save data after formatting it",
                c::FSUSER_OpenArchive(&mut archive, c::ARCHIVE_SAVEDATA, empty_path()),
            )?;
            Ok(archive)
        }
    }
}

impl System for CtrSystem {
    fn history(&mut self) -> Result<History, SysError> {
        match self.history_from_ptm() {
            Ok(h) => Ok(h),
            Err(ptm) => self
                .history_from_save()
                .map(|mut h| {
                    h.via = format!("{} after ptm:play failed: {ptm}", h.via);
                    h
                })
                .map_err(|save| SysError::new(format!("ptm:play: {ptm}; PTM save: {save}"))),
        }
    }

    fn name_cache(&mut self) -> Result<NameCache, SysError> {
        let path = [NAND, NAME_CACHE_LOW, NAME_CACHE_HIGH];
        let read = |file: &str| read_archive_file(c::ARCHIVE_SHARED_EXTDATA, &path, file);
        let idbt = read("/user/idbt.dat").or_else(|first| read("/idbt.dat").map_err(|_| first))?;
        let idb = read("/user/idb.dat").or_else(|first| read("/idb.dat").map_err(|_| first))?;
        Ok(NameCache { idbt, idb })
    }

    fn load_state(&mut self) -> Result<Option<Vec<u8>>, SysError> {
        if self.homebrew {
            return Ok(self.memory_state.clone());
        }
        let archive = Self::open_own_save()?;
        let result = read_file(archive, STATE_FILE);
        // SAFETY: closing the handle opened above.
        let _ = unsafe { c::FSUSER_CloseArchive(archive) };
        match result {
            Ok(bytes) => Ok(Some(bytes)),
            Err(e) if e.code.is_some_and(is_not_found) => Ok(None),
            Err(e) => Err(e),
        }
    }

    fn save_state(&mut self, bytes: &[u8]) -> Result<(), SysError> {
        if self.homebrew {
            self.memory_state = Some(bytes.to_vec());
            return Ok(());
        }
        let archive = Self::open_own_save()?;
        let result = write_file(archive, STATE_FILE, bytes).and_then(|()| {
            // SAFETY: no input or output buffers for this action.
            check("commit the save data", unsafe {
                c::FSUSER_ControlArchive(
                    archive,
                    c::ARCHIVE_ACTION_COMMIT_SAVE_DATA,
                    ptr::null_mut(),
                    0,
                    ptr::null_mut(),
                    0,
                )
            })
        });
        // SAFETY: closing the handle opened above.
        let _ = unsafe { c::FSUSER_CloseArchive(archive) };
        result
    }

    fn post(&mut self, url: &str, token: Option<&str>, body: &[u8]) -> Result<(u16, Vec<u8>), SysError> {
        http_request(url, token, Some(body))
    }

    fn get(&mut self, url: &str) -> Result<(u16, Vec<u8>), SysError> {
        http_request(url, None, None)
    }

    fn now(&self) -> Now {
        // SAFETY: reads the shared-page clock.
        Now::from_ms_since_1900(unsafe { c::osGetTime() })
    }

    fn wifi(&self) -> Result<Wifi, SysError> {
        let ac = self.ac.as_ref().ok_or_else(|| SysError::new("ac:u isn't open"))?;
        match ac.wifi_status() {
            Ok(NetworkStatus::None) => Ok(Wifi::Off),
            Ok(NetworkStatus::Idle) => Ok(Wifi::NotConnected),
            Ok(_) => Ok(Wifi::Connected),
            Err(e) => Err(SysError::new(format!("ACU_GetStatus: {e}"))),
        }
    }
}

/// A session with `ptm:play`, the Activity Log's service. libctru 2.7.1 has wrappers (`PTMPLAYS_*`), but its
/// `ptmPlaysInit` asks for "ptm:plays", one character longer than a service name can be (8), so the session and the
/// three commands are done here by hand with the same command headers.
struct PtmPlay(c::Handle);

impl PtmPlay {
    fn open() -> Result<PtmPlay, SysError> {
        let mut handle: c::Handle = 0;
        // SAFETY: a NUL-terminated name and an out-handle.
        check("open ptm:play", unsafe {
            c::srvGetServiceHandle(&mut handle, c"ptm:play".as_ptr())
        })?;
        Ok(PtmPlay(handle))
    }

    /// Sends the command already in the thread's command buffer; returns the buffer for the reply.
    ///
    /// SAFETY: the caller has written a valid request (and any buffer it maps outlives the call).
    unsafe fn send(&self, what: &str) -> Result<*mut u32, SysError> {
        unsafe {
            let cmd = c::getThreadCommandBuffer();
            check(what, c::svcSendSyncRequest(self.0))?;
            check(what, *cmd.add(1) as c::Result)?;
            Ok(cmd)
        }
    }

    /// GetPlayHistoryStart (0x0808): the ring index of the oldest event.
    fn history_start(&self) -> Result<i32, SysError> {
        // SAFETY: a request with no parameters; the reply is [header, result, start].
        unsafe {
            *c::getThreadCommandBuffer() = 0x0808_0000;
            let cmd = self.send("ptm:play GetPlayHistoryStart (0x0808)")?;
            Ok(*cmd.add(2) as i32)
        }
    }

    /// GetPlayHistoryLength (0x0809): the number of events in the ring.
    fn history_length(&self) -> Result<i32, SysError> {
        // SAFETY: as above.
        unsafe {
            *c::getThreadCommandBuffer() = 0x0809_0000;
            let cmd = self.send("ptm:play GetPlayHistoryLength (0x0809)")?;
            Ok(*cmd.add(2) as i32)
        }
    }

    /// GetPlayHistory (0x0807): `out.len() / 12` events from ring index `start` into `out`; returns the end index.
    fn history(&self, start: i32, out: &mut [u8]) -> Result<i32, SysError> {
        let count = (out.len() / History::ENTRY_LEN) as u32;
        // SAFETY: [header, start, count, write-buffer descriptor, pointer]; `out` outlives the call and is the size the
        // descriptor names. The reply is [header, result, end index].
        unsafe {
            let cmd = c::getThreadCommandBuffer();
            *cmd = 0x0807_0082;
            *cmd.add(1) = start as u32;
            *cmd.add(2) = count;
            *cmd.add(3) = ((count * History::ENTRY_LEN as u32) << 4) | 0xC; // IPC_Desc_Buffer(size, IPC_BUFFER_W)
            *cmd.add(4) = out.as_mut_ptr() as u32;
            let cmd = self.send("ptm:play GetPlayHistory (0x0807)")?;
            Ok(*cmd.add(2) as i32)
        }
    }
}

impl Drop for PtmPlay {
    fn drop(&mut self) {
        // SAFETY: the handle came from srvGetServiceHandle.
        let _ = unsafe { c::svcCloseHandle(self.0) };
    }
}

/// FS "not found" results (file or path), which mean "no state yet" for the save.
fn is_not_found(code: u32) -> bool {
    matches!(code & 0x3FF, 0x78 | 0x70 | 0x71 | 0x2BC..=0x2BE)
}

fn empty_path() -> c::FS_Path {
    c::FS_Path {
        type_: c::PATH_EMPTY,
        size: 1,
        data: c"".as_ptr().cast(),
    }
}

/// An ASCII path; the CString must outlive the FS_Path.
fn ascii_path(s: &CString) -> c::FS_Path {
    c::FS_Path {
        type_: c::PATH_ASCII,
        size: s.as_bytes_with_nul().len() as u32,
        data: s.as_ptr().cast(),
    }
}

fn read_archive_file(id: c::FS_ArchiveID, binary: &[u32], file: &str) -> Result<Vec<u8>, SysError> {
    let path = c::FS_Path {
        type_: c::PATH_BINARY,
        size: (binary.len() * 4) as u32,
        data: binary.as_ptr().cast(),
    };
    let mut archive: c::FS_Archive = 0;
    // SAFETY: `binary` outlives the call; the archive is closed below.
    check(&format!("open archive 0x{id:X}"), unsafe {
        c::FSUSER_OpenArchive(&mut archive, id, path)
    })?;
    let result = read_file(archive, file);
    let _ = unsafe { c::FSUSER_CloseArchive(archive) };
    result
}

fn read_file(archive: c::FS_Archive, file: &str) -> Result<Vec<u8>, SysError> {
    let name = CString::new(file).map_err(|_| SysError::new("bad file name"))?;
    let mut handle: c::Handle = 0;
    // SAFETY: `name` outlives the calls, the buffer holds `size` bytes, and the handle is closed.
    unsafe {
        check(
            &format!("open {file}"),
            c::FSUSER_OpenFile(&mut handle, archive, ascii_path(&name), c::FS_OPEN_READ as u32, 0),
        )?;
        let result = (|| {
            let mut size = 0u64;
            check(&format!("size of {file}"), c::FSFILE_GetSize(handle, &mut size))?;
            if size > 16 * 1024 * 1024 {
                return Err(SysError::new(format!("{file} is {size} bytes")));
            }
            let mut buf = vec![0u8; size as usize];
            let mut done = 0usize;
            while done < buf.len() {
                let mut read = 0u32;
                check(
                    &format!("read {file}"),
                    c::FSFILE_Read(
                        handle,
                        &mut read,
                        done as u64,
                        buf[done..].as_mut_ptr().cast(),
                        (buf.len() - done) as u32,
                    ),
                )?;
                if read == 0 {
                    return Err(SysError::new(format!("{file} ended after {done} of {size} bytes")));
                }
                done += read as usize;
            }
            Ok(buf)
        })();
        let _ = c::FSFILE_Close(handle);
        result
    }
}

fn write_file(archive: c::FS_Archive, file: &str, bytes: &[u8]) -> Result<(), SysError> {
    let name = CString::new(file).map_err(|_| SysError::new("bad file name"))?;
    let mut handle: c::Handle = 0;
    // SAFETY: `name` and `bytes` outlive the calls; the handle is closed.
    unsafe {
        check(
            &format!("create {file}"),
            c::FSUSER_OpenFile(
                &mut handle,
                archive,
                ascii_path(&name),
                (c::FS_OPEN_WRITE | c::FS_OPEN_CREATE) as u32,
                0,
            ),
        )?;
        let result = (|| {
            check(&format!("resize {file}"), c::FSFILE_SetSize(handle, bytes.len() as u64))?;
            let mut written = 0u32;
            check(
                &format!("write {file}"),
                c::FSFILE_Write(
                    handle,
                    &mut written,
                    0,
                    bytes.as_ptr().cast(),
                    bytes.len() as u32,
                    c::FS_WRITE_FLUSH as u32,
                ),
            )?;
            if written as usize != bytes.len() {
                return Err(SysError::new(format!("wrote {written} of {} bytes", bytes.len())));
            }
            Ok(())
        })();
        let _ = c::FSFILE_Close(handle);
        result
    }
}

/// Plain HTTP through httpc: a POST of a JSON body, or a GET when there is none; optional bearer token, 15 s to the
/// status line and per read.
fn http_request(url: &str, token: Option<&str>, body: Option<&[u8]>) -> Result<(u16, Vec<u8>), SysError> {
    let method = if body.is_some() {
        c::HTTPC_METHOD_POST
    } else {
        c::HTTPC_METHOD_GET
    };
    let body = body.unwrap_or_default();
    let url_c = CString::new(url).map_err(|_| SysError::new("bad URL"))?;
    let auth = token
        .map(|t| CString::new(format!("Bearer {t}")))
        .transpose()
        .map_err(|_| SysError::new("bad token"))?;
    if body.len() > HTTP_BODY_MAX {
        return Err(SysError::new(format!(
            "the request is {} bytes, more than the {HTTP_BODY_MAX} http:C was opened with",
            body.len()
        )));
    }
    // httpcAddPostDataRaw takes a u32 pointer: give it an aligned copy.
    let mut words = vec![0u32; body.len().div_ceil(4)];
    // SAFETY: `words` has room for `body`.
    unsafe { ptr::copy_nonoverlapping(body.as_ptr(), words.as_mut_ptr().cast::<u8>(), body.len()) };

    // SAFETY: every pointer passed lives until httpcCloseContext; the context is closed on every path.
    unsafe {
        check("open http:C", c::httpcInit(HTTP_BODY_MAX as u32))?;
        let mut ctx: c::httpcContext = std::mem::zeroed();
        let opened = c::httpcOpenContext(&mut ctx, method, url_c.as_ptr(), 0);
        if opened < 0 {
            c::httpcExit();
            return Err(SysError::code(format!("open a request to {url}"), opened as u32));
        }
        let result = (|| {
            check(
                "keep-alive off",
                c::httpcSetKeepAlive(&mut ctx, c::HTTPC_KEEPALIVE_DISABLED),
            )?;
            check(
                "header",
                c::httpcAddRequestHeaderField(&mut ctx, c"User-Agent".as_ptr(), c"playd-3ds/0.1".as_ptr()),
            )?;
            if method == c::HTTPC_METHOD_POST {
                check(
                    "header",
                    c::httpcAddRequestHeaderField(&mut ctx, c"Content-Type".as_ptr(), c"application/json".as_ptr()),
                )?;
                check(
                    "body",
                    c::httpcAddPostDataRaw(&mut ctx, words.as_ptr(), body.len() as u32),
                )?;
            }
            if let Some(auth) = &auth {
                check(
                    "header",
                    c::httpcAddRequestHeaderField(&mut ctx, c"Authorization".as_ptr(), auth.as_ptr()),
                )?;
            }
            check("send the request", c::httpcBeginRequest(&mut ctx))?;
            let mut status = 0u32;
            let rc = c::httpcGetResponseStatusCodeTimeout(&mut ctx, &mut status, CONNECT_TIMEOUT_NS);
            if rc as u32 == c::HTTPC_RESULTCODE_TIMEDOUT {
                return Err(SysError::new(
                    "no answer within 15 s (is Playd running, and the address right?)",
                ));
            }
            check("wait for the answer", rc)?;
            let mut reply = Vec::new();
            let mut buf = vec![0u8; 4096];
            loop {
                let before = {
                    let mut size = 0u32;
                    let mut total = 0u32;
                    let _ = c::httpcGetDownloadSizeState(&mut ctx, &mut size, &mut total);
                    size
                };
                let rc = c::httpcReceiveDataTimeout(&mut ctx, buf.as_mut_ptr(), buf.len() as u32, READ_TIMEOUT_NS);
                let mut after = 0u32;
                let _ = c::httpcGetDownloadSizeState(&mut ctx, &mut after, ptr::null_mut());
                let got = after.saturating_sub(before) as usize;
                reply.extend_from_slice(&buf[..got.min(buf.len())]);
                if reply.len() > MAX_REPLY {
                    return Err(SysError::new("the answer is too long"));
                }
                match rc as u32 {
                    c::HTTPC_RESULTCODE_DOWNLOADPENDING => continue,
                    c::HTTPC_RESULTCODE_TIMEDOUT => return Err(SysError::new("the answer stopped (15 s)")),
                    _ => {
                        check("read the answer", rc)?;
                        break;
                    }
                }
            }
            Ok((status as u16, reply))
        })();
        let _ = c::httpcCloseContext(&mut ctx);
        c::httpcExit();
        result
    }
}
