//! `FileSecrets` (WP16 R5a): ServerPartsTest's secrets rules and the on-disk format. The cross-language check (Kotlin
//! writes, Rust reads and the reverse) is in `rust/golden/host/run.py`. Values here are obviously fake.
use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use playd_host::SecretStore;
use playd_host::secrets::{FileSecrets, IV_BYTES, key_file, load_key};
use sha2::{Digest, Sha256};
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

struct Dir(PathBuf);
impl Drop for Dir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}
fn temp(name: &str) -> Dir {
    let d = std::env::temp_dir().join(format!("playd-secrets-{name}-{}", std::process::id()));
    let _ = fs::remove_dir_all(&d);
    fs::create_dir_all(&d).unwrap();
    Dir(d)
}

fn store(dir: &Path, key_file: &Path) -> FileSecrets {
    FileSecrets::new(
        dir.join("data/secrets"),
        load_key(key_file, true, playd_host::os_random).unwrap(),
    )
}

fn mode(p: &Path) -> u32 {
    fs::metadata(p).unwrap().permissions().mode() & 0o777
}

#[test]
fn secrets_round_trip_and_never_lie_in_the_file_as_plaintext() {
    let d = temp("round");
    let s = store(&d.0, &d.0.join("keys/playd.key"));
    s.put("steam.apikey", "FAKEVALUE123");
    assert_eq!(s.get("steam.apikey").as_deref(), Some("FAKEVALUE123"));
    assert!(s.has("steam.apikey"));
    let f = d.0.join("data/secrets/steam.apikey.enc");
    let bytes = fs::read(&f).unwrap();
    assert!(!bytes.windows(12).any(|w| w == b"FAKEVALUE123"));
    assert_eq!(bytes.len(), IV_BYTES + "FAKEVALUE123".len() + 16);
    assert_eq!(mode(&f), 0o600);
    assert_eq!(mode(&d.0.join("data/secrets")), 0o700);
    s.remove("steam.apikey");
    assert!(!s.has("steam.apikey"));
    assert_eq!(s.get("steam.apikey"), None);
    assert_eq!(s.get("../x"), None, "a bad key name is never read");
    assert!(s.try_put("../x", "v").is_err());
}

#[test]
fn the_format_is_iv_then_gcm_with_the_key_name_as_associated_data() {
    let d = temp("format");
    let key = [9u8; 32];
    let s = FileSecrets::new(d.0.join("s"), key);
    s.put("fixture.key", "fake ünïcode value");
    let bytes = fs::read(d.0.join("s/fixture.key.enc")).unwrap();
    let aes = Aes256Gcm::new(&key.into());
    let (iv, ct) = bytes.split_at(IV_BYTES);
    let iv: [u8; IV_BYTES] = iv.try_into().unwrap();
    let pt = aes
        .decrypt(
            &Nonce::from(iv),
            Payload {
                msg: ct,
                aad: b"fixture.key",
            },
        )
        .unwrap();
    assert_eq!(pt, "fake ünïcode value".as_bytes());
    // And a file made the same way by hand is read.
    let ct = aes
        .encrypt(
            &Nonce::from([1u8; 12]),
            Payload {
                msg: b"by hand",
                aad: b"other.key",
            },
        )
        .unwrap();
    fs::write(d.0.join("s/other.key.enc"), [&[1u8; 12][..], &ct].concat()).unwrap();
    assert_eq!(s.get("other.key").as_deref(), Some("by hand"));
    // A fresh IV each time.
    s.put("fixture.key", "fake ünïcode value");
    assert_ne!(fs::read(d.0.join("s/fixture.key.enc")).unwrap(), bytes);
    // Too short to hold an IV, or a tag: unreadable, not a panic.
    fs::write(d.0.join("s/short.enc"), [0u8; 5]).unwrap();
    fs::write(d.0.join("s/notag.enc"), [0u8; 20]).unwrap();
    assert_eq!((s.get("short"), s.get("notag")), (None, None));
    assert_eq!(s.keys(), ["fixture.key", "notag", "other.key", "short"]);
}

#[test]
fn a_file_renamed_to_another_key_does_not_decrypt() {
    let d = temp("renamed");
    let s = store(&d.0, &d.0.join("keys/playd.key"));
    s.put("psn.npsso", "one");
    fs::copy(
        d.0.join("data/secrets/psn.npsso.enc"),
        d.0.join("data/secrets/xbox.token.enc"),
    )
    .unwrap();
    assert_eq!(s.get("xbox.token"), None);
}

#[test]
fn the_made_key_is_32_random_bytes_with_mode_0600_and_is_reused() {
    let d = temp("made");
    let f = d.0.join("keys/playd.key");
    store(&d.0, &f).put("k.one", "v");
    assert_eq!(fs::metadata(&f).unwrap().len(), 32);
    assert_eq!(mode(&f), 0o600);
    assert_eq!(mode(&d.0.join("keys")), 0o700);
    assert_eq!(store(&d.0, &f).get("k.one").as_deref(), Some("v"));
    let other = d.0.join("other.key");
    fs::write(&other, [7u8; 32]).unwrap();
    let s = FileSecrets::new(
        d.0.join("data/secrets"),
        load_key(&other, false, playd_host::os_random).unwrap(),
    );
    assert_eq!(s.get("k.one"), None, "another key cannot read it");
}

#[test]
fn a_supplied_passphrase_is_hashed_and_a_short_one_refused() {
    let d = temp("pass");
    let f = d.0.join("pass.key");
    fs::write(&f, format!("  {}\n", "x".repeat(40))).unwrap();
    let key = load_key(&f, false, playd_host::os_random).unwrap();
    let f2 = d.0.join("pass2.key");
    fs::write(&f2, "x".repeat(40)).unwrap();
    assert_eq!(key, load_key(&f2, false, playd_host::os_random).unwrap());
    assert_eq!(key, <[u8; 32]>::from(Sha256::digest("x".repeat(40).as_bytes())));
    fs::write(d.0.join("short.key"), "tooshort").unwrap();
    let e = load_key(&d.0.join("short.key"), false, playd_host::os_random).unwrap_err();
    assert!(
        e.0.ends_with("is too short (32 bytes, or a passphrase of at least 32 characters)"),
        "{}",
        e.0
    );
    let e = load_key(&d.0.join("missing.key"), false, playd_host::os_random).unwrap_err();
    assert_eq!(e.0, format!("no secrets key at {}", d.0.join("missing.key").display()));
}

#[test]
fn the_key_file_is_chosen_in_order_and_never_inside_the_data() {
    let d = temp("order");
    let data = d.0.join("data");
    let supplied = d.0.join("run/playd_key");
    let made = d.0.join("keys/playd.key");
    assert_eq!(key_file(None, &data, &supplied, &made).unwrap(), made);
    fs::create_dir_all(supplied.parent().unwrap()).unwrap();
    fs::write(&supplied, [0u8; 32]).unwrap();
    assert_eq!(key_file(Some(""), &data, &supplied, &made).unwrap(), supplied);
    let mine = d.0.join("mine.key");
    assert_eq!(
        key_file(Some(mine.to_str().unwrap()), &data, &supplied, &made).unwrap(),
        mine
    );
    let inside = data.join("secrets/../playd.key");
    assert!(key_file(Some(inside.to_str().unwrap()), &data, &supplied, &made).is_err());
}

#[test]
fn tokens_are_64_hex_characters_made_once() {
    let d = temp("tokens");
    let s = store(&d.0, &d.0.join("keys/playd.key"));
    s.ensure_token("receiver.token").unwrap();
    let t = s.get("receiver.token").unwrap();
    assert!(t.len() == 64 && t.bytes().all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));
    s.ensure_token("receiver.token").unwrap();
    assert_eq!(s.get("receiver.token").unwrap(), t);
    s.ensure_token("phone.token").unwrap();
    assert_ne!(s.get("phone.token").unwrap(), t);
    assert_eq!(s.keys(), ["phone.token", "receiver.token"]);
}
