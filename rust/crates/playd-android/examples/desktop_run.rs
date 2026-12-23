//! The SHIELD library's workload on this machine, for memory and CPU figures without the device (WP16 R8; driven by
//! `desktop_run.py`). The Kotlin shell's part is a stand-in: secrets in memory (a made-up receiver token, written to
//! `<dir>/token` for the driver's seeding, never printed), JobScheduler bookings and the log to stderr.
//!
//!   desktop_run <dir> <port>      then commands on stdin: `collect`, `derive`, `quit`
use playd_android::shell::Shell;
use playd_android::{App, Config};
use std::collections::BTreeMap;
use std::io::BufRead;
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct Stand(Mutex<BTreeMap<String, String>>);

impl Shell for Stand {
    fn secret_get(&self, key: &str) -> Option<String> {
        self.0.lock().unwrap().get(key).cloned()
    }
    fn secret_put(&self, key: &str, value: &str) -> Result<(), String> {
        self.0.lock().unwrap().insert(key.into(), value.into());
        Ok(())
    }
    fn secret_remove(&self, key: &str) {
        self.0.lock().unwrap().remove(key);
    }
    fn secret_has(&self, key: &str) -> bool {
        self.0.lock().unwrap().contains_key(key)
    }
    fn book_soon(&self, why: &str) {
        eprintln!("[book soon] {why}")
    }
    fn book_refresh(&self, console: &str, _delay: i64, _at: i64, _ps5: bool) -> bool {
        eprintln!("[book refresh] {console}");
        true
    }
    fn catch_up(&self, waiting: i32, what: Option<&str>, job: i32) {
        eprintln!("[catch-up] {waiting} {what:?} {job}")
    }
    fn log(&self, msg: &str) {
        eprintln!("{msg}")
    }
    fn traffic(&self, _sent: bool) -> i64 {
        -1
    }
    fn reencode_icon(&self, _png: &[u8]) -> Option<Vec<u8>> {
        None
    }
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let dir = std::path::PathBuf::from(&args[0]);
    let port: i32 = args[1].parse().unwrap();
    let shell = Arc::new(Stand::default());
    let mut token = [0u8; 32];
    playd_host::os_random(&mut token);
    let token: String = token.iter().map(|b| format!("{b:02x}")).collect();
    std::fs::write(dir.join("token"), &token).unwrap();
    shell.secret_put("receiver.token", &token).unwrap();
    shell.secret_put("phone.token", &"1".repeat(64)).unwrap();
    let app = Arc::new(App::new(
        Config {
            files_dir: dir.join("files"),
            db_path: dir.join("databases/play.db"),
            debug: false,
            build_steam_id: String::new(),
        },
        shell,
    ));
    // ReceiverService.onStartCommand: listen, then the inbox and the start-up derive.
    assert!(app.start_receiver(port));
    app.ingest_inbox();
    app.derive_now();
    println!("ready");
    for line in std::io::stdin().lock().lines() {
        match line.unwrap().trim() {
            "collect" => app.collect(false, 1, false),
            "derive" => app.derive_now(),
            "quit" => break,
            _ => {}
        }
        println!("done");
    }
}
