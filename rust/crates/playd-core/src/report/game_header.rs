//! `report/GameHeader.kt`, the parts the main report uses: the header's icons and `PREFERENCE_CSS`. The game page's
//! header itself is R3b's.

use std::sync::LazyLock;

fn icon(path: &str) -> String {
    format!(r#"<svg aria-hidden="true" viewBox="0 0 24 24"><path d="{path}"/></svg>"#)
}

const CALENDAR: &str = "M5 5h14q2 0 2 2v12q0 2-2 2H5q-2 0-2-2V7q0-2 2-2ZM7 3v4M17 3v4M3 10h18";

pub static CLOCK: LazyLock<String> = LazyLock::new(|| icon("M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M12 6v6l4 2"));
pub static CALENDAR_ICON: LazyLock<String> = LazyLock::new(|| icon(CALENDAR));
pub static CALENDAR_CHECK: LazyLock<String> = LazyLock::new(|| icon(&format!("{CALENDAR}M9 15.5l2 2 4-4")));
pub static STAR: LazyLock<String> =
    LazyLock::new(|| icon("M12 2l3.2 6.5 7.2 1-5.2 5.1 1.2 7.1L12 18.3l-6.4 3.4 1.2-7.1-5.2-5.1 7.2-1Z"));
pub static HEART: LazyLock<String> =
    LazyLock::new(|| icon("M12 21S2 15 2 8.5C2 3 8 1 12 6 16 1 22 3 22 8.5 22 15 12 21 12 21Z"));

pub const PREFERENCE_CSS: &str = r#"
.pref-spark{position:absolute;pointer-events:none;width:5px;height:9px;background:currentColor;
 clip-path:polygon(50% 0,65% 35%,100% 50%,65% 65%,50% 100%,35% 65%,0 50%,35% 35%)}
"#;
