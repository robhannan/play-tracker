//! `playd-3ds`: the crate on the Mac, for `tools/import-3ds` and the cross-check. Reads the files, prints JSON.
//!
//!   playd-3ds observations FILE --console DIR [--date YYYY-MM-DD] [--skip-unnamed]
//!       The observations to send, as one JSON array (what `tools/import-3ds` posts, before it splits it into requests).
//!       Every title sent needs a name: without --skip-unnamed an unnamed title is an error.
//!   playd-3ds plan FILE --console DIR [--date YYYY-MM-DD]
//!       One JSON object for `tools/import-3ds`: the counts it prints, each title's totals and name, and the
//!       observations of the named titles.
//!
//! FILE is the PTM save container as GodMode9 copies it (`1:/data/<id0>/sysdata/00010022/00000000`) or the
//! `PlayHistory.dat` inside it; DIR is the extdata folder `1:/data/<id0>/extdata/00048000/f000000b` (or its `00000000`).
//! --date is the day the observations say they were made (default: today, UTC). Errors go to stderr as
//! `playd-3ds: <message>`, exit status 1 (2 for a usage error).

use std::path::{Path, PathBuf};
use std::process::ExitCode;

use playd_3ds::container::play_history_file;
use playd_3ds::history::{events, plan};
use playd_3ds::names::console_names_from_extdata;
use playd_3ds::observations::{build, json_string, per_title};
use playd_3ds::{Date, Error, Names, Plan, tid_hex};

const USAGE: &str =
    "usage: playd-3ds observations|plan FILE --console F000000B_DIR [--date YYYY-MM-DD] [--skip-unnamed]";

struct Args {
    command: String,
    file: String,
    console: String,
    date: String,
    skip_unnamed: bool,
}

enum Fail {
    Usage(String),
    Run(String),
}

fn args() -> Result<Args, Fail> {
    let mut it = std::env::args().skip(1);
    let usage = || Fail::Usage(USAGE.to_string());
    let command = it
        .next()
        .filter(|c| c == "observations" || c == "plan")
        .ok_or_else(usage)?;
    let (mut file, mut console, mut date, mut skip_unnamed) = (String::new(), String::new(), String::new(), false);
    while let Some(a) = it.next() {
        match a.as_str() {
            "--date" => date = it.next().unwrap_or_default(),
            "--console" => console = it.next().unwrap_or_default(),
            "--skip-unnamed" => skip_unnamed = true,
            _ if a.starts_with("--") || !file.is_empty() => return Err(usage()),
            _ => file = a,
        }
    }
    if file.is_empty() || console.is_empty() {
        return Err(usage());
    }
    if date.is_empty() {
        let secs = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs());
        date = Date::from_days((secs / 86_400).saturating_sub(10_957) as u32).to_string();
    }
    // As tools/import-3ds checked it: the shape only.
    let b = date.as_bytes();
    if b.len() != 10 || b[4] != b'-' || b[7] != b'-' || [0, 1, 2, 3, 5, 6, 8, 9].iter().any(|&i| !b[i].is_ascii_digit())
    {
        return Err(Fail::Usage("--date must be YYYY-MM-DD".to_string()));
    }
    Ok(Args {
        command,
        file,
        console,
        date,
        skip_unnamed,
    })
}

/// The extdata folder's names: DIFF file `n` is `<dir>/00000000/0000000n`, or `<dir>/0000000n` when given the inner folder.
fn names(dir: &str) -> Result<Names, Fail> {
    let d = Path::new(dir);
    let inner: PathBuf = if d.join("00000000").join("00000001").exists() {
        d.join("00000000")
    } else {
        d.to_path_buf()
    };
    let path = |n: u32| inner.join(format!("{n:08x}"));
    console_names_from_extdata(|n| std::fs::read(path(n)).ok()).map_err(|e| {
        Fail::Run(match e {
            Error::MissingFile(n) => {
                format!(
                    "{} is missing (is {dir} the extdata folder f000000b?)",
                    path(n).display()
                )
            }
            Error::NoNameCache => {
                format!("{dir} has no /user/idb.dat and /user/idbt.dat (is it the extdata folder f000000b?)")
            }
            e => e.to_string(),
        })
    })
}

fn load(a: &Args) -> Result<(usize, Plan, Names), Fail> {
    let raw = std::fs::read(&a.file).map_err(|e| Fail::Run(format!("cannot read {}: {e}", a.file)))?;
    let run = |e: Error| Fail::Run(e.to_string());
    let evs = events(&play_history_file(&raw).map_err(run)?).map_err(run)?;
    let p = plan(&evs);
    Ok((evs.len(), p, names(&a.console)?))
}

fn date_or_null(out: &mut String, d: Option<Date>) {
    match d {
        Some(d) => json_string(out, &d.to_string()),
        None => out.push_str("null"),
    }
}

fn plan_json(count: usize, p: &Plan, names: &Names, date: &str) -> String {
    use std::fmt::Write;
    let mut o = String::new();
    let seconds: u64 = p.days.iter().map(|d| d.seconds).sum();
    let _ = write!(o, "{{\"events\":{count},\"last_date\":");
    date_or_null(&mut o, p.last_date);
    let _ = write!(
        o,
        ",\"not_game\":{},\"wrong_clock\":{},\"last_day\":{},\"days\":{},\"seconds\":{seconds},\"first\":",
        p.not_game,
        p.wrong_clock,
        p.last_day,
        p.days.len()
    );
    date_or_null(&mut o, p.days.first().map(|d| d.date));
    o.push_str(",\"last\":");
    date_or_null(&mut o, p.days.last().map(|d| d.date));
    o.push_str(",\"titles\":[");
    for (i, t) in per_title(&p.days).iter().enumerate() {
        if i > 0 {
            o.push(',');
        }
        let _ = write!(
            o,
            "{{\"tid\":\"{}\",\"seconds\":{},\"hours\":{},\"days\":{},\"first\":\"{}\",\"last\":\"{}\",\"name\":",
            tid_hex(t.tid),
            t.seconds,
            t.hours,
            t.days,
            t.first,
            t.last
        );
        match names.get(&t.tid) {
            Some(n) => json_string(&mut o, n),
            None => o.push_str("null"),
        }
        o.push('}');
    }
    let named: Vec<_> = p.days.iter().filter(|d| names.contains_key(&d.tid)).copied().collect();
    let _ = write!(o, "],\"observations\":{}}}", build(&named, names, date));
    o
}

fn run() -> Result<(), Fail> {
    let a = args()?;
    let (count, p, names) = load(&a)?;
    if a.command == "plan" {
        println!("{}", plan_json(count, &p, &names, &a.date));
        return Ok(());
    }
    let unnamed = per_title(&p.days)
        .iter()
        .filter(|t| !names.contains_key(&t.tid))
        .count();
    if unnamed > 0 && !a.skip_unnamed {
        return Err(Fail::Run(format!(
            "{unnamed} titles have no name; pass --skip-unnamed to leave them out"
        )));
    }
    let named: Vec<_> = p.days.iter().filter(|d| names.contains_key(&d.tid)).copied().collect();
    println!("{}", build(&named, &names, &a.date));
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(Fail::Usage(m)) => {
            eprintln!(
                "{}",
                if m.starts_with("usage") {
                    m
                } else {
                    format!("playd-3ds: {m}")
                }
            );
            ExitCode::from(2)
        }
        Err(Fail::Run(m)) => {
            eprintln!("playd-3ds: {m}");
            ExitCode::FAILURE
        }
    }
}
