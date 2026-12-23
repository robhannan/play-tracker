//! The cross-check: the `playd-3ds` binary on made-up inputs in rust/golden/3ds/input/ against rust/golden/3ds/expected/.
//! `expected/observations.json` was first written by the TypeScript tools/import-3ds (the logic this crate replaced),
//! byte for byte the same as this crate's; tools/import-3ds.test.ts checks the tool's output against the same files.
//! `PLAYD_BLESS=1 cargo test -p playd-3ds` rewrites the inputs from the builders below and the expectations from the binary.

mod support;

use std::path::{Path, PathBuf};
use std::process::Command;

use playd_3ds::Event;
use support::*;

const HOMEBREW: u64 = 0x0004_0000_000f_8000; // an unnamed title (homebrew installed as a CIA)
const BROWSER: u64 = 0x0004_0030_0000_9d02; // an applet

fn golden() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../../golden/3ds")
}

fn bless() -> bool {
    std::env::var_os("PLAYD_BLESS").is_some_and(|v| v == "1")
}

/// A made-up history: three years of play with each rule in it, ending on an incomplete day.
fn history() -> Vec<Event> {
    let mut e = vec![
        ev(GAME, "2011-01-01", "00:04", 0), // a reset clock
        ev(GAME, "2011-01-01", "00:34", 1),
        ev(SYS, "2011-01-01", "00:35", 11),
        ev(SYS, "2012-06-01", "09:00", 12),
        ev(HOME_MENU, "2012-06-01", "09:00", 2),
        ev(GAME, "2012-06-01", "09:01", 0),
        ev(GAME, "2012-06-01", "10:15", 5),
        ev(HOME_MENU, "2012-06-01", "10:15", 6),
        ev(BROWSER, "2012-06-01", "10:16", 2),
        ev(BROWSER, "2012-06-01", "10:40", 3),
        ev(GAME, "2012-06-01", "10:41", 4),
        ev(SYS, "2012-06-01", "23:00", 8),
        ev(SYS, "2012-06-02", "07:00", 9),
        ev(GAME, "2012-06-02", "07:30", 1),
        ev(DS, "2012-06-02", "18:00", 0),
        ev(SYS, "2012-06-02", "18:00", 10),
        ev(SYS, "2012-06-02", "18:01", 0),
        ev(SYS, "2012-06-02", "20:13", 1),
        ev(HOME_MENU, "2012-06-02", "20:14", 2),
        ev(HOMEBREW, "2012-06-03", "12:00", 0),
        ev(HOMEBREW, "2012-06-03", "12:45", 1),
        ev(SETTINGS, "2012-06-03", "13:00", 0),
        ev(SETTINGS, "2012-06-03", "13:07", 1),
    ];
    for (i, date) in ["2013-02-10", "2013-02-11", "2014-12-31"].iter().enumerate() {
        e.push(ev(GAME2, date, "21:00", 0));
        e.push(ev(GAME2, date, &format!("2{}:{}7", 1 + i, i), 1));
        e.push(ev(CART, date, "22:30", 0));
        e.push(ev(CART, date, "23:59", 1));
    }
    e.extend([ev(GAME2, "2015-01-01", "00:10", 0), ev(GAME2, "2015-01-01", "01:00", 1)]); // the last day
    e
}

fn inputs() -> Vec<(&'static str, Vec<u8>)> {
    let ph = play_history(&history(), history().len() + 3);
    let image = disa(&save_image(
        &[("PlayHistory.dat", ph), ("Pedometer.dat", b"steps".to_vec())],
        "SAVE",
        None,
    ));
    let titles: Vec<CacheTitle> = vec![
        (GAME, vec![(1, "Example", "Exemple « Spécial »\n\"3D\" \\ Edition")]),
        (DS, vec![(1, "", "Example DS\nPublisher")]),
        (GAME2, vec![(0, "例", "例のゲーム")]),
        (CART, vec![(1, "Cart", "")]),
    ];
    let (idbt, idb) = name_cache(&titles, titles.len());
    vec![
        ("input/ptm-00010022.disa", image),
        ("input/f000000b/00000000/00000001", diff(&vsxe())),
        ("input/f000000b/00000000/00000003", diff(&idb)),
        ("input/f000000b/00000000/00000004", diff(&idbt)),
    ]
}

fn compare(rel: &str, actual: &[u8]) {
    let path = golden().join(rel);
    if bless() {
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        if std::fs::read(&path).ok().as_deref() != Some(actual) {
            std::fs::write(&path, actual).unwrap();
        }
        return;
    }
    let expected = std::fs::read(&path).unwrap_or_else(|e| panic!("{}: {e}", path.display()));
    assert!(
        expected == actual,
        "{rel} differs:\n{}",
        String::from_utf8_lossy(actual)
    );
}

fn run(args: &[&str]) -> (i32, String, String) {
    let g = golden();
    let out = Command::new(env!("CARGO_BIN_EXE_playd-3ds"))
        .args(args.iter().map(|a| a.replace("{g}", g.to_str().unwrap())))
        .output()
        .unwrap();
    (
        out.status.code().unwrap(),
        String::from_utf8(out.stdout).unwrap(),
        String::from_utf8(out.stderr).unwrap(),
    )
}

#[test]
fn the_binary_gives_the_expected_observations_and_plan_for_the_made_up_inputs() {
    for (rel, bytes) in inputs() {
        compare(rel, &bytes);
    }
    let file = "{g}/input/ptm-00010022.disa";
    let (code, out, err) = run(&[
        "observations",
        file,
        "--console",
        "{g}/input/f000000b",
        "--date",
        "2026-12-23",
        "--skip-unnamed",
    ]);
    assert_eq!((code, err.as_str()), (0, ""));
    compare("expected/observations.json", out.as_bytes());
    let (code, out, _) = run(&[
        "plan",
        file,
        "--console",
        "{g}/input/f000000b/00000000",
        "--date",
        "2026-12-23",
    ]);
    assert_eq!(code, 0);
    compare("expected/plan.json", out.as_bytes());
}

#[test]
fn the_binary_refuses_unnamed_titles_missing_files_and_bad_arguments() {
    let (code, _, err) = run(&[
        "observations",
        "{g}/input/ptm-00010022.disa",
        "--console",
        "{g}/input/f000000b",
    ]);
    assert_eq!(
        (code, err.as_str()),
        (
            1,
            "playd-3ds: 1 titles have no name; pass --skip-unnamed to leave them out\n"
        )
    );
    let (code, _, err) = run(&["plan", "{g}/input/ptm-00010022.disa", "--console", "{g}/input"]);
    let g = golden();
    let g = g.to_str().unwrap();
    assert_eq!(
        (code, err),
        (
            1,
            format!("playd-3ds: {g}/input/00000001 is missing (is {g}/input the extdata folder f000000b?)\n")
        )
    );
    let (code, _, err) = run(&["plan", "{g}/expected/plan.json", "--console", "{g}/input/f000000b"]);
    assert_eq!((code, err.as_str()), (1, "playd-3ds: not a PlayHistory.dat\n"));
    let (code, _, err) = run(&["plan", "x", "--console", "y", "--date", "2026-1-01"]);
    assert_eq!((code, err.as_str()), (2, "playd-3ds: --date must be YYYY-MM-DD\n"));
    let (code, _, _) = run(&["plan", "x"]);
    assert_eq!(code, 2);
}

#[test]
fn the_extdata_folder_with_a_name_cache_missing_from_its_directory() {
    let dir = scratch("no-name-cache");
    std::fs::create_dir_all(dir.join("00000000")).unwrap();
    let vsxe = save_image(&[("icon", vec![0])], "VSXE", Some("user"));
    std::fs::write(dir.join("00000000/00000001"), diff(&vsxe)).unwrap();
    let d = dir.to_str().unwrap();
    let (code, _, err) = run(&["plan", "{g}/input/ptm-00010022.disa", "--console", d]);
    assert_eq!(
        (code, err),
        (
            1,
            format!("playd-3ds: {d} has no /user/idb.dat and /user/idbt.dat (is it the extdata folder f000000b?)\n")
        )
    );
}
