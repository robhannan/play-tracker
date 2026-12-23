//! What the library asks of the Kotlin shell (`NativeShell.kt`). Each call is one JNI call into the app's process.
//!
//! Secrets cross only as return values and arguments of these calls, never in a log line, an error text or a file in
//! the clear: Kotlin encrypts with the Keystore key and writes `files/secrets/<key>.enc` (section 4.5).

/// The Android side. Implementations must not panic: a failure is the documented "nothing" answer.
pub trait Shell: Send + Sync + 'static {
    /// `KeystoreSecrets.get`: the decrypted value, or `None` when there is none or it does not decrypt (Kotlin logs the
    /// key's name and the exception's class, never the value).
    fn secret_get(&self, key: &str) -> Option<String>;
    /// `KeystoreSecrets.put`; `Err` holds the failure's Java class name only (`IllegalStateException`, …).
    fn secret_put(&self, key: &str, value: &str) -> Result<(), String>;
    /// `KeystoreSecrets.remove`.
    fn secret_remove(&self, key: &str);
    /// `KeystoreSecrets.has`: whether `files/secrets/<key>.enc` exists, without decrypting it.
    fn secret_has(&self, key: &str) -> bool;
    /// `CollectJob.bookSoon`: one catch-up run (job 3 or 4) ten minutes on, unless one is booked.
    fn book_soon(&self, why: &str);
    /// `CollectJob.bookRefresh`: the early run (job 5 or 6) for the console with this wire name, `delay_ms` from now,
    /// which starts at `at_ms` (epoch milliseconds, for the log line); `ps5` forces the PSN fetch. True when booked.
    fn book_refresh(&self, console: &str, delay_ms: i64, at_ms: i64, ps5: bool) -> bool;
    /// `CollectJob.catchUp(c, waiting, runningId, what)`: a run asks for its catch-up run.
    fn catch_up(&self, waiting: i32, what: Option<&str>, running_job: i32);
    /// `FileJournal.log`: logcat (tag PlayTracker) and `files/log.txt`. Never a secret.
    fn log(&self, msg: &str);
    /// `TrafficStats.getUidTxBytes` (`sent`) or `getUidRxBytes` for the app's uid; -1 when unknown.
    fn traffic(&self, sent: bool) -> i64;
    /// `AndroidHost.reencodeIcon`: Android's decoder and PNG encoder, or `None` when `png` is not a 144×144 PNG.
    fn reencode_icon(&self, png: &[u8]) -> Option<Vec<u8>>;
}
