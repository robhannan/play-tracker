//! The text UI: status on the top screen, messages on the bottom one.
//! A = upload now, X = pair, Y = check system access, START = exit.

use std::borrow::Cow;

use ctru::applets::swkbd::{Button, Kind, SoftwareKeyboard};
use ctru::console::Console;
use ctru::prelude::*;

use crate::flow::{self, NotYet, Planner, System};
use crate::pairing;
use crate::state::AppState;
use crate::sys::CtrSystem;

pub fn run() {
    let apt = Apt::new().expect("APT");
    let mut hid = Hid::new().expect("HID");
    let gfx = Gfx::new().expect("GFX");
    ctru::set_panic_hook(true);
    let top = Console::new(gfx.top_screen.borrow_mut());
    let bottom = Console::new(gfx.bottom_screen.borrow_mut());

    let mut sys = CtrSystem::new();
    let planner = NotYet;
    let mut state = match flow::load(&mut sys) {
        Ok(s) => s,
        Err(e) => {
            say(&bottom, &e);
            AppState::default()
        }
    };
    let mut pending = pending_days(&mut sys, &planner, &state);
    draw(&top, &sys, &state, &pending);

    while apt.main_loop() {
        hid.scan_input();
        let keys = hid.keys_down();
        if keys.contains(KeyPad::START) {
            break;
        }
        if keys.contains(KeyPad::A) {
            say(&bottom, "Uploading…");
            match flow::upload(&mut sys, &planner, &mut state) {
                Ok(done) => say(
                    &bottom,
                    &format!(
                        "Done: {} days, {} new, {} already there.",
                        done.days, done.stored, done.duplicates
                    ),
                ),
                Err(e) => say(&bottom, &e),
            }
            pending = pending_days(&mut sys, &planner, &state);
            draw(&top, &sys, &state, &pending);
        }
        if keys.contains(KeyPad::X) {
            let message = pair(&apt, &gfx, &mut sys, &mut state);
            draw(&top, &sys, &state, &pending);
            say(&bottom, &message);
        }
        if keys.contains(KeyPad::Y) {
            say(&bottom, "Checking system access…");
            let lines = flow::check(&mut sys);
            bottom.select();
            bottom.clear();
            for line in lines {
                println!("{line}\n");
            }
        }
        gfx.wait_for_vblank();
    }
}

fn pending_days(sys: &mut CtrSystem, planner: &dyn Planner, state: &AppState) -> String {
    let now = sys.now();
    match sys.history() {
        Ok(h) => match planner.pending_days(&h, state.position.as_deref(), now) {
            Ok(n) => n.to_string(),
            Err(_) => format!("? ({} events in the history)", h.len()),
        },
        Err(e) => format!("? (history: {e})"),
    }
}

fn draw(top: &Console, sys: &CtrSystem, state: &AppState, pending: &str) {
    top.select();
    top.clear();
    println!("Playd for 3DS {}\n", env!("CARGO_PKG_VERSION"));
    if sys.homebrew {
        println!("Test run (.3dsx): nothing is kept after exit.\n");
    }
    match &state.address {
        Some(a) if state.is_paired() => println!("Paired with {a}"),
        _ => println!("Not paired: press X"),
    }
    println!("Last upload: {}", state.last_summary.as_deref().unwrap_or("never"));
    println!("Pending days: {pending}");
    println!("Clock: {}\n", sys.now().display());
    println!(" A      upload now");
    println!(" X      pair with Playd");
    println!(" Y      check system access");
    println!(" START  exit");
}

fn say(bottom: &Console, message: &str) {
    bottom.select();
    bottom.clear();
    println!("{message}");
}

/// Asks for the address and the code, then pairs. Returns the message to show.
fn pair(apt: &Apt, gfx: &Gfx, sys: &mut CtrSystem, state: &mut AppState) -> String {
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
        return "Pairing cancelled.".into();
    };
    if let Err(e) = pairing::normalise_address(&address) {
        return e;
    }
    let Some(code) = ask(apt, gfx, Kind::Qwerty, "", "The 8-character code from Playd", 12) else {
        return "Pairing cancelled.".into();
    };
    flow::pair(sys, state, &address, &code).unwrap_or_else(|e| e)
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
