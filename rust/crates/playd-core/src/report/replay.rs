//! `report/Replay.kt`, the part the main report uses: [`default_year`]. The Replay itself is R3c's.

use crate::zone::{Instant, Zone};

/// The year the Replay link opens: last year until 14 January, then this year.
pub fn default_year(now: Instant, zone: &Zone) -> i32 {
    let d = now.date(zone);
    if d.month == 1 && d.day <= 14 {
        d.year - 1
    } else {
        d.year
    }
}
