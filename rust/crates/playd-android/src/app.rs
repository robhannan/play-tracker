//! The library's state in one app process (the receiver and job process, or the status screen's `:ui` process), and
//! what each JNI function does. `ReceiverService`, `CollectJob` and `MainActivity` call these through `Native.kt`.
use crate::host::AndroidHost;
use crate::shell::Shell;
use crate::status::{self, Job};
use playd_core::inbox;
use playd_db::Db;
use playd_host::{Host, collect, derive, journal, receiver};
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

/// What the shell passes at start. None of it is a secret.
pub struct Config {
    /// `context.filesDir`: the debug flag files and `inbox/`.
    pub files_dir: PathBuf,
    /// `context.getDatabasePath("play.db")`: the file the Kotlin app's `SQLiteOpenHelper` used, opened in place.
    pub db_path: PathBuf,
    pub debug: bool,
    pub build_steam_id: String,
}

pub struct App {
    config: Config,
    shell: Arc<dyn Shell>,
    host: Mutex<Option<Arc<AndroidHost>>>,
    receiver: Mutex<Option<Listening>>,
    /// `CollectJob.onStopJob`'s interrupt of the worker: the run stops after its current step.
    collect_stop: AtomicBool,
}

struct Listening {
    port: u16,
    stop: Arc<AtomicBool>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

impl App {
    /// Sets the process's log sink to the shell (`FileJournal.init`). The database opens on first use.
    pub fn new(config: Config, shell: Arc<dyn Shell>) -> App {
        let sink = shell.clone();
        journal::set_sink(move |m| sink.log(m));
        App {
            config,
            shell,
            host: Mutex::new(None),
            receiver: Mutex::new(None),
            collect_stop: AtomicBool::new(false),
        }
    }

    /// The host, opening `play.db` the first time (`Db.get(context)`): an existing database of the Kotlin app opens in
    /// place at the same `user_version`, a missing one gets the schema. A failure is logged and tried again next time.
    pub fn host(&self) -> Option<Arc<AndroidHost>> {
        let mut h = lock(&self.host);
        if h.is_none() {
            match Db::open(&self.config.db_path) {
                Ok(db) => {
                    *h = Some(AndroidHost::new(
                        db,
                        self.shell.clone(),
                        &self.config.files_dir,
                        self.config.debug,
                        &self.config.build_steam_id,
                    ))
                }
                Err(e) => journal::log(&format!("database cannot be opened: {e}")),
            }
        }
        h.clone()
    }

    /// `ReceiverServer.start`: listens on every address on `port` unless already listening; false when the port could
    /// not be bound (logged as Kotlin's). One thread blocks in `accept` and serves a short thread per request. The
    /// database opens on that thread, so the service's main thread never waits for it.
    pub fn start_receiver(self: &Arc<Self>, port: i32) -> bool {
        let mut r = lock(&self.receiver);
        if r.is_some() {
            return true;
        }
        let bound = u16::try_from(port)
            .map_err(|_| "IllegalArgumentException")
            .and_then(|p| {
                TcpListener::bind(("0.0.0.0", p)).map_err(|e| match e.kind() {
                    std::io::ErrorKind::AddrInUse
                    | std::io::ErrorKind::AddrNotAvailable
                    | std::io::ErrorKind::PermissionDenied => "BindException",
                    _ => "SocketException",
                })
            });
        let (listener, port) = match bound {
            Ok(l) => {
                let p = l.local_addr().map(|a| a.port()).unwrap_or(port as u16);
                (l, p)
            }
            Err(class) => {
                journal::log(&format!("receiver cannot listen on {port}: {class}"));
                return false;
            }
        };
        journal::log(&format!("receiver listening on {port}"));
        let stop = Arc::new(AtomicBool::new(false));
        let flag = stop.clone();
        let app = self.clone();
        let spawned = std::thread::Builder::new()
            .name("receiver-accept".into())
            .spawn(move || match app.host() {
                Some(host) => {
                    let _ = receiver::serve_until(listener, host as Arc<dyn Host>, &flag);
                }
                None => journal::log("receiver stopped: the database cannot be opened"),
            });
        if spawned.is_err() {
            return false;
        }
        *r = Some(Listening { port, stop });
        true
    }

    /// The port the receiver listens on, if it does (the tests bind port 0).
    pub fn receiver_port(&self) -> Option<u16> {
        lock(&self.receiver).as_ref().map(|l| l.port)
    }

    /// `ReceiverServer.stop`: the listening socket closes, so a later start can bind the port again. Requests in
    /// flight finish.
    pub fn stop_receiver(&self) {
        if let Some(l) = lock(&self.receiver).take() {
            l.stop.store(true, Ordering::SeqCst);
            receiver::wake(l.port);
        }
    }

    /// The service's start-up step after the inbox: open the database (as `host.db.writableDatabase`) and bring the
    /// derived tables up to date if anything changed since they were built (`DeriveRunner.runNow`).
    pub fn derive_now(&self) {
        if let Some(h) = self.host() {
            derive::run_now(&*h);
        }
    }

    /// `KeystoreSecrets.ingestInbox`: each valid file in `files/inbox` goes into the Keystore store and is deleted;
    /// bad names are deleted unread. The value passes through here once, on its way to Kotlin's `put`.
    pub fn ingest_inbox(&self) -> usize {
        let dir = self.config.files_dir.join("inbox");
        let Ok(rd) = std::fs::read_dir(&dir) else { return 0 };
        let names: Vec<String> = rd.filter_map(|e| e.ok()?.file_name().into_string().ok()).collect();
        let refs: Vec<&str> = names.iter().map(String::as_str).collect();
        let plan = inbox::plan(&refs);
        for n in &plan.discard {
            let _ = std::fs::remove_file(dir.join(n));
            journal::log("inbox: discarded a file with an invalid name");
        }
        let mut done = 0;
        for n in &plan.ingest {
            let f = dir.join(n);
            match std::fs::read(&f).ok().and_then(|b| inbox::parse_value(&b)) {
                None => journal::log(&format!("inbox: {n} is empty, too big or not UTF-8; deleted")),
                Some(value) => match self.shell.secret_put(n, &value) {
                    Ok(()) => {
                        done += 1;
                        journal::log(&format!("inbox: stored {n}"));
                    }
                    Err(class) => journal::log(&format!(
                        "inbox: could not store {n} ({class}); plaintext deleted anyway"
                    )),
                },
            }
            let _ = std::fs::remove_file(&f);
        }
        done
    }

    /// One collect run on the calling thread (`Collect.run`), after `CollectJob`'s audio check let it go ahead.
    /// `job` is the JobScheduler id the run books its catch-up beside; `early` marks job 5 or 6 (the TV's nudge).
    pub fn collect(&self, refresh_psn: bool, job: i32, early: bool) {
        let Some(h) = self.host() else { return };
        self.collect_stop.store(false, Ordering::SeqCst);
        if early {
            h.early_run_started(h.now());
        }
        let shell = self.shell.clone();
        let catch_up = move |waiting: i32, what: Option<String>| shell.catch_up(waiting, what.as_deref(), job);
        let stopped = || self.collect_stop.load(Ordering::SeqCst);
        collect::run(&(h as Arc<dyn Host>), refresh_psn, &catch_up, &stopped);
    }

    /// `CollectJob.onStopJob`: the system stopped the job; the run ends after its current step.
    pub fn stop_collect(&self) {
        self.collect_stop.store(true, Ordering::SeqCst);
    }

    /// The status screen's content as JSON ([`status::json`]).
    pub fn status(&self, job: Job) -> String {
        match self.host() {
            Some(h) => status::json(&*h, job),
            None => status::unavailable(),
        }
    }

    /// A QR code for the status screen ([`status::qr`]).
    /// `kind` `3ds` is the 3DS uploader's pairing code instead (WP17, [`status::pair_3ds`]).
    pub fn qr(&self, kind: &str, lan: Option<&str>) -> String {
        if kind == "3ds" {
            let secrets = crate::host::ShellSecrets(self.shell.clone());
            return status::pair_3ds(&secrets, lan, playd_host::now(), &mut playd_host::server_host::random);
        }
        status::qr(&*self.shell, kind, lan)
    }
}
