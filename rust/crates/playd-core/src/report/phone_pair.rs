//! PhonePair.kt. Only use the phone token for this link.
use super::{qr, report_link};
use crate::text::kt_trim;
use std::net::Ipv4Addr;

pub const SCHEME: &str = "playd-pair";
pub fn lan_host(ip: &str) -> Option<&str> {
    let host = kt_trim(ip);
    let addr = host.parse::<Ipv4Addr>().ok()?;
    let [a, b, ..] = addr.octets();
    (addr.is_private() || (a == 100 && (64..=127).contains(&b))).then_some(host)
}

pub fn link(lan: &str, port: i32, token: &str, tailscale: Option<&str>) -> Option<String> {
    let host = lan_host(lan)?;
    if !(1..=65535).contains(&port)
        || token.len() != 64
        || !token.bytes().all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
    {
        return None;
    }
    let ts = report_link::tailscale_host(tailscale)
        .map(|s| format!("&ts={s}"))
        .unwrap_or_default();
    Some(format!("{SCHEME}://pair?h={host}&p={port}{ts}&t={token}"))
}

pub fn qr(lan: &str, port: i32, token: &str, tailscale: Option<&str>) -> Option<qr::Code> {
    let full = link(lan, port, token, tailscale)?;
    qr::encode(&full).or_else(|| qr::encode(&link(lan, port, token, None)?))
}
