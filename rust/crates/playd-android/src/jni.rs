//! The JNI surface (WP16 R8), written by hand: no `jni` crate (not on WP16's list), only the dozen functions of the
//! VM's tables this needs, by their index in `jni.h`. This is the one module of the workspace with `unsafe` code.
//!
//! **Kotlin to Rust** (`Native.kt`, static methods of `io.github.robhannan.playtracker.android.Native`): `init`,
//! `startReceiver`, `stopReceiver`, `deriveNow`, `ingestInbox`, `collect`, `stopCollect`, `statusJson`, `qrJson`.
//! **Rust to Kotlin** (`NativeShell.kt`, through [`JniShell`]): the [`Shell`] methods.
//!
//! Rules kept throughout:
//! - Text crosses as UTF-8 `byte[]`, never as `jstring`: JNI's strings are modified UTF-8, which writes characters
//!   outside the BMP (emoji in a game title) differently.
//! - No panic crosses into the VM: every entry point runs inside `catch_unwind` and answers its "nothing" value.
//! - A Java exception thrown by a callback is cleared, never described (`ExceptionDescribe` would print it, and an
//!   exception text might name a value); the call then counts as failed.
//! - Threads Rust starts (receiver requests, a run's sources, the debounced derive) attach to the VM as daemons on
//!   their first callback and detach when they end.
//! - Local references made in a callback are deleted before it returns, so a long-lived attached thread does not
//!   collect them.
#![allow(unsafe_code)]

use crate::app::{App, Config};
use crate::shell::Shell;
use crate::status::Job;
use std::cell::Cell;
use std::ffi::{CStr, c_char, c_void};
use std::path::PathBuf;
use std::ptr::null_mut;
use std::sync::atomic::{AtomicPtr, Ordering};
use std::sync::{Arc, OnceLock};

type JInt = i32;
type JLong = i64;
type JBoolean = u8;
type JObject = *mut c_void;
type JClass = JObject;
type JByteArray = JObject;
type JMethodId = *mut c_void;

/// `jvalue`: one argument of a `Call…MethodA`.
#[repr(C)]
#[derive(Clone, Copy)]
union JValue {
    z: JBoolean,
    i: JInt,
    j: JLong,
    l: JObject,
}

/// `JNIEnv`: a pointer to the function table (`JNINativeInterface`).
#[repr(C)]
pub struct JniEnv {
    functions: *const *const c_void,
}

/// `JavaVM`: a pointer to the invocation table (`JNIInvokeInterface`).
#[repr(C)]
pub struct JavaVm {
    functions: *const *const c_void,
}

const JNI_OK: JInt = 0;
const JNI_VERSION_1_6: JInt = 0x0001_0006;

// Indices in `JNINativeInterface` (NDK jni.h; the first four slots are reserved).
const EXCEPTION_CLEAR: usize = 17;
const NEW_GLOBAL_REF: usize = 21;
const DELETE_LOCAL_REF: usize = 23;
const GET_OBJECT_CLASS: usize = 31;
const GET_METHOD_ID: usize = 33;
const CALL_OBJECT_METHOD_A: usize = 36;
const CALL_BOOLEAN_METHOD_A: usize = 39;
const CALL_LONG_METHOD_A: usize = 54;
const CALL_VOID_METHOD_A: usize = 63;
const GET_ARRAY_LENGTH: usize = 171;
const NEW_BYTE_ARRAY: usize = 176;
const GET_BYTE_ARRAY_REGION: usize = 200;
const SET_BYTE_ARRAY_REGION: usize = 208;
const EXCEPTION_CHECK: usize = 228;
// Indices in `JNIInvokeInterface`.
const DETACH_CURRENT_THREAD: usize = 5;
const GET_ENV: usize = 6;
const ATTACH_CURRENT_THREAD_AS_DAEMON: usize = 7;

/// The process's VM, set by `JNI_OnLoad`.
static VM: AtomicPtr<JavaVm> = AtomicPtr::new(null_mut());
/// The process's library state, set by the first `Native.init`.
static APP: OnceLock<Arc<App>> = OnceLock::new();

/// Reads function `index` of a JNI table as a function pointer of type `F`.
///
/// # Safety
/// `table` must point to a live JNI function table, and `F` must be the `extern "C"` signature `jni.h` gives slot
/// `index`.
unsafe fn slot<F: Copy>(table: *const *const c_void, index: usize) -> F {
    // SAFETY: the caller guarantees `table` is a JNI table, which has more than `index` slots of pointer size, so the
    // offset stays inside it.
    let at = unsafe { table.add(index) };
    // SAFETY: `at` points to an initialised slot of that table.
    let p = unsafe { *at };
    // SAFETY: the caller guarantees `F` is that slot's function pointer type, which has a pointer's size and layout.
    unsafe { std::mem::transmute_copy::<*const c_void, F>(&p) }
}

/// Function `index` of the VM's invocation table.
///
/// # Safety
/// `vm` is the process's live `JavaVM` and `F` is slot `index`'s signature (see [`slot`]).
unsafe fn vm_fn<F: Copy>(vm: *mut JavaVm, index: usize) -> F {
    // SAFETY: the caller guarantees `vm` points to the live `JavaVM`, whose first field is its table.
    let table = unsafe { (*vm).functions };
    // SAFETY: forwarded from the caller.
    unsafe { slot(table, index) }
}

/// A thread's `JNIEnv`, valid on that thread only.
#[derive(Clone, Copy)]
struct Env(*mut JniEnv);

impl Env {
    /// # Safety
    /// See [`slot`]; `self.0` is this thread's live `JNIEnv`.
    unsafe fn f<F: Copy>(self, index: usize) -> F {
        // SAFETY: `self.0` is a `JNIEnv` the VM gave this thread, so its first field is the function table.
        let table = unsafe { (*self.0).functions };
        // SAFETY: forwarded from the caller (the signature matches the slot).
        unsafe { slot(table, index) }
    }

    /// `ExceptionCheck`, then `ExceptionClear` without describing it. True when one was pending.
    fn clear_exception(self) -> bool {
        // SAFETY: slot 228 is `jboolean ExceptionCheck(JNIEnv*)`; `self` is this thread's env.
        let check: unsafe extern "C" fn(*mut JniEnv) -> JBoolean = unsafe { self.f(EXCEPTION_CHECK) };
        // SAFETY: calling it with this thread's env, as JNI requires.
        let pending = unsafe { check(self.0) } != 0;
        if pending {
            // SAFETY: slot 17 is `void ExceptionClear(JNIEnv*)`.
            let clear: unsafe extern "C" fn(*mut JniEnv) = unsafe { self.f(EXCEPTION_CLEAR) };
            // SAFETY: this thread's env; clearing a pending exception is always allowed.
            unsafe { clear(self.0) };
        }
        pending
    }

    fn delete_local(self, obj: JObject) {
        if obj.is_null() {
            return;
        }
        // SAFETY: slot 23 is `void DeleteLocalRef(JNIEnv*, jobject)`.
        let del: unsafe extern "C" fn(*mut JniEnv, JObject) = unsafe { self.f(DELETE_LOCAL_REF) };
        // SAFETY: `obj` is a local reference this thread made and has not deleted.
        unsafe { del(self.0, obj) };
    }

    /// A Java `byte[]`'s contents; `None` for null or on an exception.
    fn read_bytes(self, array: JByteArray) -> Option<Vec<u8>> {
        if array.is_null() {
            return None;
        }
        // SAFETY: slot 171 is `jsize GetArrayLength(JNIEnv*, jarray)`.
        let len_of: unsafe extern "C" fn(*mut JniEnv, JObject) -> JInt = unsafe { self.f(GET_ARRAY_LENGTH) };
        // SAFETY: `array` is a live non-null reference to a `byte[]` (the Kotlin signatures say so).
        let n = unsafe { len_of(self.0, array) }.max(0);
        let mut buf = vec![0u8; n as usize];
        // SAFETY: slot 200 is `void GetByteArrayRegion(JNIEnv*, jbyteArray, jsize, jsize, jbyte*)`.
        let get: unsafe extern "C" fn(*mut JniEnv, JObject, JInt, JInt, *mut i8) =
            unsafe { self.f(GET_BYTE_ARRAY_REGION) };
        // SAFETY: `buf` holds exactly `n` bytes, the region asked for, which lies inside the array.
        unsafe { get(self.0, array, 0, n, buf.as_mut_ptr().cast()) };
        (!self.clear_exception()).then_some(buf)
    }

    /// A new Java `byte[]` (a local reference) holding `bytes`; null on failure (with the exception cleared).
    fn new_bytes(self, bytes: &[u8]) -> JByteArray {
        let Ok(n) = JInt::try_from(bytes.len()) else {
            return null_mut();
        };
        // SAFETY: slot 176 is `jbyteArray NewByteArray(JNIEnv*, jsize)`.
        let new: unsafe extern "C" fn(*mut JniEnv, JInt) -> JObject = unsafe { self.f(NEW_BYTE_ARRAY) };
        // SAFETY: this thread's env and a non-negative length.
        let array = unsafe { new(self.0, n) };
        if array.is_null() {
            self.clear_exception();
            return null_mut();
        }
        // SAFETY: slot 208 is `void SetByteArrayRegion(JNIEnv*, jbyteArray, jsize, jsize, const jbyte*)`.
        let set: unsafe extern "C" fn(*mut JniEnv, JObject, JInt, JInt, *const i8) =
            unsafe { self.f(SET_BYTE_ARRAY_REGION) };
        // SAFETY: `array` was just made with `n` elements and `bytes` has `n` bytes.
        unsafe { set(self.0, array, 0, n, bytes.as_ptr().cast()) };
        if self.clear_exception() {
            self.delete_local(array);
            return null_mut();
        }
        array
    }

    fn method(self, class: JClass, name: &CStr, sig: &CStr) -> Option<JMethodId> {
        // SAFETY: slot 33 is `jmethodID GetMethodID(JNIEnv*, jclass, const char*, const char*)`.
        let get: unsafe extern "C" fn(*mut JniEnv, JClass, *const c_char, *const c_char) -> JMethodId =
            unsafe { self.f(GET_METHOD_ID) };
        // SAFETY: `class` is a live class reference; both strings are NUL-terminated and outlive the call.
        let id = unsafe { get(self.0, class, name.as_ptr(), sig.as_ptr()) };
        if id.is_null() || self.clear_exception() {
            None
        } else {
            Some(id)
        }
    }
}

/// Detaches the thread from the VM when it ends, if this module attached it.
struct Attached;

impl Drop for Attached {
    fn drop(&mut self) {
        let vm = VM.load(Ordering::Acquire);
        if vm.is_null() {
            return;
        }
        // SAFETY: `vm` is the VM `JNI_OnLoad` stored, which lives as long as the process; slot 5 is
        // `jint DetachCurrentThread(JavaVM*)`.
        let detach: unsafe extern "C" fn(*mut JavaVm) -> JInt = unsafe { vm_fn(vm, DETACH_CURRENT_THREAD) };
        // SAFETY: this thread was attached by `env()` below and holds no JNI frames now (its Rust code has ended).
        unsafe { detach(vm) };
    }
}

thread_local! {
    static ATTACHED: Cell<Option<Attached>> = const { Cell::new(None) };
}

/// This thread's env: the VM's own threads have one; a thread Rust started is attached on first use.
fn env() -> Option<Env> {
    let vm = VM.load(Ordering::Acquire);
    if vm.is_null() {
        return None;
    }
    let mut env: *mut JniEnv = null_mut();
    // SAFETY: `vm` is the process's VM (see `Attached::drop`); slot 6 is `jint GetEnv(JavaVM*, void**, jint)`.
    let get_env: unsafe extern "C" fn(*mut JavaVm, *mut *mut JniEnv, JInt) -> JInt = unsafe { vm_fn(vm, GET_ENV) };
    // SAFETY: `env` is a valid place for the answer.
    if unsafe { get_env(vm, &mut env, JNI_VERSION_1_6) } == JNI_OK && !env.is_null() {
        return Some(Env(env));
    }
    // SAFETY: slot 7 is `jint AttachCurrentThreadAsDaemon(JavaVM*, JNIEnv**, void*)`.
    let attach: unsafe extern "C" fn(*mut JavaVm, *mut *mut JniEnv, *mut c_void) -> JInt =
        unsafe { vm_fn(vm, ATTACH_CURRENT_THREAD_AS_DAEMON) };
    // SAFETY: this thread is not attached (GetEnv said so); null arguments mean no name or group.
    if unsafe { attach(vm, &mut env, null_mut()) } != JNI_OK || env.is_null() {
        return None;
    }
    ATTACHED.with(|a| a.set(Some(Attached)));
    Some(Env(env))
}

/// `NativeShell`'s instance (a global reference) and its methods' ids, found once at `init`.
struct JniShell {
    shell: JObject,
    secret_get: JMethodId,
    secret_put: JMethodId,
    secret_remove: JMethodId,
    secret_has: JMethodId,
    book_soon: JMethodId,
    book_refresh: JMethodId,
    catch_up: JMethodId,
    log: JMethodId,
    traffic: JMethodId,
    reencode_icon: JMethodId,
}

// SAFETY: a JNI global reference and method ids are valid on every thread of the process (JNI spec, "Global and
// Local References" and "Accessing Fields and Methods"); every use goes through that thread's own env.
unsafe impl Send for JniShell {}
// SAFETY: as above; nothing here is mutated after `init`.
unsafe impl Sync for JniShell {}

enum Ret {
    Object,
    Boolean,
    Long,
    Void,
}

/// What a call returned; `None` when it threw.
enum Out {
    Object(JObject),
    Boolean(bool),
    Long(i64),
    Void,
}

/// One argument as given by a [`Shell`] method; byte arrays are made and deleted around the call.
enum Arg<'a> {
    Bytes(Option<&'a [u8]>),
    Int(i32),
    Long(i64),
    Bool(bool),
}

impl JniShell {
    fn find(env: Env, shell: JObject) -> Option<JniShell> {
        // SAFETY: slot 31 is `jclass GetObjectClass(JNIEnv*, jobject)`.
        let class_of: unsafe extern "C" fn(*mut JniEnv, JObject) -> JClass = unsafe { env.f(GET_OBJECT_CLASS) };
        // SAFETY: `shell` is the non-null local reference `init` received.
        let class = unsafe { class_of(env.0, shell) };
        if class.is_null() {
            env.clear_exception();
            return None;
        }
        let m = |name: &CStr, sig: &CStr| env.method(class, name, sig);
        let found = (|| {
            Some(JniShell {
                shell: null_mut(),
                secret_get: m(c"secretGet", c"([B)[B")?,
                secret_put: m(c"secretPut", c"([B[B)[B")?,
                secret_remove: m(c"secretRemove", c"([B)V")?,
                secret_has: m(c"secretHas", c"([B)Z")?,
                book_soon: m(c"bookSoon", c"([B)V")?,
                book_refresh: m(c"bookRefresh", c"([BJJZ)Z")?,
                catch_up: m(c"catchUp", c"(I[BI)V")?,
                log: m(c"log", c"([B)V")?,
                traffic: m(c"traffic", c"(Z)J")?,
                reencode_icon: m(c"reencodeIcon", c"([B)[B")?,
            })
        })();
        env.delete_local(class);
        let mut found = found?;
        // SAFETY: slot 21 is `jobject NewGlobalRef(JNIEnv*, jobject)`.
        let global: unsafe extern "C" fn(*mut JniEnv, JObject) -> JObject = unsafe { env.f(NEW_GLOBAL_REF) };
        // SAFETY: `shell` is a live reference; the global one is never deleted (it lives as long as the process).
        found.shell = unsafe { global(env.0, shell) };
        (!found.shell.is_null()).then_some(found)
    }

    /// Calls `method` on the shell with `args`; `None` when there is no env, an argument could not be made or the
    /// method threw (cleared, never described).
    fn call(&self, method: JMethodId, ret: Ret, args: &[Arg]) -> Option<Out> {
        let env = env()?;
        let mut made: Vec<JObject> = Vec::new();
        let mut values: Vec<JValue> = Vec::with_capacity(args.len());
        let mut ok = true;
        for a in args {
            values.push(match *a {
                Arg::Bytes(None) => JValue { l: null_mut() },
                Arg::Bytes(Some(b)) => {
                    let arr = env.new_bytes(b);
                    if arr.is_null() {
                        ok = false;
                    }
                    made.push(arr);
                    JValue { l: arr }
                }
                Arg::Int(i) => JValue { i },
                Arg::Long(j) => JValue { j },
                Arg::Bool(z) => JValue { z: z as JBoolean },
            });
        }
        let out = if ok {
            let (this, argv) = (self.shell, values.as_ptr());
            // SAFETY (each arm): the slot is the `Call<Type>MethodA(JNIEnv*, jobject, jmethodID, const jvalue*)` of
            // that return type; `method` was found on the shell's class with a signature of that return type whose
            // parameters are exactly `args`, in order (see `find`), and `values` holds one `jvalue` per parameter.
            let r = match ret {
                Ret::Object => {
                    // SAFETY: see above.
                    let f: unsafe extern "C" fn(*mut JniEnv, JObject, JMethodId, *const JValue) -> JObject =
                        unsafe { env.f(CALL_OBJECT_METHOD_A) };
                    // SAFETY: see above.
                    Out::Object(unsafe { f(env.0, this, method, argv) })
                }
                Ret::Boolean => {
                    // SAFETY: see above.
                    let f: unsafe extern "C" fn(*mut JniEnv, JObject, JMethodId, *const JValue) -> JBoolean =
                        unsafe { env.f(CALL_BOOLEAN_METHOD_A) };
                    // SAFETY: see above.
                    Out::Boolean(unsafe { f(env.0, this, method, argv) } != 0)
                }
                Ret::Long => {
                    // SAFETY: see above.
                    let f: unsafe extern "C" fn(*mut JniEnv, JObject, JMethodId, *const JValue) -> JLong =
                        unsafe { env.f(CALL_LONG_METHOD_A) };
                    // SAFETY: see above.
                    Out::Long(unsafe { f(env.0, this, method, argv) })
                }
                Ret::Void => {
                    // SAFETY: see above.
                    let f: unsafe extern "C" fn(*mut JniEnv, JObject, JMethodId, *const JValue) =
                        unsafe { env.f(CALL_VOID_METHOD_A) };
                    // SAFETY: see above.
                    unsafe { f(env.0, this, method, argv) };
                    Out::Void
                }
            };
            if env.clear_exception() {
                if let Out::Object(o) = r {
                    env.delete_local(o);
                }
                None
            } else {
                Some(r)
            }
        } else {
            None
        };
        for m in made {
            env.delete_local(m);
        }
        out
    }

    /// A call answering `byte[]` (or null): its contents, the local reference deleted.
    fn call_bytes(&self, method: JMethodId, args: &[Arg]) -> Option<Vec<u8>> {
        let Some(Out::Object(o)) = self.call(method, Ret::Object, args) else {
            return None;
        };
        let env = env()?;
        let bytes = env.read_bytes(o);
        env.delete_local(o);
        bytes
    }
}

impl Shell for JniShell {
    fn secret_get(&self, key: &str) -> Option<String> {
        let bytes = self.call_bytes(self.secret_get, &[Arg::Bytes(Some(key.as_bytes()))])?;
        String::from_utf8(bytes).ok()
    }
    fn secret_put(&self, key: &str, value: &str) -> Result<(), String> {
        let args = [Arg::Bytes(Some(key.as_bytes())), Arg::Bytes(Some(value.as_bytes()))];
        match self.call(self.secret_put, Ret::Object, &args) {
            Some(Out::Object(o)) if o.is_null() => Ok(()),
            Some(Out::Object(o)) => {
                let env = env().ok_or("Exception")?;
                let class = env.read_bytes(o).map(|b| String::from_utf8_lossy(&b).into_owned());
                env.delete_local(o);
                Err(class.unwrap_or_else(|| "Exception".into()))
            }
            _ => Err("Exception".into()),
        }
    }
    fn secret_remove(&self, key: &str) {
        self.call(self.secret_remove, Ret::Void, &[Arg::Bytes(Some(key.as_bytes()))]);
    }
    fn secret_has(&self, key: &str) -> bool {
        matches!(
            self.call(self.secret_has, Ret::Boolean, &[Arg::Bytes(Some(key.as_bytes()))]),
            Some(Out::Boolean(true))
        )
    }
    fn book_soon(&self, why: &str) {
        self.call(self.book_soon, Ret::Void, &[Arg::Bytes(Some(why.as_bytes()))]);
    }
    fn book_refresh(&self, console: &str, delay_ms: i64, at_ms: i64, ps5: bool) -> bool {
        let args = [
            Arg::Bytes(Some(console.as_bytes())),
            Arg::Long(delay_ms),
            Arg::Long(at_ms),
            Arg::Bool(ps5),
        ];
        matches!(
            self.call(self.book_refresh, Ret::Boolean, &args),
            Some(Out::Boolean(true))
        )
    }
    fn catch_up(&self, waiting: i32, what: Option<&str>, running_job: i32) {
        let args = [
            Arg::Int(waiting),
            Arg::Bytes(what.map(str::as_bytes)),
            Arg::Int(running_job),
        ];
        self.call(self.catch_up, Ret::Void, &args);
    }
    fn log(&self, msg: &str) {
        self.call(self.log, Ret::Void, &[Arg::Bytes(Some(msg.as_bytes()))]);
    }
    fn traffic(&self, sent: bool) -> i64 {
        match self.call(self.traffic, Ret::Long, &[Arg::Bool(sent)]) {
            Some(Out::Long(n)) => n,
            _ => -1,
        }
    }
    fn reencode_icon(&self, png: &[u8]) -> Option<Vec<u8>> {
        self.call_bytes(self.reencode_icon, &[Arg::Bytes(Some(png))])
    }
}

/// Runs an entry point's body: no panic reaches the VM. It is logged as "`what` failed: RuntimeException" (Kotlin's
/// catch-alls log the exception's class) and answered with `fallback`.
fn guard<T>(what: &str, fallback: T, f: impl FnOnce() -> T) -> T {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)) {
        Ok(v) => v,
        Err(_) => {
            playd_host::journal::log(&format!("{what} failed: RuntimeException"));
            fallback
        }
    }
}

fn app() -> Option<&'static Arc<App>> {
    APP.get()
}

fn text(env: Env, array: JByteArray) -> Option<String> {
    env.read_bytes(array).map(|b| String::from_utf8_lossy(&b).into_owned())
}

/// The VM loads the library (`System.loadLibrary("playd_android")`).
///
/// # Safety
/// Called by the VM with its own `JavaVM`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn JNI_OnLoad(vm: *mut JavaVm, _reserved: *mut c_void) -> JInt {
    VM.store(vm, Ordering::Release);
    JNI_VERSION_1_6
}

/// `Native.init(shell, filesDir, dbPath, buildSteamId, debug)`: the first call in a process makes its state; later
/// calls change nothing. True when the library is ready.
///
/// # Safety
/// Called by the VM on a Java thread with that thread's env and the declared argument types.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn Java_io_github_robhannan_playtracker_android_Native_init(
    env: *mut JniEnv,
    _class: JClass,
    shell: JObject,
    files_dir: JByteArray,
    db_path: JByteArray,
    steam_id: JByteArray,
    debug: JBoolean,
    user_agent: JByteArray,
) -> JBoolean {
    let env = Env(env);
    guard("library start", 0, || {
        if APP.get().is_some() {
            return 1;
        }
        if shell.is_null() {
            return 0;
        }
        let (Some(files), Some(db)) = (text(env, files_dir), text(env, db_path)) else {
            return 0;
        };
        let Some(js) = JniShell::find(env, shell) else { return 0 };
        // Android's `http.agent`, which the Kotlin app's HttpURLConnection sent (see `set_user_agent`).
        playd_host::http_client::set_user_agent(&text(env, user_agent).unwrap_or_default());
        let config = Config {
            files_dir: PathBuf::from(files),
            db_path: PathBuf::from(db),
            debug: debug != 0,
            build_steam_id: text(env, steam_id).unwrap_or_default(),
        };
        let _ = APP.set(Arc::new(App::new(config, Arc::new(js))));
        1
    })
}

/// `Native.startReceiver(port)`.
///
/// # Safety
/// As [`Java_io_github_robhannan_playtracker_android_Native_init`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn Java_io_github_robhannan_playtracker_android_Native_startReceiver(
    _env: *mut JniEnv,
    _class: JClass,
    port: JInt,
) -> JBoolean {
    guard("receiver start", 0, || {
        app().is_some_and(|a| a.start_receiver(port)) as JBoolean
    })
}

/// `Native.stopReceiver()`.
///
/// # Safety
/// As above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn Java_io_github_robhannan_playtracker_android_Native_stopReceiver(
    _env: *mut JniEnv,
    _class: JClass,
) {
    guard("receiver stop", (), || {
        if let Some(a) = app() {
            a.stop_receiver()
        }
    })
}

/// `Native.deriveNow()`.
///
/// # Safety
/// As above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn Java_io_github_robhannan_playtracker_android_Native_deriveNow(
    _env: *mut JniEnv,
    _class: JClass,
) {
    guard("start-up derive", (), || {
        if let Some(a) = app() {
            a.derive_now()
        }
    })
}

/// `Native.ingestInbox()`: how many values were stored.
///
/// # Safety
/// As above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn Java_io_github_robhannan_playtracker_android_Native_ingestInbox(
    _env: *mut JniEnv,
    _class: JClass,
) -> JInt {
    guard("inbox", 0, || app().map_or(0, |a| a.ingest_inbox() as JInt))
}

/// `Native.collect(refreshPsn, jobId, early)`: one run on the calling (job worker) thread; false if it failed.
///
/// # Safety
/// As above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn Java_io_github_robhannan_playtracker_android_Native_collect(
    _env: *mut JniEnv,
    _class: JClass,
    refresh_psn: JBoolean,
    job: JInt,
    early: JBoolean,
) -> JBoolean {
    guard("collect job", 0, || {
        let Some(a) = app() else { return 0 };
        a.collect(refresh_psn != 0, job, early != 0);
        1
    })
}

/// `Native.stopCollect()`.
///
/// # Safety
/// As above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn Java_io_github_robhannan_playtracker_android_Native_stopCollect(
    _env: *mut JniEnv,
    _class: JClass,
) {
    guard("collect stop", (), || {
        if let Some(a) = app() {
            a.stop_collect()
        }
    })
}

/// `Native.statusJson(lastStart, intervalMs, flexMs)`: the status screen's JSON as UTF-8; null when not initialised.
///
/// # Safety
/// As above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn Java_io_github_robhannan_playtracker_android_Native_statusJson(
    env: *mut JniEnv,
    _class: JClass,
    last_start: JLong,
    interval: JLong,
    flex: JLong,
) -> JByteArray {
    let env = Env(env);
    guard("status", null_mut(), || {
        let Some(a) = app() else { return null_mut() };
        let job = Job {
            last_start_ms: last_start,
            interval_ms: interval,
            flex_ms: flex,
        };
        env.new_bytes(a.status(job).as_bytes())
    })
}

/// `Native.qrJson(kind, lan)`: a QR code's JSON as UTF-8 (`status::qr`); null when not initialised.
///
/// # Safety
/// As above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn Java_io_github_robhannan_playtracker_android_Native_qrJson(
    env: *mut JniEnv,
    _class: JClass,
    kind: JByteArray,
    lan: JByteArray,
) -> JByteArray {
    let env = Env(env);
    guard("QR code", null_mut(), || {
        let Some(a) = app() else { return null_mut() };
        let kind = text(env, kind).unwrap_or_default();
        let lan = text(env, lan);
        env.new_bytes(a.qr(&kind, lan.as_deref()).as_bytes())
    })
}
