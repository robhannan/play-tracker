//! The 3DS play history, its containers and names (ported from tools/import-3ds.test.ts), and uploads after the first.
//! Made-up events and title ids only; the save image and extdata are built in support/.

mod support;

use playd_3ds::container::{diff_data, disa_partitions, extdata_files, play_history_file, save_files};
use playd_3ds::history::{Credit, credit, entries, events, plan};
use playd_3ds::names::{console_names, console_names_from_extdata};
use playd_3ds::observations::{build, per_title};
use playd_3ds::upload::{Clock, pending};
use playd_3ds::{Date, Day, Error, Names};
use support::*;

fn secs(c: &Credit, tid: u64, date: &str) -> Option<u64> {
    c.seconds.get(&(tid, d(date))).copied()
}

fn bad(msg: &str) -> Error {
    Error::Bad(msg.to_string())
}

#[test]
fn reads_play_history_out_of_the_ptm_save_through_dpfs_copies_and_a_split_block_chain() {
    let ph = play_history(&sample(), 200); // 2408 bytes: five blocks, in two chain nodes
    let image = disa(&save_image(
        &[("Pedometer.dat", b"steps".to_vec()), ("PlayHistory.dat", ph.clone())],
        "SAVE",
        None,
    ));
    let parts = disa_partitions(&image).unwrap();
    assert_eq!(parts.len(), 1);
    let files = save_files(&parts[0], None).unwrap();
    assert_eq!(files.keys().collect::<Vec<_>>(), ["/Pedometer.dat", "/PlayHistory.dat"]);
    assert_eq!(files["/Pedometer.dat"], b"steps");
    assert_eq!(*play_history_file(&image).unwrap(), ph[..]);
    assert_eq!(events(&play_history_file(&image).unwrap()).unwrap(), sample());
    assert_eq!(
        *play_history_file(&ph).unwrap(),
        ph[..],
        "a bare PlayHistory.dat is used as it is"
    );
}

#[test]
fn the_ptm_service_entries_without_a_header_give_the_same_events() {
    let ph = play_history(&sample(), sample().len());
    assert_eq!(entries(&ph[8..]).unwrap(), sample());
    assert_eq!(entries(&[]).unwrap(), []);
    assert_eq!(
        entries(&ph[8..20 + 5]),
        Err(bad("the play history's entries are not 12 bytes each"))
    );
}

#[test]
fn refuses_a_corrupt_partition_table_and_a_file_that_is_not_a_history() {
    let mut image = disa(&save_image(
        &[("PlayHistory.dat", play_history(&sample(), 16))],
        "SAVE",
        None,
    ));
    image[0x200] ^= 1;
    assert_eq!(
        play_history_file(&image).unwrap_err(),
        bad("the save's partition table is corrupt")
    );
    assert_eq!(events(b"not a history").unwrap_err(), bad("not a PlayHistory.dat"));
    let mut short = play_history(&sample(), sample().len());
    put32(&mut short, 4, sample().len() as u32 + 1);
    assert_eq!(
        events(&short).unwrap_err(),
        bad("PlayHistory.dat is shorter than its entry count")
    );
    let other = disa(&save_image(&[("Pedometer.dat", b"steps".to_vec())], "SAVE", None));
    assert_eq!(
        play_history_file(&other).unwrap_err(),
        bad("the save has no PlayHistory.dat (is it sysdata/00010022?)")
    );
}

#[test]
fn a_damaged_container_is_an_error_not_a_panic() {
    let image = disa(&save_image(
        &[("PlayHistory.dat", play_history(&sample(), 200))],
        "SAVE",
        None,
    ));
    // Every prefix, and every single byte changed, either reads or fails with an error; nothing panics.
    for n in (0..image.len()).step_by(7) {
        let _ = play_history_file(&image[..n]);
    }
    for i in 0..image.len() {
        let mut b = image.clone();
        b[i] ^= 0xa5;
        let _ = play_history_file(&b).map(|ph| events(&ph));
    }
}

#[test]
fn time_in_front_counts_time_suspended_under_the_home_menu_does_not_launches_are_sessions() {
    let c = credit(&sample());
    assert_eq!(secs(&c, GAME, "2013-10-14"), Some((90 + 20) * 60));
    assert_eq!(c.launches.get(&(GAME, d("2013-10-14"))), Some(&1));
    assert_eq!(c.seconds.len(), 1);
}

#[test]
fn sleep_is_not_play_and_play_past_midnight_splits_across_the_days() {
    let c = credit(&[
        ev(GAME, "2014-03-01", "23:00", 0),
        ev(SYS, "2014-03-01", "23:10", 8),
        ev(SYS, "2014-03-01", "23:40", 9),
        ev(GAME, "2014-03-02", "00:30", 1),
    ]);
    assert_eq!(secs(&c, GAME, "2014-03-01"), Some((10 + 20) * 60));
    assert_eq!(secs(&c, GAME, "2014-03-02"), Some(30 * 60));
}

#[test]
fn a_clock_change_a_clock_that_went_back_and_a_boot_after_the_battery_ran_out_add_nothing() {
    let c = credit(&[
        ev(GAME, "2011-01-01", "00:00", 0),
        ev(SYS, "2011-01-01", "00:05", 11), // set the clock while playing
        ev(SYS, "2016-05-01", "10:00", 12),
        ev(GAME, "2016-05-01", "10:15", 1),
        ev(GAME2, "2016-05-02", "20:00", 0), // battery runs out with GAME2 open: no close, no power off
        ev(HOME_MENU, "2016-05-04", "08:00", 2),
        ev(HOME_MENU, "2016-05-04", "08:00", 7),
        ev(GAME, "2016-05-04", "08:01", 0),
        ev(GAME, "2016-05-04", "07:00", 5), // clock went back: nothing
    ]);
    assert_eq!(secs(&c, GAME, "2011-01-01"), Some(5 * 60));
    assert_eq!(secs(&c, GAME, "2016-05-01"), Some(15 * 60));
    assert_eq!(secs(&c, GAME2, "2016-05-02"), None);
    assert_eq!(secs(&c, GAME, "2016-05-04"), None);
}

#[test]
fn a_ds_game_is_the_ds_mode_session_after_the_reboot_sleep_excluded() {
    let c = credit(&[
        ev(GAME, "2011-07-23", "10:00", 0),
        ev(GAME, "2011-07-23", "10:10", 1),
        ev(DS, "2011-07-23", "10:10", 0),
        ev(SYS, "2011-07-23", "10:10", 10),
        ev(SYS, "2011-07-23", "10:10", 0),
        ev(SYS, "2011-07-23", "10:20", 8),
        ev(SYS, "2011-07-23", "10:25", 9),
        ev(SYS, "2011-07-23", "10:32", 1),
        ev(HOME_MENU, "2011-07-23", "10:33", 2),
    ]);
    assert_eq!(secs(&c, DS, "2011-07-23"), Some((10 + 7) * 60));
    assert_eq!(c.launches.get(&(DS, d("2011-07-23"))), Some(&1));
    assert_eq!(secs(&c, GAME, "2011-07-23"), Some(10 * 60));
}

#[test]
fn an_applet_opened_over_a_game_counts_for_the_applet_under_its_region_free_id() {
    let c = credit(&[
        ev(GAME, "2013-01-05", "12:00", 0),
        ev(CAMERA, "2013-01-05", "12:10", 2),
        ev(CAMERA, "2013-01-05", "12:15", 3),
        ev(GAME, "2013-01-05", "12:30", 1),
    ]);
    assert_eq!(secs(&c, GAME, "2013-01-05"), Some(25 * 60));
    assert_eq!(secs(&c, 0x0004_0030_0000_9d00, "2013-01-05"), Some(5 * 60));
}

fn plan_events() -> Vec<playd_3ds::Event> {
    vec![
        ev(SETTINGS, "2011-01-01", "00:00", 0), // reset clock, settings: not a game either way
        ev(SETTINGS, "2011-01-01", "00:03", 1),
        ev(GAME, "2011-01-01", "00:04", 0), // reset clock
        ev(GAME, "2011-01-01", "00:34", 1),
        ev(GAME, "2028-12-20", "11:00", 0), // clock in the future
        ev(GAME, "2028-12-20", "11:20", 1),
        ev(SYS, "2028-12-20", "11:21", 11),
        ev(SYS, "2017-10-19", "11:21", 12),
        ev(GAME, "2017-10-19", "12:00", 0),
        ev(GAME, "2017-10-19", "13:00", 1),
        ev(GAME2, "2017-10-19", "13:00", 0), // under a minute
        ev(GAME2, "2017-10-19", "13:00", 1),
        ev(playd_3ds::history::PLAYD_APP, "2017-10-19", "14:00", 0), // the uploader itself: not play
        ev(playd_3ds::history::PLAYD_APP, "2017-10-19", "14:02", 1),
        ev(GAME2, "2017-10-20", "09:00", 0), // the last day
        ev(GAME2, "2017-10-20", "10:00", 1),
    ]
}

#[test]
fn plan_sends_game_days_only_not_system_apps_not_a_wrong_clock_not_the_historys_incomplete_last_day() {
    let p = plan(&plan_events());
    assert_eq!(
        p.days,
        [Day {
            tid: GAME,
            date: d("2017-10-19"),
            seconds: 3600,
            sessions: 1
        }]
    );
    assert_eq!(p.last_date, Some(d("2017-10-20")));
    assert_eq!(p.not_game, (3 + 2) * 60);
    assert_eq!(p.wrong_clock, (30 + 20) * 60);
    assert_eq!(p.last_day, 3600);
    let empty = plan(&[]);
    assert_eq!((empty.days.len(), empty.last_date), (0, None));
}

#[test]
fn observations_daily_import_3ds_platform_nintendo3ds_dedupe_key_per_title_and_day_the_same_on_a_rerun() {
    let mut evs = sample();
    evs.push(ev(GAME, "2013-10-16", "10:00", 0));
    let p = plan(&evs);
    let names = Names::from([(GAME, "Example \"Hunter\"\n\\".to_string())]);
    let obs = build(&p.days, &names, "2026-12-23");
    assert_eq!(
        obs,
        r#"[{"source":"import:3ds","kind":"daily","observed_at":"2026-12-23T12:00:00Z","source_game_id":"3ds:0004000000012300","title":"Example \"Hunter\"\n\\","platform":"nintendo3ds","payload":{"date":"2013-10-14","minutes":110,"sessions":1},"dedupe_key":"import:3ds:0004000000012300:2013-10-14"}]"#
    );
    let keys = |s: &str| {
        s.split("\"dedupe_key\":")
            .skip(1)
            .map(|k| k[..k.find('}').unwrap()].to_string())
            .collect::<Vec<_>>()
    };
    assert_eq!(keys(&build(&p.days, &names, "2026-12-24")), keys(&obs));
    assert!(build(&p.days, &Names::new(), "2026-12-23").contains(r#""title":null"#));
    assert_eq!(build(&[], &names, "2026-12-23"), "[]");
    let t = per_title(&p.days);
    assert_eq!((t.len(), t[0].tid, t[0].hours, t[0].days), (1, GAME, 110.0 / 60.0, 1));
    assert_eq!((t[0].first, t[0].last), (d("2013-10-14"), d("2013-10-14")));
}

#[test]
fn json_strings_escape_as_json_stringify_does() {
    let mut s = String::new();
    playd_3ds::observations::json_string(&mut s, "a\u{1}\u{8}\u{c}\t\r\u{1f}\u{7f}\u{2028}é😀/");
    assert_eq!(s, "\"a\\u0001\\b\\f\\t\\r\\u001f\u{7f}\u{2028}é😀/\"");
}

#[test]
fn a_minute_is_rounded_half_up_and_titles_sort_by_hours_then_id() {
    let day = |tid, date: &str, seconds| Day {
        tid,
        date: d(date),
        seconds,
        sessions: 0,
    };
    assert_eq!(day(GAME, "2012-01-01", 89).minutes(), 1);
    assert_eq!(day(GAME, "2012-01-01", 90).minutes(), 2);
    let t = per_title(&[
        day(GAME2, "2012-01-01", 600),
        day(GAME, "2012-01-02", 600),
        day(CART, "2012-01-01", 60),
    ]);
    assert_eq!(t.iter().map(|t| t.tid).collect::<Vec<_>>(), [GAME, GAME2, CART]);
}

#[test]
fn dates_count_from_2000_01_01_in_the_consoles_local_time() {
    assert_eq!(Date::of_minute(0).to_string(), "2000-01-01");
    assert_eq!(Date::of_minute(at("2026-12-23", "23:59")).to_string(), "2026-12-23");
}

#[test]
fn console_names_the_long_name_with_its_lines_joined_a_ds_titles_publisher_line_dropped() {
    let (idbt, idb) = name_cache(&cache(), 8);
    let expected = Names::from([
        (GAME, "The Example Hunter 3D".to_string()),
        (DS, "Example DS Version".to_string()),
        (DSI, "Exemple".to_string()),
        (CART, "Short Only".to_string()),
        (GAME2, "New Name".to_string()),
    ]);
    assert_eq!(console_names(&idbt, &idb).unwrap(), expected);
    let mut over = idbt.clone();
    put32(&mut over, 0, 9);
    assert_eq!(
        console_names(&over, &idb).unwrap_err(),
        bad("idbt.dat counts more titles than idbt.dat/idb.dat hold")
    );
    assert_eq!(
        console_names(&idbt[..4], &idb).unwrap_err(),
        bad("idbt.dat is too short")
    );
}

#[test]
fn a_name_is_trimmed_as_javascript_trims() {
    // U+FEFF is trimmed (JavaScript's white space, not Rust's), U+0085 is not (Rust's, not JavaScript's).
    let (idbt, idb) = name_cache(&[(GAME, vec![(1, "", "\u{feff} A \u{3000}\n\u{85}B\n \n")])], 1);
    assert_eq!(console_names(&idbt, &idb).unwrap()[&GAME], "A \u{85}B");
}

#[test]
fn console_names_come_out_of_the_f000000b_extdata_vsxe_directory_then_diff_files_by_their_table_index() {
    let (idbt, idb) = name_cache(&cache(), 8);
    let vsxe = vsxe();
    let files = extdata_files(&vsxe).unwrap();
    assert_eq!(
        files.into_iter().collect::<Vec<_>>(),
        [
            ("/user/icon".to_string(), 2),
            ("/user/idb.dat".to_string(), 3),
            ("/user/idbt.dat".to_string(), 4)
        ]
    );
    assert_eq!(diff_data(&diff(&idbt)).unwrap(), idbt);
    let mut broken = diff(&idbt);
    broken[0x400] ^= 1;
    assert_eq!(
        diff_data(&broken).unwrap_err(),
        bad("the extdata file's partition table is corrupt")
    );

    let file = |n: u32| match n {
        1 => Some(diff(&vsxe)),
        3 => Some(diff(&idb)),
        4 => Some(diff(&idbt)),
        _ => None,
    };
    assert_eq!(console_names_from_extdata(file).unwrap()[&DS], "Example DS Version");
    assert_eq!(
        console_names_from_extdata(|n| file(n).filter(|_| n != 3)).unwrap_err(),
        Error::MissingFile(3)
    );
    let no_cache = save_image(&[("icon", vec![0])], "VSXE", Some("user"));
    assert_eq!(
        console_names_from_extdata(|n| (n == 1).then(|| diff(&no_cache))).unwrap_err(),
        Error::NoNameCache
    );
}

// ---- uploads after the first ----

/// A game played an hour a day on each of these dates, and the console used (Settings) on `last`.
fn history(dates: &[&str], last: &str) -> Vec<playd_3ds::Event> {
    let mut evs = Vec::new();
    for date in dates {
        evs.push(ev(GAME, date, "20:00", 0));
        evs.push(ev(GAME, date, "21:00", 1));
    }
    evs.push(ev(SETTINGS, last, "08:00", 0));
    evs
}

fn dates(days: &[Day]) -> Vec<String> {
    days.iter().map(|d| d.date.to_string()).collect()
}

#[test]
fn the_first_upload_sends_every_complete_day_and_remembers_the_day_before_the_last() {
    let p = plan(&history(&["2015-03-01", "2015-03-02", "2015-03-04"], "2015-03-04"));
    let up = pending(&p, None);
    assert_eq!(up.clock, Clock::Ok);
    assert_eq!(
        dates(&up.days),
        ["2015-03-01", "2015-03-02"],
        "2015-03-04 is the incomplete last day"
    );
    assert_eq!(up.sent_through, Some(d("2015-03-03")));
}

#[test]
fn a_later_upload_sends_only_days_after_the_last_one_and_the_day_that_was_incomplete_complete() {
    // At the first upload 2015-03-04 had one hour so far; two more hours were played on it later that evening.
    let first = plan(&history(&["2015-03-01", "2015-03-04"], "2015-03-04"));
    let up1 = pending(&first, None);
    assert_eq!(dates(&up1.days), ["2015-03-01"]);
    let mut evs = history(&["2015-03-01", "2015-03-04"], "2015-03-04");
    evs.extend([ev(GAME, "2015-03-04", "22:00", 0), ev(GAME, "2015-03-04", "23:59", 1)]);
    evs.extend(history(&["2015-03-06"], "2015-03-07"));
    let up2 = pending(&plan(&evs), up1.sent_through);
    assert_eq!(dates(&up2.days), ["2015-03-04", "2015-03-06"]);
    assert_eq!(up2.days[0].minutes(), 60 + 119, "the day goes out once, complete");
    assert_eq!(up2.sent_through, Some(d("2015-03-06")));
    // Nothing new: nothing to send, the same position.
    let up3 = pending(&plan(&evs), up2.sent_through);
    assert_eq!(
        (up3.days.len(), up3.sent_through, up3.clock),
        (0, Some(d("2015-03-06")), Clock::Ok)
    );
}

#[test]
fn a_resend_after_a_lost_answer_repeats_the_same_dedupe_keys() {
    let p = plan(&history(&["2015-03-01", "2015-03-02"], "2015-03-03"));
    let names = Names::from([(GAME, "Example".to_string())]);
    let a = pending(&p, Some(d("2015-02-28")));
    let b = pending(&p, Some(d("2015-02-28"))); // the position was not saved, so the same days go again
    assert_eq!(
        build(&a.days, &names, "2015-03-03"),
        build(&b.days, &names, "2015-03-03")
    );
}

#[test]
fn a_reset_or_backward_clock_sends_nothing_and_keeps_the_position() {
    let reset = plan(&history(&["2015-03-01"], "2011-01-01"));
    let up = pending(&reset, Some(d("2015-02-28")));
    assert_eq!(
        (up.days.len(), up.sent_through, up.clock),
        (0, Some(d("2015-02-28")), Clock::BeforeLaunch)
    );
    let only_reset = plan(&history(&[], "2011-01-01"));
    assert_eq!(pending(&only_reset, None).clock, Clock::BeforeLaunch);
    let behind = plan(&history(&["2015-03-01"], "2015-03-02"));
    let up = pending(&behind, Some(d("2015-03-05")));
    assert_eq!(
        (up.days.len(), up.sent_through, up.clock),
        (0, Some(d("2015-03-05")), Clock::Behind)
    );
    let same = pending(&behind, Some(d("2015-03-02")));
    assert_eq!(
        same.clock,
        Clock::Behind,
        "the last day can't be complete when it was already the day sent through"
    );
    assert_eq!(pending(&plan(&[]), None).sent_through, None);
}
