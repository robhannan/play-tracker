//! The Playd home server (WP16 R5a): `Main.kt`. Settings come from the environment, so a compose file can set them;
//! none of them is a secret:
//! - `PLAYD_DATA`: the data directory (database, encrypted secrets, collect.json); default `/data`.
//! - `PLAYD_KEY_FILE`: the secrets key; default `/run/secrets/playd_key` if present, else `/keys/playd.key` (made on
//!   first start). Never inside the data.
//! - `PLAYD_PORT`: the receiver's port; default 8473.
//! - `PLAYD_DEBUG=1`: read the debug flag files in the data directory.
//! - `PLAYD_URL`: the address (or addresses) people open the report at, for Settings' sign-in and pairing codes.
//!
//! Commands ([`cli::USAGE`]); everything but `serve` prints to this terminal only, never to the log. Kotlin's
//! development-only `golden` command is not here: the corpus stays Kotlin's.

use playd_host::cli::{self, Config};
use playd_host::journal::{self, StdoutJournal};
use playd_host::scheduler::Scheduler;
use playd_host::secrets::FileSecrets;
use playd_host::server_host::{self, ServerHost};
use playd_host::{Host, collect, derive};
use std::net::TcpListener;
use std::process::ExitCode;
use std::sync::{Arc, Weak};

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let result = match args.first().map_or("serve", String::as_str) {
        "serve" => serve(),
        "token" => token(),
        "setup-code" => {
            store().map(|s| println!("{}", cli::setup_code(&s, playd_host::now(), &mut server_host::random)))
        }
        "secret" => secret(&args[1..]),
        "help" | "--help" | "-h" => {
            println!("{}", cli::USAGE);
            Ok(())
        }
        _ => Err(Exit::Usage),
    };
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(Exit::Usage) => {
            eprintln!("{}", cli::USAGE);
            ExitCode::from(2)
        }
        Err(Exit::Fail(msg)) => {
            eprintln!("playd: {msg}");
            ExitCode::from(1)
        }
    }
}

enum Exit {
    /// `usage()`: the usage on stderr, exit 2.
    Usage,
    /// `fail(msg)`: `playd: msg` on stderr, exit 1.
    Fail(String),
}

impl From<String> for Exit {
    fn from(msg: String) -> Exit {
        Exit::Fail(msg)
    }
}

fn config() -> Result<Config, Exit> {
    Ok(Config::new(&|k| std::env::var(k).ok())?)
}

/// The secrets store of an installed server, for the commands: the key must exist already.
fn store() -> Result<FileSecrets, Exit> {
    Ok(config()?.command_store(server_host::random)?)
}

fn secret(args: &[String]) -> Result<(), Exit> {
    let store = store()?;
    match args.first().map(String::as_str) {
        Some("set") => {
            let key = args.get(1).ok_or(Exit::Usage)?;
            let raw = cli::read_value(key)?;
            println!("{}", cli::secret_set(&store, key, &raw)?);
        }
        Some("list") => store.keys().iter().for_each(|k| println!("{k}")),
        Some("delete") => println!("{}", cli::secret_delete(&store, args.get(1).ok_or(Exit::Usage)?)?),
        _ => return Err(Exit::Usage),
    }
    Ok(())
}

fn token() -> Result<(), Exit> {
    let t = playd_host::SecretStore::get(&store()?, cli::RECEIVER_TOKEN)
        .ok_or_else(|| "no receiver token yet: start the server once".to_string())?;
    println!("{t}");
    Ok(())
}

fn serve() -> Result<(), Exit> {
    let default_zone = journal::machine_zone();
    let journal = Arc::new(StdoutJournal::new(default_zone.clone(), playd_host::now));
    let sink = journal.clone();
    journal::set_sink(move |m| sink.log(m));

    let config = config()?;
    let _ = std::fs::create_dir_all(&config.data);
    let secrets = config.secrets(server_host::random).map_err(|e| e.0)?;
    for t in [cli::RECEIVER_TOKEN, cli::PHONE_TOKEN] {
        // `ensureToken` throws on a failed write and the JVM ends with its stack trace; say it instead.
        secrets
            .ensure_token(t)
            .map_err(|e| format!("cannot store {t}: {}", e.kind()))?;
    }

    // "A date" is local to the Settings zone, else TZ; set before the start-up derive, which rebuilds when the zone
    // changed since the last one.
    let zone = server_host::start_zone(&secrets, &default_zone);
    journal::log(&format!("time zone: {}", zone.id()));

    // Open the database first (a migration runs here), then bring the derived tables up to date in the background.
    let db_path = config.data.join("play.db");
    let host = ServerHost::open(
        &config.data,
        secrets,
        config.debug,
        config.urls.clone(),
        zone,
        default_zone,
        journal,
    )
    .map_err(|e| format!("cannot open {}: {e}", db_path.display()))?;
    let weak: Weak<ServerHost> = Arc::downgrade(&host);
    let scheduler = Scheduler::new(
        config.data.join("collect.json"),
        move |psn, catch_up, stopped| {
            if let Some(h) = weak.upgrade() {
                collect::run(&(h as Arc<dyn Host>), psn, catch_up, stopped)
            }
        },
        playd_host::now,
    );
    host.set_scheduler(scheduler.clone());
    let start_host = host.clone();
    let _ = std::thread::Builder::new().name("derive-start".into()).spawn(move || {
        let run = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| derive::run_now(&*start_host)));
        if run.is_err() {
            journal::log("start-up derive failed: RuntimeException");
        }
    });

    let listener = bind(config.port).ok_or_else(|| format!("the receiver could not listen on port {}", config.port))?;
    scheduler.start();
    let address = if config.urls.is_empty() {
        String::new()
    } else {
        format!(", address {}", config.urls.join(" "))
    };
    journal::log(&format!(
        "Playd server running: data {}, port {}{address}",
        config.data.display(),
        config.port
    ));
    // Runs until the process is stopped. There is no shutdown hook: catching SIGTERM needs `unsafe` or a crate, and the
    // database and secrets are written atomically, so stopping mid-request loses at most that request.
    playd_host::receiver::serve(listener, host).map_err(|e| format!("the receiver stopped: {}", e.kind()))?;
    Ok(())
}

/// `ReceiverServer.start`'s bind: every address on `port`, reusing the address; the failure logged by Java class name.
fn bind(port: i32) -> Option<TcpListener> {
    let result = u16::try_from(port)
        .map_err(|_| "IllegalArgumentException")
        .and_then(|p| {
            TcpListener::bind(("0.0.0.0", p)).map_err(|e| match e.kind() {
                std::io::ErrorKind::AddrInUse
                | std::io::ErrorKind::AddrNotAvailable
                | std::io::ErrorKind::PermissionDenied => "BindException",
                _ => "SocketException",
            })
        });
    match result {
        Ok(l) => {
            journal::log(&format!("receiver listening on {port}"));
            Some(l)
        }
        Err(class) => {
            journal::log(&format!("receiver cannot listen on {port}: {class}"));
            None
        }
    }
}
