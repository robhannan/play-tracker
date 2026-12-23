//! `FileSecrets.kt` (WP16 R5a): the home server's secrets store, the same files as the Kotlin server's so switching
//! images keeps `/data/secrets` and `/keys`. Each value is AES-256-GCM encrypted into `<dir>/<key>.enc` as a 12-byte IV
//! followed by the ciphertext and 16-byte tag, with the key name's UTF-8 bytes as associated data (the SHIELD's format).
//! The AES key comes from a key file outside the data directory. Values never go to the journal.
use crate::{SecretStore, journal};
use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use playd_core::inbox;
use sha2::{Digest, Sha256};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Component, Path, PathBuf};
use std::sync::{Mutex, PoisonError};

pub const IV_BYTES: usize = 12;
/// `SUPPLIED_KEY`: a key supplied by the user (a Docker secret) is read from here when present.
pub const SUPPLIED_KEY: &str = "/run/secrets/playd_key";
/// `MADE_KEY`: otherwise the server makes its own key here, on first start.
pub const MADE_KEY: &str = "/keys/playd.key";

/// What can go wrong opening the store; the messages are Kotlin's (`require`/`check`), never a value.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KeyError(pub String);

impl std::fmt::Display for KeyError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

pub struct FileSecrets {
    dir: PathBuf,
    aes: Aes256Gcm,
    /// `@Synchronized`.
    lock: Mutex<()>,
    random: fn(&mut [u8]),
}

impl FileSecrets {
    pub fn new(dir: impl Into<PathBuf>, key: [u8; 32]) -> FileSecrets {
        FileSecrets::with_random(dir, key, crate::os_random)
    }

    /// With the IV and token generator given (tests).
    pub fn with_random(dir: impl Into<PathBuf>, key: [u8; 32], random: fn(&mut [u8])) -> FileSecrets {
        FileSecrets {
            dir: dir.into(),
            aes: Aes256Gcm::new(&key.into()),
            lock: Mutex::new(()),
            random,
        }
    }

    fn file(&self, key: &str) -> PathBuf {
        self.dir.join(format!("{key}.enc"))
    }

    fn guard(&self) -> std::sync::MutexGuard<'_, ()> {
        self.lock.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// `put`: a fresh IV each time, written to `<key>.tmp` (0600), synced, then renamed over the old file.
    pub fn try_put(&self, key: &str, value: &str) -> io::Result<()> {
        if !inbox::is_valid_key(key) {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "bad key name"));
        }
        let _g = self.guard();
        let mut iv = [0u8; IV_BYTES];
        (self.random)(&mut iv);
        let ct = self
            .aes
            .encrypt(
                &Nonce::from(iv),
                Payload {
                    msg: value.as_bytes(),
                    aad: key.as_bytes(),
                },
            )
            .map_err(|_| io::Error::other("could not store secret"))?;
        private_dir(&self.dir)?;
        let tmp = self.dir.join(format!("{key}.tmp"));
        let _ = fs::remove_file(&tmp);
        let mut f = private_file(&tmp)?;
        f.write_all(&iv)?;
        f.write_all(&ct)?;
        f.sync_all()?;
        fs::rename(&tmp, self.file(key)).map_err(|_| io::Error::other("could not store secret"))
    }

    /// `has`.
    pub fn has(&self, key: &str) -> bool {
        inbox::is_valid_key(key) && self.file(key).is_file()
    }

    /// `keys`: the names of the stored secrets, sorted (`playd secret list`); never their values.
    pub fn keys(&self) -> Vec<String> {
        let mut out: Vec<String> = fs::read_dir(&self.dir)
            .map(|rd| {
                rd.filter_map(|e| e.ok()?.file_name().into_string().ok())
                    .filter_map(|n| n.strip_suffix(".enc").map(str::to_string))
                    .filter(|k| inbox::is_valid_key(k))
                    .collect()
            })
            .unwrap_or_default();
        // Kotlin's `sorted()` on these ASCII names is byte order.
        out.sort();
        out
    }

    /// `ensureToken`: 32 random bytes as hex unless `name` exists (the receiver and phone tokens).
    pub fn ensure_token(&self, name: &str) -> io::Result<()> {
        if self.has(name) {
            return Ok(());
        }
        let mut b = [0u8; 32];
        (self.random)(&mut b);
        self.try_put(name, &hex(&b))?;
        journal::log(&format!("{} token generated", name.split('.').next().unwrap_or(name)));
        Ok(())
    }
}

impl SecretStore for FileSecrets {
    /// `get`: `None` for a bad name, a missing file, or one that does not decrypt (logged by name only).
    fn get(&self, key: &str) -> Option<String> {
        if !inbox::is_valid_key(key) {
            return None;
        }
        let _g = self.guard();
        let f = self.file(key);
        if !f.is_file() {
            return None;
        }
        let read = || -> Result<String, &'static str> {
            let bytes = fs::read(&f).map_err(|_| "IOException")?;
            if bytes.len() < IV_BYTES {
                // `GCMParameterSpec(128, bytes, 0, 12)` on a shorter array.
                return Err("IllegalArgumentException");
            }
            let pt = self
                .aes
                .decrypt(
                    &Nonce::try_from(&bytes[..IV_BYTES]).map_err(|_| "IllegalArgumentException")?,
                    Payload {
                        msg: &bytes[IV_BYTES..],
                        aad: key.as_bytes(),
                    },
                )
                .map_err(|_| "AEADBadTagException")?;
            Ok(String::from_utf8_lossy(&pt).into_owned())
        };
        match read() {
            Ok(v) => Some(v),
            Err(what) => {
                journal::log(&format!("secret {key} unreadable: {what}"));
                None
            }
        }
    }

    /// Kotlin's `put` throws on a bad name or a failed write; the trait has no error, so the failure is logged.
    fn put(&self, key: &str, value: &str) {
        if let Err(e) = self.try_put(key, value) {
            journal::log(&format!("secret {key} not stored: {}", e.kind()));
        }
    }

    fn remove(&self, key: &str) {
        if inbox::is_valid_key(key) {
            let _g = self.guard();
            let _ = fs::remove_file(self.file(key));
        }
    }

    fn has(&self, key: &str) -> bool {
        FileSecrets::has(self, key)
    }
}

pub fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// `File.absoluteFile.toPath().normalize()`: absolute against the working directory, `.` and `..` folded.
fn normalize(p: &Path) -> PathBuf {
    let abs = if p.is_absolute() {
        p.to_path_buf()
    } else {
        std::env::current_dir().unwrap_or_default().join(p)
    };
    let mut out = PathBuf::new();
    for c in abs.components() {
        match c {
            Component::ParentDir => {
                out.pop();
            }
            Component::CurDir => {}
            c => out.push(c),
        }
    }
    out
}

/// `keyFile`: `explicit` (`PLAYD_KEY_FILE`) when set and not blank, else `supplied` when it is a file, else `made`.
/// Refuses a key file inside `data_dir`: a copy of the data volume must hold no readable secret.
pub fn key_file(explicit: Option<&str>, data_dir: &Path, supplied: &Path, made: &Path) -> Result<PathBuf, KeyError> {
    let f = match explicit {
        Some(e) if !playd_core::text::kt_is_blank(e) => PathBuf::from(e),
        _ if supplied.is_file() => supplied.to_path_buf(),
        _ => made.to_path_buf(),
    };
    let f = absolute(&f);
    let data = normalize(data_dir);
    if normalize(&f).starts_with(&data) {
        return Err(KeyError(format!(
            "the secrets key file must not be inside the data directory ({})",
            data.display()
        )));
    }
    Ok(f)
}

/// `File.absoluteFile` (not normalised).
pub fn absolute(p: &Path) -> PathBuf {
    if p.is_absolute() {
        p.to_path_buf()
    } else {
        std::env::current_dir().unwrap_or_default().join(p)
    }
}

/// `loadKey`: exactly 32 bytes are the key; other content of at least 32 characters (after trimming) is hashed with
/// SHA-256. A missing file is made (32 random bytes, 0600, its directory 0700 if new) only when `create`.
pub fn load_key(f: &Path, create: bool, random: fn(&mut [u8])) -> Result<[u8; 32], KeyError> {
    let shown = f.display();
    if !f.exists() {
        if !create {
            return Err(KeyError(format!("no secrets key at {shown}")));
        }
        let made = || -> io::Result<()> {
            if let Some(parent) = absolute(f).parent() {
                private_dir(parent)?;
            }
            let mut file = private_file(f)?;
            let mut b = [0u8; 32];
            random(&mut b);
            file.write_all(&b)?;
            file.sync_all()
        };
        made().map_err(|e| KeyError(java_io_message(&e, f)))?;
        journal::log(&format!("secrets key made at {shown}"));
    }
    let raw = fs::read(f).map_err(|e| KeyError(java_io_message(&e, f)))?;
    if raw.len() == 32 {
        let mut k = [0u8; 32];
        k.copy_from_slice(&raw);
        return Ok(k);
    }
    let text = String::from_utf8_lossy(&raw);
    let text = playd_core::text::kt_trim(&text);
    if playd_core::json::utf16_len(text) < 32 {
        return Err(KeyError(format!(
            "the secrets key file {shown} is too short (32 bytes, or a passphrase of at least 32 characters)"
        )));
    }
    Ok(Sha256::digest(text.as_bytes()).into())
}

/// `FileNotFoundException`'s message: `<path> (No such file or directory)` and the like.
fn java_io_message(e: &io::Error, f: &Path) -> String {
    let why = match e.kind() {
        io::ErrorKind::NotFound => "No such file or directory",
        io::ErrorKind::PermissionDenied => "Permission denied",
        io::ErrorKind::IsADirectory => "Is a directory",
        _ => "I/O error",
    };
    format!("{} ({why})", f.display())
}

/// `privateDir`: makes `d` (and its parents) with mode 0700 when it does not exist; an existing one keeps its mode.
fn private_dir(d: &Path) -> io::Result<()> {
    if d.is_dir() {
        return Ok(());
    }
    fs::create_dir_all(d)?;
    let _ = fs::set_permissions(d, fs::Permissions::from_mode(0o700));
    Ok(())
}

/// `privateFile`: created with mode 0600 before anything is written (an existing file is opened and truncated).
fn private_file(f: &Path) -> io::Result<File> {
    let file = OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(f)?;
    let _ = fs::set_permissions(f, fs::Permissions::from_mode(0o600));
    Ok(file)
}
