//! `report/ReportLink.kt`: the phone-link host checks.

use crate::text::{kt_trim, lowercase};

fn is_label(s: &str) -> bool {
    let b = s.as_bytes();
    (1..=63).contains(&b.len())
        && b.iter()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == b'-')
        && b[0] != b'-'
        && b[b.len() - 1] != b'-'
}

/// `tailscaleHost`: only a full MagicDNS machine name (`machine.tailnet.ts.net`), lower-cased, without a
/// final dot.
pub fn tailscale_host(value: Option<&str>) -> Option<String> {
    let t = kt_trim(value?);
    let host = lowercase(t.strip_suffix('.').unwrap_or(t));
    let parts: Vec<&str> = host.split('.').collect();
    (parts.len() == 4 && is_label(parts[0]) && is_label(parts[1]) && host.ends_with(".ts.net")).then_some(host)
}

/// The host is a local address or a validated MagicDNS name.
pub fn qr(host: &str, port: i32, token: &str) -> Option<super::qr::Code> {
    super::qr::encode(&format!("http://{host}:{port}/?t={token}"))
}

#[cfg(test)]
mod tests {
    use super::tailscale_host;

    #[test]
    fn only_a_full_magic_dns_name() {
        assert_eq!(
            tailscale_host(Some(" Shield.Tail1234.TS.net. ")).as_deref(),
            Some("shield.tail1234.ts.net")
        );
        assert_eq!(tailscale_host(Some("shield.ts.net")), None);
        assert_eq!(tailscale_host(Some("-x.tail.ts.net")), None);
        assert_eq!(tailscale_host(Some("http://x.tail.ts.net")), None);
        assert_eq!(tailscale_host(None), None);
    }
}
