//! The text UI: status on the top screen, messages on the bottom one, word-wrapped and coloured by `text`.
//! A = upload now, X = pair, Y = check system access, START = exit.

use std::ffi::{CStr, CString};

use ctru::console::Console;
use ctru::prelude::*;

use crate::clock::clock_problem;
use crate::flow::{self, Planner, System};
use crate::pairing;
use crate::planner::Shared;
use crate::state::AppState;
use crate::sys::CtrSystem;
use crate::text::{self, BOTTOM_WIDTH, TOP_WIDTH, Tone, paint, wrap};

pub fn run() {
    // libctru's default service policy stays (wait while a service's port is full): its APT code opens an APT:U
    // session per command, and launching the keyboard with the non-blocking policy froze a real 3DS (WP17 S4).
    let apt = Apt::new().expect("APT");
    let mut hid = Hid::new().expect("HID");
    let gfx = Gfx::new().expect("GFX");
    ctru::set_panic_hook(true);
    let top = Console::new(gfx.top_screen.borrow_mut());
    let bottom = Console::new(gfx.bottom_screen.borrow_mut());

    // Show the screens before touching any system service, and say each start-up step, so a step that stalls on
    // the console is visible instead of the boot logo staying up.
    starting(&top, &bottom, &gfx, "Opening the app's save data...");
    let mut sys = CtrSystem::new();
    let planner = Shared;
    let (mut state, load_error) = match flow::load(&mut sys) {
        Ok(s) => (s, None),
        Err(e) => (AppState::default(), Some(e)),
    };
    starting(&top, &bottom, &gfx, "Reading the play history...");
    let mut pending = pending_days(&mut sys, &planner, &state);
    draw(&top, &sys, &state, &pending);
    match load_error {
        Some(e) => say(&bottom, &[(Tone::Bad, e)]),
        None => say(&bottom, &[]),
    }

    while apt.main_loop() {
        hid.scan_input();
        let keys = hid.keys_down();
        if keys.contains(KeyPad::START) {
            break;
        }
        if keys.contains(KeyPad::A) {
            step(&bottom, &gfx, "Uploading...");
            match flow::upload(&mut sys, &planner, &mut state) {
                Ok(done) => {
                    let mut parts = vec![(Tone::Good, done.headline())];
                    parts.extend(done.note().map(|n| (Tone::Warn, n)));
                    say(&bottom, &parts)
                }
                Err(e) => say(&bottom, &[(text::error_tone(&e), e)]),
            }
            pending = pending_days(&mut sys, &planner, &state);
            draw(&top, &sys, &state, &pending);
        }
        if keys.contains(KeyPad::X) {
            let message = pair(&apt, &gfx, &bottom, &mut sys, &mut state);
            draw(&top, &sys, &state, &pending);
            say(&bottom, &[message]);
        }
        if keys.contains(KeyPad::Y) {
            step(&bottom, &gfx, "Checking system access...");
            let lines: Vec<_> = flow::check(&mut sys)
                .into_iter()
                .map(|l| (text::check_tone(&l), l))
                .collect();
            say(&bottom, &lines);
        }
        gfx.wait_for_vblank();
    }
}

/// A start-up screen: the title and what the app is doing now, presented at once (the console's text is drawn into
/// the framebuffers, which show only after a flush and swap).
fn starting(top: &Console, bottom: &Console, gfx: &Gfx, step: &str) {
    top.select();
    top.clear();
    print!(
        "{}",
        text::title_bar(&format!("Playd for 3DS {}", env!("CARGO_PKG_VERSION")), TOP_WIDTH)
    );
    self::step(bottom, gfx, step);
}

/// Shows what the app is about to do on the bottom screen at once, before a step that might stall.
fn step(bottom: &Console, gfx: &Gfx, what: &str) {
    say(bottom, &[(Tone::Plain, what.to_string())]);
    // SAFETY: plain libctru calls on the screens Gfx set up.
    unsafe {
        ctru_sys::gfxFlushBuffers();
        ctru_sys::gfxSwapBuffers();
    }
    gfx.wait_for_vblank();
}

/// The status line's pending days: the count (bold when there is something to send), or why it is unknown.
fn pending_days(sys: &mut CtrSystem, planner: &dyn Planner, state: &AppState) -> (Tone, String) {
    let now = sys.now();
    match sys.history() {
        Ok(h) => match planner.pending_days(&h, state.position.as_deref(), now) {
            Ok(0) => (Tone::Plain, "0".into()),
            Ok(n) => (Tone::Strong, n.to_string()),
            // A clock problem: the upload (A) says what to do.
            Err(_) => (Tone::Warn, format!("? (set the clock?) {} events", h.len())),
        },
        Err(e) => (Tone::Bad, format!("? (history: {e})")),
    }
}

/// Prints `label` and `value` (in its tone), wrapped to the top screen.
fn line(label: &str, tone: Tone, value: &str) {
    let lines = wrap(&format!("{label}{value}"), TOP_WIDTH);
    for (i, l) in lines.iter().enumerate() {
        match (i, l.strip_prefix(label)) {
            (0, Some(rest)) => println!("{label}{}", paint(tone, rest)),
            _ => println!("{}", paint(tone, l)),
        }
    }
}

fn draw(top: &Console, sys: &CtrSystem, state: &AppState, pending: &(Tone, String)) {
    top.select();
    top.clear();
    print!(
        "{}",
        text::title_bar(&format!("Playd for 3DS {}", env!("CARGO_PKG_VERSION")), TOP_WIDTH)
    );
    if sys.homebrew {
        line("", Tone::Warn, "Test run (.3dsx): nothing is kept after exit.");
        println!();
    }
    match &state.address {
        Some(a) if state.is_paired() => line("", Tone::Good, &format!("Paired with {a}")),
        _ => line("", Tone::Warn, "Not paired: press X"),
    }
    line(
        "Last upload: ",
        Tone::Plain,
        state.last_summary.as_deref().unwrap_or("never"),
    );
    line("Pending days: ", pending.0, &pending.1);
    let now = sys.now();
    let clock = if clock_problem(now, state.last_upload_minutes).is_some() {
        Tone::Warn
    } else {
        Tone::Plain
    };
    line("Clock: ", clock, &now.display());
    println!();
    println!(" A      upload now");
    println!(" X      pair with Playd");
    println!(" Y      check system access");
    println!(" START  exit");
}

/// Clears the bottom screen and shows the parts, each wrapped to its width and in its tone, a blank line between.
fn say(bottom: &Console, parts: &[(Tone, String)]) {
    bottom.select();
    bottom.clear();
    for (i, (tone, message)) in parts.iter().enumerate() {
        if i > 0 {
            println!();
        }
        for l in wrap(message, BOTTOM_WIDTH) {
            println!("{}", paint(*tone, &l));
        }
    }
}

/// Asks for the address and the code, then pairs. Returns the message to show.
fn pair(apt: &Apt, gfx: &Gfx, bottom: &Console, sys: &mut CtrSystem, state: &mut AppState) -> (Tone, String) {
    // Each step is on screen before it runs, so a stall on the console says where.
    step(bottom, gfx, "Opening the keyboard...");
    let initial = state
        .address
        .clone()
        .unwrap_or_else(|| pairing::suggested_address(None));
    let Some(address) = ask(
        apt,
        gfx,
        ctru_sys::SWKBD_TYPE_NORMAL,
        &initial,
        "Playd's address, e.g. http://192.168.1.20:8473",
        64,
    ) else {
        return (Tone::Plain, "Pairing cancelled.".into());
    };
    if let Err(e) = pairing::normalise_address(&address) {
        return (Tone::Warn, e);
    }
    step(bottom, gfx, "Opening the keyboard for the code...");
    let Some(code) = ask(
        apt,
        gfx,
        ctru_sys::SWKBD_TYPE_QWERTY,
        "",
        "The 8-character code from Playd",
        12,
    ) else {
        return (Tone::Plain, "Pairing cancelled.".into());
    };
    step(bottom, gfx, "Pairing with Playd...");
    match flow::pair(sys, state, &address, &code) {
        Ok(m) => (Tone::Good, m),
        Err(e) => (text::error_tone(&e), e),
    }
}

fn ask(_apt: &Apt, _gfx: &Gfx, kind: ctru_sys::SwkbdType, initial: &str, hint: &str, max_len: u16) -> Option<String> {
    // libctru's swkbdInputText, not ctru-rs's Rust copy of it (`SoftwareKeyboard::launch`): with the latter a real 3DS
    // froze as the keyboard opened (WP17 S4), and it never sets the initial text's offset, so `initial` wasn't shown.
    // `_apt` and `_gfx` only show that both are up, which the applet needs.
    let hint = CString::new(hint).ok()?;
    let initial = CString::new(initial).ok()?;
    let mut buf = vec![0u8; usize::from(max_len) * 4 + 1];
    // SAFETY: the state is initialised by swkbdInit; the strings and buffer outlive the call, which copies them.
    let button = unsafe {
        let mut state: ctru_sys::SwkbdState = std::mem::zeroed();
        ctru_sys::swkbdInit(&mut state, kind, 2, i32::from(max_len));
        ctru_sys::swkbdSetHintText(&mut state, hint.as_ptr());
        if !initial.is_empty() {
            ctru_sys::swkbdSetInitialText(&mut state, initial.as_ptr());
        }
        ctru_sys::swkbdInputText(&mut state, buf.as_mut_ptr().cast(), buf.len())
    };
    if button != ctru_sys::SWKBD_BUTTON_RIGHT {
        return None;
    }
    CStr::from_bytes_until_nul(&buf).ok()?.to_str().ok().map(str::to_string)
}
