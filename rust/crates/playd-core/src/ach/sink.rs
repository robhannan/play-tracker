//! `Ach.kt`'s `AchSink`, `PsnHandoff` and `XboxDates.kt`'s `XboxHandoff` (WP16 R5a): what a source hands the collect run
//! besides its observations. The run stores the rows only after the source's own commit worked, and passes the hand-overs
//! to the achievement phase (R5c). R5b's PSN and Xbox sources fill them.
use super::row::AchRow;
use crate::sources::{psn::PsnTitle, xbox::XboxTitle};
use crate::zone::Instant;
use std::fmt;

/// `AchSink`: achievement rows a source saw without an extra request (Xbox), one per game key (a later row replaces an
/// earlier one, keeping its place), and the hand-overs.
#[derive(Default)]
pub struct AchSink {
    rows: Vec<AchRow>,
    pub psn: Option<PsnHandoff>,
    pub xbox: Option<XboxHandoff>,
}

impl AchSink {
    pub fn size(&self) -> usize {
        self.rows.len()
    }

    /// `add`: `rows[source to sourceGameId] = r` (a `LinkedHashMap`: a replaced key keeps its position).
    pub fn add(&mut self, r: AchRow) {
        match self
            .rows
            .iter_mut()
            .find(|x| x.source == r.source && x.source_game_id == r.source_game_id)
        {
            Some(x) => *x = r,
            None => self.rows.push(r),
        }
    }

    /// `drainRows`.
    pub fn drain_rows(&mut self) -> Vec<AchRow> {
        std::mem::take(&mut self.rows)
    }
}

/// `PsnHandoff`: the access token and titles list of a run that fetched from Sony, so the trophy phase needs no second
/// token request. Never stored, never logged: `Debug` shows only the title count.
pub struct PsnHandoff {
    pub access: String,
    pub titles: Vec<PsnTitle>,
    pub now: Instant,
}

impl fmt::Debug for PsnHandoff {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "PsnHandoff({} titles)", self.titles.len())
    }
}

/// `XboxHandoff`: the titles, xuid and requests left this hour, for the unlock-dates fetch. `Debug` never shows the xuid.
pub struct XboxHandoff {
    pub titles: Vec<XboxTitle>,
    pub xuid: String,
    pub remaining: Option<i32>,
    pub now: Instant,
}

impl fmt::Debug for XboxHandoff {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "XboxHandoff({} titles)", self.titles.len())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_later_row_replaces_an_earlier_one_in_place() {
        let mut s = AchSink::default();
        s.add(AchRow::new("xbox", "1", 1, Some(10)));
        s.add(AchRow::new("xbox", "2", 1, Some(10)));
        s.add(AchRow::new("xbox", "1", 5, Some(10)));
        assert_eq!(s.size(), 2);
        let rows = s.drain_rows();
        assert_eq!((rows[0].source_game_id.as_str(), rows[0].earned), ("1", 5));
        assert_eq!(s.size(), 0);
        let h = PsnHandoff {
            access: "fixture-access-not-a-secret".into(),
            titles: vec![],
            now: Instant::of_epoch_second(0),
        };
        assert_eq!(format!("{h:?}"), "PsnHandoff(0 titles)");
    }
}
