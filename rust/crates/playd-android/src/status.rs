//! The status screen's content (`MainActivity.show`, `jobText`, `showQr`, `showPairQr`): what the Kotlin views draw,
//! worked out here as `TvStatus` and `Fmt` did in core. Plain JSON for `org.json` on the Kotlin side; no value in it
//! is a secret (a QR code's modules carry a token, as they did when Kotlin drew them, and are never logged).
use crate::host::from_millis;
use crate::shell::Shell;
use playd_core::report::report_data::fmt;
use playd_core::report::tv_status::{State, TvStatus, trend};
use playd_core::report::{phone_pair, qr, report_link};
use playd_db::report_queries;
use playd_host::Host;
use serde_json::{Value, json};

/// The periodic job as Kotlin's JobScheduler and `collect.json` describe it (`jobText`): when it last started (epoch
/// milliseconds, 0 for never) and its period and flex.
#[derive(Clone, Copy, Debug, Default)]
pub struct Job {
    pub last_start_ms: i64,
    pub interval_ms: i64,
    pub flex_ms: i64,
}

/// `{"status": …|null, "observations": n|null, "job": {"last","next_from","next_to"}|null}`.
/// `status` is null when loading failed (`showUnavailable`).
pub fn json(host: &dyn Host, job: Job) -> String {
    let now = host.now();
    let zone = host.zone();
    let expected = host.expected_sources();
    let refs: Vec<&str> = expected.iter().map(String::as_str).collect();
    let status = host
        .db()
        .read(|c| report_queries::load_status(c, now, &zone, &refs))
        .ok()
        .map(|d| tv(&TvStatus::from(&d, &zone)));
    let observations = host
        .db()
        .query("SELECT COUNT(*) FROM observations", &[])
        .ok()
        .and_then(|r| r.first().map(|r| r.long(0)));
    let job = (job.last_start_ms > 0).then(|| {
        let start = from_millis(job.last_start_ms);
        json!({
            "last": format!("{} ({})", fmt::date_time(start, &zone), fmt::ago(start, now)),
            "next_from": fmt::clock(from_millis(job.last_start_ms + job.interval_ms - job.flex_ms), &zone),
            "next_to": fmt::clock(from_millis(job.last_start_ms + job.interval_ms), &zone),
        })
    });
    json!({"status": status, "observations": observations, "job": job}).to_string()
}

/// No database: everything unavailable.
pub fn unavailable() -> String {
    json!({"status": null, "observations": null, "job": null}).to_string()
}

fn tv(s: &TvStatus) -> Value {
    let sources: Vec<Value> = s
        .sources
        .iter()
        .map(|x| {
            json!({
                "label": x.label, "pill": x.pill, "ok": x.ok, "detail": x.detail, "error": x.error, "fix": x.fix,
            })
        })
        .collect();
    json!({
        "updated": s.updated,
        "state": match s.state { State::Ready => "ready", State::Waiting => "waiting", State::Warning => "warning" },
        "week": fmt::minutes(s.week_minutes),
        "delta": s.delta_minutes,
        "trend": trend(s.delta_minutes),
        "comparison": s.comparison,
        "top_game": s.top_game,
        "top_time": s.top_time,
        "games": s.games,
        "days_played": s.days_played,
        "per_day": s.per_day,
        "today": s.today_index,
        "attention": s.attention(),
        "sources": sources,
    })
}

/// The receiver's port (`ReceiverServer.PORT`, 4.4).
pub const PORT: i32 = 8473;

/// A QR code for the status screen: `kind` `report` (the LAN report link, `ReportLink.qr`), `tailscale` (the same
/// link at the `tailscale.host` name) or `pair` (the phone app's pairing link, `PhonePair.qr`). `lan` is the
/// SHIELD's private IPv4 address, found by Kotlin. ([`crate::App::qr`] also answers kind `3ds`, [`pair_3ds`].) The answer is `{"rows":["#..#",…],"host"}` or `{"error"}`:
/// `tailscale` (no valid name stored), `token` (none made yet) or `qr` (too long, or not a private address).
pub fn qr(shell: &dyn Shell, kind: &str, lan: Option<&str>) -> String {
    let get = |k: &str| {
        if playd_core::inbox::is_valid_key(k) {
            shell.secret_get(k)
        } else {
            None
        }
    };
    let err = |e: &str| json!({ "error": e }).to_string();
    let (host, code) = match kind {
        "report" | "tailscale" => {
            let host = if kind == "tailscale" {
                match report_link::tailscale_host(get("tailscale.host").as_deref()) {
                    Some(h) => h,
                    None => return err("tailscale"),
                }
            } else {
                match lan {
                    Some(l) => l.to_string(),
                    None => return err("address"),
                }
            };
            let Some(token) = get(crate::host::RECEIVER_TOKEN) else {
                return err("token");
            };
            (host.clone(), report_link::qr(&host, PORT, &token))
        }
        "pair" => {
            let Some(lan) = lan else { return err("address") };
            let Some(token) = get(crate::host::PHONE_TOKEN) else {
                return err("token");
            };
            let ts = get("tailscale.host");
            (lan.to_string(), phone_pair::qr(lan, PORT, &token, ts.as_deref()))
        }
        _ => return err("kind"),
    };
    match code {
        Some(c) => json!({ "rows": rows(&c), "host": host }).to_string(),
        None => err("qr"),
    }
}

/// The 3DS uploader's pairing code for the status screen (WP17 S1): `{"code","address","minutes"}`, the address being
/// the SHIELD's private IPv4 one and the receiver's port, or `{"error":"address"}` when there is none. Makes a new
/// code (replacing any other) and, the first time, the 3DS's token. The code is shown, never logged.
pub fn pair_3ds(
    secrets: &dyn playd_host::SecretStore,
    lan: Option<&str>,
    now: playd_core::zone::Instant,
    random: &mut dyn FnMut(&mut [u8]),
) -> String {
    let Some(lan) = lan.and_then(phone_pair::lan_host) else {
        return json!({ "error": "address" }).to_string();
    };
    let code = playd_host::pair_3ds::issue(secrets, now, random);
    json!({
        "code": code,
        "address": format!("{lan}:{PORT}"),
        "minutes": playd_core::setup::pair_3ds::VALID / 60,
    })
    .to_string()
}

fn rows(c: &qr::Code) -> Vec<String> {
    c.rows()
}
