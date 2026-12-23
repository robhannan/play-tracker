//! Playd's database (WP16 R1): the same SQLite file as the Kotlin code (`databases/play.db` on the SHIELD, `/data/play.db`
//! on the home server), at the same `user_version`, with the meanings the Kotlin `JdbcSql.kt` gave JDBC (removed after R8):
//!
//! - **One writer.** Every write goes through one connection, in a transaction ([`Db::write`]) that holds it from begin to
//!   end, so it is the caller's alone. Transactions are `BEGIN IMMEDIATE`.
//! - **Readers.** [`Db::read`] takes one of a few read-only connections (WAL: it sees the last committed state and never
//!   waits for the writer), so a report render does not queue behind a collect run.
//! - **Nested transactions** ([`Tx::nested`]) join the outer one; it commits only if every level succeeded, as Android's
//!   `beginTransaction`/`setTransactionSuccessful`/`endTransaction` do. A failed inner level rolls the whole transaction
//!   back even when the outer level carries on ([`Error::RolledBack`]).
//! - **Binding.** [`query`] binds its arguments as text, Android's `rawQuery` rule (column affinity converts them); writes
//!   use rusqlite's typed parameters, which bind as `JdbcSql`'s `execSQL` does (null, integer, real, blob, text).
//! - **Rows** are read whole ([`Row`]), with the getters converting between types as Android's cursor does.
//!
//! The schema and its version are in [`schema`]. R1 holds only this layer; the queries of `Db.kt` and `ReportQueries.kt`
//! are ported with their callers in R2 to R5.

pub mod ach;
pub mod art;
pub mod collect;
pub mod decisions;
pub mod derive;
pub mod lists;
pub mod phases;
pub mod receiver;
pub mod report_queries;
mod row;
pub mod schema;
mod schema_sql;
pub mod story;

use std::cell::Cell;
use std::fmt;
use std::ops::Deref;
use std::path::{Path, PathBuf};
use std::sync::{Condvar, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use rusqlite::{Connection, OpenFlags};

pub use row::{Row, query};
pub use rusqlite;
pub use schema::VERSION;

/// How long a statement waits for a lock held by another connection (`PRAGMA busy_timeout`, as `JdbcSql`).
const BUSY_TIMEOUT: Duration = Duration::from_millis(5000);
/// How long [`Db::read`] waits for a free reader when all are in use (as `JdbcSql`'s pool).
const READER_WAIT: Duration = Duration::from_secs(30);
/// Read connections, as the home server's `JdbcSqlDb(readers = 2)`.
pub const READERS: usize = 2;

pub type Result<T, E = Error> = std::result::Result<T, E>;

#[derive(Debug)]
pub enum Error {
    Sqlite(rusqlite::Error),
    /// The file is at a later schema than this build (the Kotlin opener refuses it too).
    TooNew {
        found: u32,
    },
    /// The file is at an earlier schema: the Kotlin image upgrades it (decision in PLAN.md section 8, "WP16 · R1").
    TooOld {
        found: u32,
    },
    /// An inner level of the transaction failed and the outer one carried on: everything was rolled back.
    RolledBack,
    /// No reader came free in time.
    NoReader,
    Schema(String),
    Io(std::io::Error),
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Sqlite(e) => write!(f, "{e}"),
            Error::TooNew { found } => write!(f, "the database is version {found}, newer than this build ({VERSION})"),
            Error::TooOld { found } => write!(
                f,
                "the database is version {found}, older than this build ({VERSION}): start the Kotlin image once to upgrade it, then this one"
            ),
            Error::RolledBack => write!(f, "an inner transaction failed, so the transaction was rolled back"),
            Error::NoReader => write!(f, "no database connection free"),
            Error::Schema(m) => write!(f, "{m}"),
            Error::Io(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for Error {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Error::Sqlite(e) => Some(e),
            Error::Io(e) => Some(e),
            _ => None,
        }
    }
}

impl From<rusqlite::Error> for Error {
    fn from(e: rusqlite::Error) -> Self {
        Error::Sqlite(e)
    }
}

thread_local! {
    /// Whether this thread is inside [`Db::write`]: a second `write` or a `read` there would wait for itself or read
    /// around its own changes (Android sends a nested call to the open transaction; here it goes through the [`Tx`]).
    static IN_WRITE: Cell<bool> = const { Cell::new(false) };
}

/// An open database. Share it between threads with an `Arc`.
pub struct Db {
    path: PathBuf,
    writer: Mutex<Connection>,
    readers: Mutex<Pool>,
    freed: Condvar,
    max_readers: usize,
}

struct Pool {
    idle: Vec<Connection>,
    opened: usize,
}

impl Db {
    /// Opens the database at `path`, making it (and its directory) if it does not exist, as `JdbcOpener` does: a new
    /// file gets the schema at [`VERSION`] in one transaction; a file at [`VERSION`] opens as it is; any other version is
    /// refused ([`Error::TooNew`], [`Error::TooOld`]).
    pub fn open(path: impl AsRef<Path>) -> Result<Db> {
        Self::open_with_readers(path, READERS)
    }

    pub fn open_with_readers(path: impl AsRef<Path>, readers: usize) -> Result<Db> {
        let path = std::path::absolute(path.as_ref()).map_err(Error::Io)?;
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir).map_err(Error::Io)?;
        }
        let writer = Connection::open(&path)?;
        configure(&writer)?;
        let mode: String = writer.query_row("PRAGMA journal_mode=WAL", [], |r| r.get(0))?;
        if !mode.eq_ignore_ascii_case("wal") {
            return Err(Error::Schema(format!(
                "the database would not switch to WAL (journal mode {mode})"
            )));
        }
        let db = Db {
            path,
            writer: Mutex::new(writer),
            readers: Mutex::new(Pool {
                idle: Vec::new(),
                opened: 0,
            }),
            freed: Condvar::new(),
            max_readers: readers.max(1),
        };
        db.migrate()?;
        Ok(db)
    }

    fn migrate(&self) -> Result<()> {
        match schema::plan(self.user_version()?)? {
            schema::Plan::Ready => Ok(()),
            schema::Plan::Create => self.write(|tx| {
                schema::create(tx)?;
                tx.execute_batch(&format!("PRAGMA user_version = {VERSION}"))?;
                Ok(())
            }),
        }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    /// The file's `user_version` (the schema version).
    pub fn user_version(&self) -> Result<u32> {
        let conn = self.lock_writer();
        Ok(conn.query_row("PRAGMA user_version", [], |r| r.get(0))?)
    }

    /// Runs `f` on a reader: the last committed state, without waiting for the writer. Not from inside [`Db::write`]
    /// on the same thread (it panics): read through the [`Tx`] there, which sees the transaction's own changes.
    pub fn read<T, E: From<Error>>(&self, f: impl FnOnce(&Connection) -> Result<T, E>) -> Result<T, E> {
        assert!(
            !IN_WRITE.get(),
            "Db::read inside Db::write on one thread: read through the Tx"
        );
        let conn = self.borrow()?;
        let out = f(&conn);
        self.give_back(conn);
        out
    }

    /// [`query`] on a reader.
    pub fn query(&self, sql: &str, args: &[&str]) -> Result<Vec<Row>> {
        self.read(|c| query(c, sql, args))
    }

    /// Runs `f` in a transaction on the writer and commits it if `f` succeeds and no nested level failed; otherwise rolls
    /// it back. A panic in `f` rolls back too. Not from inside another `write` on the same thread (it panics): use
    /// [`Tx::nested`], which joins the open transaction.
    pub fn write<T, E: From<Error>>(&self, f: impl FnOnce(&Tx) -> Result<T, E>) -> Result<T, E> {
        assert!(
            !IN_WRITE.get(),
            "Db::write inside Db::write on one thread: use Tx::nested"
        );
        let conn = self.lock_writer();
        conn.execute_batch("BEGIN IMMEDIATE").map_err(Error::from)?;
        let mut open = Open {
            conn: &conn,
            done: false,
        };
        IN_WRITE.set(true);
        let tx = Tx {
            conn: &conn,
            failed: Cell::new(false),
        };
        let out = f(&tx);
        IN_WRITE.set(false);
        open.done = true;
        match out {
            Ok(v) if !tx.failed.get() => match conn.execute_batch("COMMIT") {
                Ok(()) => Ok(v),
                Err(e) => {
                    let _ = conn.execute_batch("ROLLBACK");
                    Err(Error::from(e).into())
                }
            },
            Ok(_) => {
                conn.execute_batch("ROLLBACK").map_err(Error::from)?;
                Err(Error::RolledBack.into())
            }
            Err(e) => {
                let _ = conn.execute_batch("ROLLBACK");
                Err(e)
            }
        }
    }

    fn lock_writer(&self) -> MutexGuard<'_, Connection> {
        // A panic inside `write` has rolled back (Open::drop) before the lock is released, so the connection is sound.
        self.writer.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn borrow(&self) -> Result<Connection> {
        let mut pool = self.readers.lock().unwrap_or_else(PoisonError::into_inner);
        loop {
            if let Some(c) = pool.idle.pop() {
                return Ok(c);
            }
            if pool.opened < self.max_readers {
                pool.opened += 1;
                drop(pool);
                let opened = Connection::open_with_flags(
                    &self.path,
                    OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX,
                )
                .map_err(Error::from)
                .and_then(|c| configure(&c).map(|()| c));
                if opened.is_err() {
                    self.readers.lock().unwrap_or_else(PoisonError::into_inner).opened -= 1;
                }
                return opened;
            }
            let (next, timeout) = self
                .freed
                .wait_timeout(pool, READER_WAIT)
                .unwrap_or_else(PoisonError::into_inner);
            pool = next;
            if timeout.timed_out() && pool.idle.is_empty() {
                return Err(Error::NoReader);
            }
        }
    }

    fn give_back(&self, conn: Connection) {
        self.readers
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .idle
            .push(conn);
        self.freed.notify_one();
    }
}

fn configure(conn: &Connection) -> Result<()> {
    conn.busy_timeout(BUSY_TIMEOUT)?;
    conn.execute_batch("PRAGMA synchronous=NORMAL")?;
    Ok(())
}

/// Rolls back a transaction whose closure panicked, before the writer's lock is released.
struct Open<'a> {
    conn: &'a Connection,
    done: bool,
}

impl Drop for Open<'_> {
    fn drop(&mut self) {
        if !self.done {
            IN_WRITE.set(false);
            let _ = self.conn.execute_batch("ROLLBACK");
        }
    }
}

/// The open transaction: the writer connection (through `Deref`, for rusqlite's own API) and its nesting.
/// Don't run `BEGIN`, `COMMIT`, `ROLLBACK` or `SAVEPOINT` on it: [`Db::write`] and [`Tx::nested`] own those.
pub struct Tx<'a> {
    conn: &'a Connection,
    failed: Cell<bool>,
}

impl Tx<'_> {
    /// A nested level, joining this transaction (Android's nested `beginTransaction`): its changes commit with the
    /// outermost level, and if it fails, the whole transaction is rolled back at the end, whatever the outer levels do.
    pub fn nested<T, E>(&self, f: impl FnOnce(&Tx) -> Result<T, E>) -> Result<T, E> {
        let out = f(self);
        if out.is_err() {
            self.failed.set(true);
        }
        out
    }

    /// [`query`] inside the transaction (it sees the transaction's own changes).
    pub fn query(&self, sql: &str, args: &[&str]) -> Result<Vec<Row>> {
        query(self.conn, sql, args)
    }
}

impl Deref for Tx<'_> {
    type Target = Connection;

    fn deref(&self) -> &Connection {
        self.conn
    }
}
