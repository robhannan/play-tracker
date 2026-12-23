//! `tools/story-coverage`'s classifier run: reads the JSON input the tool built from a pulled `play.db` (a private temp file,
//! never in the repo) and prints [`story_coverage::report`] to stdout. Personal output: the tool shows it in the terminal only.
//!
//!     cargo run --quiet --locked -p playd-core --example story_coverage -- <in.json>

use playd_core::ach::story_coverage;
use playd_core::json::JsonObject;

fn main() {
    let Some(path) = std::env::args_os().nth(1) else {
        eprintln!("usage: story_coverage <in.json>");
        std::process::exit(2);
    };
    let text = std::fs::read_to_string(&path).unwrap_or_else(|e| {
        eprintln!("story_coverage: {e}");
        std::process::exit(1);
    });
    let input: JsonObject = serde_json::from_str(&text).unwrap_or_else(|e| {
        eprintln!("story_coverage: the input is not a JSON object: {e}");
        std::process::exit(1);
    });
    match story_coverage::report(&input) {
        Ok(report) => print!("{report}"),
        Err(e) => {
            eprintln!("story_coverage: {e}");
            std::process::exit(1);
        }
    }
}
