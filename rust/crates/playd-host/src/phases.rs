//! The collect run's phases after the sources (WP16 R5a): **stubs for R5c**. Each has the signature its Kotlin object's
//! `run` has, so R5c replaces only the bodies. [`crate::collect::run_with`] calls them in the Kotlin order, with the same
//! time checks: achievements (more than 12 s of the cap left), then derive and story (already whole), then SteamGridDB
//! and IGDB (more than 8 s left each). An `Err` is the Java exception class name to log ("achievements failed: …").
//!
//! Until R5c each stub does nothing, which is what the Kotlin phases do on a server without their keys: no request, no
//! database read or write, no `runs` row.
use crate::Host;
use crate::collect::Phase;
use playd_core::ach::row::AchRow;
use playd_core::ach::sink::{PsnHandoff, XboxHandoff};

/// `AchPhase.run`: Steam achievements and items, the PSN trophy titles and items (with the hand-over's token, or
/// `PsnItemsAuth`'s refresh), Xbox unlock dates (with the hand-over), icons and rarity, inside `AchBudget`. Returns the
/// number of games whose items are still to fetch (a catch-up run is booked when above 0).
///
/// R5c: port `AchPhase.kt` over R2c's planners and parsers (`ach::steam`, `ach::psn`, `ach::items`, `ach::items_psn`,
/// `ach::xbox_dates`) and `Db.kt`'s `commitAch`, `commitAchItems`, `commitIcons`, `commitRarity`, `commitAchDates`,
/// `achItemCands`, `achDatesStored`; budget from `p.rx_so_far` and `p.wall_left_ms`, run rows with `p.host`'s meters.
pub fn achievements(_p: &mut Phase<'_>, _psn: Option<PsnHandoff>, _xbox: Option<XboxHandoff>) -> Result<i32, String> {
    Ok(0)
}

/// `SgdbPhase.run`: SteamGridDB artwork for the games played most recently (40 requests and about 200 KB at most, never
/// past 0.95 MB for the run), behind its lock, key, pause (`blockedUntil`) and byte checks.
///
/// R5c: port `SgdbPhase.kt` over R2d's `art::sgdb` (planner, limits, parsing, picking, `SgdbWrite`) and `playd-db::art`
/// (`replay_art`, `sgdb_tracked` plus the saved and played inputs, `commit_sgdb`). `SgdbPhase.artOptions` is the real
/// [`crate::Catalogue::art_options`].
pub fn sgdb(_p: &mut Phase<'_>) -> Result<(), String> {
    Ok(())
}

/// `IgdbPhase.run`: IGDB details for the library (30 requests and about 300 KB at most), and Discover's daily refresh
/// when `DiscoverStore.due`. Returns the details still to fetch (a catch-up run is booked when above 0).
///
/// R5c: port `IgdbPhase.kt` and `IgdbRun.run` over R2d's `igdb::run` (credentials, `stored_token`, `parse_token`,
/// planner, limits, `IgdbWrite`) and `playd-db::art` (`igdb_plan`, `commit_igdb`), plus `DiscoverStore.refresh`/`due`.
/// `IgdbPhase.ask`/`fetchSaved` are the real [`crate::Catalogue::igdb_ask`] and [`crate::Catalogue::saved_details`].
pub fn igdb(_p: &mut Phase<'_>) -> Result<i32, String> {
    Ok(0)
}

/// `Db.commitAch` for the rows a source handed over (Xbox's title history). Only R5b's Xbox source makes them.
///
/// R5c: port `Db.commitAch` (the `achievements` upsert R4b's `commit_gpg` shares) and store `rows` in one transaction.
pub fn commit_ach_rows(_host: &dyn Host, rows: &[AchRow]) -> Result<(), String> {
    if rows.is_empty() {
        Ok(())
    } else {
        Err("NotImplementedError".into())
    }
}
