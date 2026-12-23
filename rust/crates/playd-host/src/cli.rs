//! `Cli.kt` and the configuration half of `Main.kt` (WP16 R5a): the commands besides `serve`, run in the container with
//! `docker exec`. What they print goes to that terminal only, never to the journal. A value to store comes from stdin or,
//! in a terminal, a prompt that does not echo; never from the command line.
use crate::SecretStore;
use crate::secrets::{self, FileSecrets, KeyError};
use crate::setup_routes::secure_next_int;
use playd_core::inbox;
use playd_core::report::server_panel;
use playd_core::setup::{self, SetupStore, pair_3ds, sign_in_code};
use playd_core::zone::Instant;
use std::io::{IsTerminal, Read, Write};
use std::path::{Path, PathBuf};

/// The receiver's port (`ReceiverServer.PORT`).
pub const PORT: u16 = 8473;
pub const RECEIVER_TOKEN: &str = "receiver.token";
pub const PHONE_TOKEN: &str = "phone.token";
/// Keys the server keeps for itself: never set or removed by hand.
const INTERNAL: [&str; 4] = [
    sign_in_code::KEY,
    sign_in_code::OWNER,
    pair_3ds::CODE_KEY,
    pair_3ds::LIMIT_KEY,
];
const TOKENS: [&str; 3] = [RECEIVER_TOKEN, PHONE_TOKEN, pair_3ds::TOKEN];

/// `USAGE`, without the Kotlin server's development-only `golden` command (the corpus stays Kotlin's).
pub const USAGE: &str = "usage: playd [command]
  serve                 run the receiver and the hourly collect run (the default)
  setup-code            print a one-time code that signs a browser in to the report (15 minutes)
  token                 print the receiver token (for the Mac agent and the tools)
  secret set <key>      store a key or token: the value comes from stdin, or a hidden prompt in a terminal
  secret list           the names of the stored secrets
  secret delete <key>   remove a stored secret";

/// `Config`: the environment. None of it is a secret.
pub struct Config {
    pub data: PathBuf,
    pub key_file: PathBuf,
    /// `PLAYD_PORT.toIntOrNull()`; an out-of-range number fails at bind, as Kotlin's does.
    pub port: i32,
    pub debug: bool,
    pub urls: Vec<String>,
    /// Only the server's own default key is made; a key the user named or supplied must exist.
    pub make_key: bool,
}

impl Config {
    /// `Config(env)`, reading `PLAYD_DATA`, `PLAYD_KEY_FILE`, `PLAYD_PORT`, `PLAYD_DEBUG` and `PLAYD_URL`. The key file
    /// defaults are the real ones; [`Config::with_defaults`] takes others (tests).
    pub fn new(env: &dyn Fn(&str) -> Option<String>) -> Result<Config, String> {
        Config::with_defaults(env, Path::new(secrets::SUPPLIED_KEY), Path::new(secrets::MADE_KEY))
    }

    pub fn with_defaults(env: &dyn Fn(&str) -> Option<String>, supplied: &Path, made: &Path) -> Result<Config, String> {
        let data = secrets::absolute(Path::new(
            &env("PLAYD_DATA")
                .filter(|d| !playd_core::text::kt_is_blank(d))
                .unwrap_or_else(|| "/data".into()),
        ));
        let explicit = env("PLAYD_KEY_FILE");
        let key_file = secrets::key_file(explicit.as_deref(), &data, supplied, made).map_err(|KeyError(m)| m)?;
        let port = env("PLAYD_PORT")
            .and_then(|p| playd_core::http::kt_to_int(&p))
            .unwrap_or(i32::from(PORT));
        let debug = env("PLAYD_DEBUG").as_deref() == Some("1");
        let urls = server_panel::base_urls(env("PLAYD_URL").as_deref())?;
        let make_key =
            explicit.as_deref().is_none_or(playd_core::text::kt_is_blank) && key_file == secrets::absolute(made);
        Ok(Config {
            data,
            key_file,
            port,
            debug,
            urls,
            make_key,
        })
    }

    /// `secrets()`: the store, making the default key on first start.
    pub fn secrets(&self, random: fn(&mut [u8])) -> Result<FileSecrets, KeyError> {
        let key = secrets::load_key(&self.key_file, self.make_key, random)?;
        Ok(FileSecrets::with_random(self.data.join("secrets"), key, random))
    }

    /// `store()` for the commands: the key must exist already (`serve` makes it on first start).
    pub fn command_store(&self, random: fn(&mut [u8])) -> Result<FileSecrets, String> {
        secrets::load_key(&self.key_file, false, random)
            .map(|key| FileSecrets::with_random(self.data.join("secrets"), key, random))
            .map_err(|KeyError(m)| format!("{m} (start the server once first)"))
    }
}

/// `secretSet`: stores `raw` (stdin's bytes) under `key`. A key Settings knows gets Settings' check and clears what
/// Settings clears; a token must be 64 lowercase hex characters; any other valid key is stored as it is. `Ok` is what to
/// tell the user (the key, never the value); `Err` is Kotlin's `IllegalArgumentException` message.
pub fn secret_set(store: &dyn SecretStore, key: &str, raw: &[u8]) -> Result<String, String> {
    if !inbox::is_valid_key(key) {
        return Err(format!(
            "\"{key}\" is not a key name (lowercase letters, digits, . _ -)"
        ));
    }
    if INTERNAL.contains(&key) {
        return Err(format!("{key} is kept by Playd itself"));
    }
    let value = inbox::parse_value(raw).ok_or("the value is empty, over 16 KiB or not UTF-8")?;
    let field = setup::field(key);
    let token = TOKENS.contains(&key);
    let kept = match field {
        Some(f) => f
            .normalise(&value)
            .ok_or_else(|| format!("{} must be {}", f.label, f.shape))?,
        None if token => {
            let v = playd_core::text::kt_trim(&value);
            if v.len() == 64 && v.bytes().all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c)) {
                v.to_string()
            } else {
                return Err(format!("{key} must be 64 lowercase hex characters"));
            }
        }
        None => value,
    };
    store.put(key, &kept);
    let cleared: Vec<&str> = setup::clears(key).iter().copied().filter(|k| store.has(k)).collect();
    for k in &cleared {
        store.remove(k);
    }
    let mut out = format!("stored {key}");
    if !cleared.is_empty() {
        out += &format!(" (removed {})", cleared.join(", "));
    }
    if field.is_none() && !token {
        out += "; Settings does not show this key, so check its name";
    }
    out += ". The next hourly run uses it.";
    Ok(out)
}

/// `secretDelete`. The tokens stay: removing one would lock the Mac agent or the phone out until the next start.
pub fn secret_delete(store: &dyn SecretStore, key: &str) -> Result<String, String> {
    if !inbox::is_valid_key(key) {
        return Err(format!("\"{key}\" is not a key name"));
    }
    if INTERNAL.contains(&key) {
        return Err(format!("{key} is kept by Playd itself"));
    }
    if TOKENS.contains(&key) {
        return Err(format!(
            "{key} cannot be removed; set a new one with: playd secret set {key}"
        ));
    }
    if !store.has(key) {
        return Ok(format!("{key} is not set"));
    }
    store.remove(key);
    Ok(format!("removed {key}"))
}

/// `SignInCode.Store` over the secrets store (`Cli.adapter`).
pub struct CodeStore<'a>(pub &'a dyn SecretStore);

impl SetupStore for CodeStore<'_> {
    fn get(&self, key: &str) -> Option<String> {
        self.0.get(key)
    }
    fn put(&mut self, key: &str, value: &str) {
        self.0.put(key, value)
    }
    fn remove(&mut self, key: &str) {
        self.0.remove(key)
    }
}

/// `setupCode`: a new one-time sign-in code, replacing any other; the lines to print.
pub fn setup_code(store: &dyn SecretStore, now: Instant, random: &mut dyn FnMut(&mut [u8])) -> String {
    let code = sign_in_code::issue(&mut CodeStore(store), now, &mut |n| secure_next_int(random, n));
    format!(
        "Sign-in code: {code}\nEnter it on Playd's sign-in page within {} minutes. It works once.",
        sign_in_code::VALID / 60
    )
}

/// `readValue`'s stdin half: up to just past the limit, so a value that is too big is refused.
pub fn read_stdin(stdin: &mut dyn Read) -> std::io::Result<Vec<u8>> {
    let mut out = Vec::new();
    stdin.take((inbox::MAX_VALUE_BYTES + 3) as u64).read_to_end(&mut out)?;
    Ok(out)
}

/// `readValue`: a prompt without echo when both ends are a terminal (`System.console()`), else stdin. Echo is turned off
/// with `stty`, since the standard library has no terminal control; if that fails nothing is read, so a value is never
/// shown on screen.
pub fn read_value(key: &str) -> Result<Vec<u8>, String> {
    if !(std::io::stdin().is_terminal() && std::io::stdout().is_terminal()) {
        return read_stdin(&mut std::io::stdin().lock()).map_err(|e| format!("cannot read stdin ({})", e.kind()));
    }
    let stty = |arg: &str| {
        std::process::Command::new("stty")
            .arg(arg)
            .stdin(std::process::Stdio::inherit())
            .status()
            .is_ok_and(|s| s.success())
    };
    if !stty("-echo") {
        return Err("cannot hide the value in this terminal; send it on stdin instead".into());
    }
    print!("Value for {key} (not shown): ");
    let _ = std::io::stdout().flush();
    let mut line = String::new();
    let read = std::io::stdin().read_line(&mut line);
    stty("echo");
    println!();
    read.map_err(|e| format!("cannot read the value ({})", e.kind()))?;
    // `readPassword` returns the line without its terminator.
    let v = line.strip_suffix('\n').unwrap_or(&line);
    let v = v.strip_suffix('\r').unwrap_or(v);
    Ok(v.as_bytes().to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;
    use std::sync::Mutex;

    #[derive(Default)]
    struct Map(Mutex<BTreeMap<String, String>>);
    impl SecretStore for Map {
        fn get(&self, key: &str) -> Option<String> {
            self.0.lock().unwrap().get(key).cloned()
        }
        fn put(&self, key: &str, value: &str) {
            self.0.lock().unwrap().insert(key.into(), value.into());
        }
        fn remove(&self, key: &str) {
            self.0.lock().unwrap().remove(key);
        }
    }

    #[test]
    fn config_reads_the_environment_like_main_kt() {
        let dir = std::env::temp_dir().join("playd-cli-config-test");
        let made = dir.join("keys/playd.key");
        let supplied = dir.join("run/playd_key");
        let env = |pairs: &'static [(&'static str, &'static str)]| {
            move |k: &str| pairs.iter().find(|(n, _)| *n == k).map(|(_, v)| v.to_string())
        };
        let c = Config::with_defaults(&env(&[]), &supplied, &made).unwrap();
        assert_eq!(
            (c.data.to_str().unwrap(), c.port, c.debug, c.make_key),
            ("/data", 8473, false, true)
        );
        let c = Config::with_defaults(
            &env(&[
                ("PLAYD_DATA", "/srv/p"),
                ("PLAYD_PORT", "+9000"),
                ("PLAYD_DEBUG", "1"),
                ("PLAYD_KEY_FILE", "/k/x.key"),
            ]),
            &supplied,
            &made,
        )
        .unwrap();
        assert_eq!(
            (c.port, c.debug, c.make_key, c.key_file.to_str().unwrap()),
            (9000, true, false, "/k/x.key")
        );
        assert_eq!(
            Config::with_defaults(&env(&[("PLAYD_PORT", "x")]), &supplied, &made)
                .unwrap()
                .port,
            8473
        );
        let inside = Config::with_defaults(
            &env(&[("PLAYD_DATA", "/d"), ("PLAYD_KEY_FILE", "/d/s/../k")]),
            &supplied,
            &made,
        );
        assert_eq!(
            inside.err().unwrap(),
            "the secrets key file must not be inside the data directory (/d)"
        );
        assert!(Config::with_defaults(&env(&[("PLAYD_URL", "nope")]), &supplied, &made).is_err());
    }

    // CliTest's rules over a map store (the file store's are in tests/secrets.rs).
    #[test]
    fn settings_keys_tokens_and_off_limits_keys() {
        let s = Map::default();
        let msg = secret_set(&s, "steam.apikey", b"0123456789ABCDEF0123456789abcdef\n").unwrap();
        assert_eq!(s.get("steam.apikey").unwrap(), "0123456789ABCDEF0123456789abcdef");
        assert!(msg.starts_with("stored steam.apikey") && !msg.contains("0123"));
        let bad = secret_set(&s, "steam.apikey", b"not hex").unwrap_err();
        assert!(bad.contains("32 hexadecimal") && !bad.contains("not hex"), "{bad}");
        s.put("psn.refresh", "old");
        assert!(
            secret_set(&s, "psn.npsso", "a".repeat(64).as_bytes())
                .unwrap()
                .contains("removed psn.refresh")
        );
        assert_eq!(s.get("psn.refresh"), None);
        secret_set(&s, PHONE_TOKEN, "ab".repeat(32).as_bytes()).unwrap();
        for (k, v) in [
            (RECEIVER_TOKEN, "short"),
            (sign_in_code::KEY, "x"),
            (sign_in_code::OWNER, "x"),
            ("../etc", "x"),
            ("ea.cookies", ""),
        ] {
            assert!(secret_set(&s, k, v.as_bytes()).is_err(), "{k}");
        }
        assert!(secret_set(&s, "ea.cookies", &vec![b'a'; 16 * 1024 + 1]).is_err());
        let note = secret_set(&s, "nintendo.session", b"eyJhbGciOi.x.y").unwrap();
        assert_eq!(
            note,
            "stored nintendo.session; Settings does not show this key, so check its name. The next hourly run uses it."
        );
        assert_eq!(
            secret_delete(&s, "nintendo.session").unwrap(),
            "removed nintendo.session"
        );
        assert_eq!(
            secret_delete(&s, "nintendo.session").unwrap(),
            "nintendo.session is not set"
        );
        assert!(secret_delete(&s, RECEIVER_TOKEN).is_err());
    }

    #[test]
    fn a_setup_code_signs_in_once() {
        let s = Map::default();
        let now = Instant::parse("2026-12-22T14:00:00Z").unwrap();
        let out = setup_code(&s, now, &mut |b| b.fill(7));
        let code = out
            .strip_prefix("Sign-in code: ")
            .unwrap()
            .lines()
            .next()
            .unwrap()
            .to_string();
        assert!(out.contains("15 minutes"));
        let later = Instant::parse("2026-12-22T14:00:30Z").unwrap();
        assert_eq!(
            sign_in_code::redeem(&mut CodeStore(&s), &code, later),
            sign_in_code::Redeemed::Ok { first: true }
        );
        assert_eq!(read_stdin(&mut &vec![b'a'; 100_000][..]).unwrap().len(), 16 * 1024 + 3);
    }
}
