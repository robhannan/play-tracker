//! The text UI: status on the top screen, messages on the bottom one, word-wrapped and coloured by `text`.
//! A = upload now, X = pair, Y = check system access, START = exit.

use std::borrow::Cow;

use ctru::applets::swkbd::{Button, Kind, SoftwareKeyboard};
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
    // Ask for services without waiting: by default libctru's srvGetServiceHandle blocks while a service's port is
    // full, and on the console that left the app stuck on the boot logo (WP17 S4). Non-blocking, a busy service is an
    // error the app reports (and, for ptm:play, falls back from to PTM's save).
    // SAFETY: a plain libctru setting, before any service is opened here.
    unsafe { ctru_sys::srvSetBlockingPolicy(true) };
    let apt = Apt::new().expect("APT");
    let mut hid = Hid::new().expect("HID");
    let gfx = Gfx::new().expect("GFX");
    ctru::set_panic_hook(true);
    let top = Console::new(gfx.top_screen.borrow_mut());
    let bottom = Console::new(gfx.bottom_screen.borrow_mut());

    // Show the screens before touching any system service, and say each start-up step, so a step that stalls on
    // the console is visible instead of the boot logo staying up.
    starting(&top, &bottom, &gfx, "Opening the app's save data…");
    let mut sys = CtrSystem::new();
    let planner = Shared;
    let (mut state, load_error) = match flow::load(&mut sys) {
        Ok(s) => (s, None),
        Err(e) => (AppState::default(), Some(e)),
    };
    starting(&top, &bottom, &gfx, "Reading the play history…");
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
            say(&bottom, &[(Tone::Plain, "Uploading…".into())]);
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
            let message = pair(&apt, &gfx, &mut sys, &mut state);
            draw(&top, &sys, &state, &pending);
            say(&bottom, &[message]);
        }
        if keys.contains(KeyPad::Y) {
            say(&bottom, &[(Tone::Plain, "Checking system access…".into())]);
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
    say(bottom, &[(Tone::Plain, step.to_string())]);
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
fn pair(apt: &Apt, gfx: &Gfx, sys: &mut CtrSystem, state: &mut AppState) -> (Tone, String) {
    let initial = state
        .address
        .clone()
        .unwrap_or_else(|| pairing::suggested_address(sys.console_ip()));
    let Some(address) = ask(
        apt,
        gfx,
        Kind::Normal,
        &initial,
        "Playd's address, e.g. http://192.168.1.20:8473",
        64,
    ) else {
        return (Tone::Plain, "Pairing cancelled.".into());
    };
    if let Err(e) = pairing::normalise_address(&address) {
        return (Tone::Warn, e);
    }
    let Some(code) = ask(apt, gfx, Kind::Qwerty, "", "The 8-character code from Playd", 12) else {
        return (Tone::Plain, "Pairing cancelled.".into());
    };
    match flow::pair(sys, state, &address, &code) {
        Ok(m) => (Tone::Good, m),
        Err(e) => (text::error_tone(&e), e),
    }
}

fn ask(apt: &Apt, gfx: &Gfx, kind: Kind, initial: &str, hint: &str, max_len: u16) -> Option<String> {
    let mut keyboard = SoftwareKeyboard::new(kind, ctru::applets::swkbd::ButtonConfig::LeftRight);
    keyboard.set_max_text_len(max_len);
    keyboard.set_hint_text(Some(hint));
    if !initial.is_empty() {
        keyboard.set_initial_text(Some(Cow::Owned(initial.to_string())));
    }
    match keyboard.launch(apt, gfx) {
        Ok((text, Button::Right)) => Some(text),
        _ => None,
    }
}
