//! QrTest, PhoneAppTest and ServerPanelTest. Read the data independently of Grid's layout.
use super::*;
use crate::report::{jvm_json, phone_pair, report_link, server_panel};

#[test]
fn level_m_tables_and_remainders() {
    assert_eq!(
        reed_solomon(
            &[32, 91, 11, 120, 209, 114, 220, 77, 67, 64, 236, 17, 236, 17, 236, 17],
            10
        ),
        [196, 35, 39, 119, 235, 215, 231, 226, 93, 23]
    );
    assert_eq!(
        (0..8).map(format_bits).collect::<Vec<_>>(),
        [
            0b101010000010010,
            0b101000100100101,
            0b101111001111100,
            0b101101101001011,
            0b100010111111001,
            0b100000011001110,
            0b100111110010111,
            0b100101010100000
        ]
    );
    assert_eq!(
        (1..=10).map(capacity).collect::<Vec<_>>(),
        [14, 26, 42, 62, 84, 106, 122, 152, 180, 213]
    );
    assert!(encode(&"a".repeat(214)).is_none());
}

#[test]
fn every_version_matches_kotlin_at_capacity() {
    // Qr.encode("x".repeat(Qr.capacity(v))) in Kotlin, mask and String.hashCode of joined rows.
    let symbols = [
        (0, -1951889050),
        (0, 419547930),
        (0, -1667411064),
        (0, 1174593526),
        (0, 1192978692),
        (3, -158861398),
        (0, -2084035370),
        (2, 1951961612),
        (0, -410927398),
        (0, 1710452920),
    ];
    for (i, expected) in symbols.into_iter().enumerate() {
        let v = i + 1;
        let text = "x".repeat(capacity(v));
        let q = encode(&text).unwrap();
        let n = q.size;
        assert_eq!((v, n), (q.version, 17 + 4 * v));
        assert_eq!(
            (q.mask, jvm_json::string_hash(&q.rows().concat())),
            expected,
            "version {v}"
        );
        for (x, y) in [(0, 0), (n - 7, 0), (0, n - 7)] {
            for dx in 0usize..7 {
                for dy in 0usize..7 {
                    assert_eq!(q.dark(x + dx, y + dy), dx.abs_diff(3).max(dy.abs_diff(3)) != 2)
                }
            }
        }
        for j in 8..n - 8 {
            assert_eq!(q.dark(j, 6), j % 2 == 0);
            assert_eq!(q.dark(6, j), j % 2 == 0)
        }
        assert!(q.dark(8, n - 8));
        assert_eq!(decode(&q).unwrap(), text);
    }
}

fn function(q: &Code, x: usize, y: usize) -> bool {
    let n = q.size;
    if x == 6 || y == 6 || (x <= 8 && y <= 8) || (x >= n - 8 && y <= 8) || (x <= 8 && y >= n - 8) {
        return true;
    }
    if q.version >= 7 && ((x >= n - 11 && y <= 5) || (y >= n - 11 && x <= 5)) {
        return true;
    }
    let centers = match q.version {
        1 => vec![],
        2..=6 => vec![6, n - 7],
        _ => vec![6, n / 2, n - 7],
    };
    for &a in &centers {
        for &b in &centers {
            if (a == 6 || b == 6) && (a != n / 2 && b != n / 2) {
                continue;
            }
            if x.abs_diff(a) <= 2 && y.abs_diff(b) <= 2 {
                return true;
            }
        }
    }
    false
}

fn decode(q: &Code) -> Option<String> {
    let n = q.size;
    let mut bits = vec![];
    let mut up = true;
    let mut right = n - 1;
    while right > 0 {
        if right == 6 {
            right -= 1
        }
        for i in 0..n {
            let y = if up { n - 1 - i } else { i };
            for x in [right, right - 1] {
                if !function(q, x, y) {
                    bits.push(q.dark(x, y) ^ is_masked(q.mask, x, y))
                }
            }
        }
        right = right.saturating_sub(2);
        up = !up;
    }
    let mut words = bits
        .as_chunks::<8>()
        .0
        .iter()
        .map(|chunk| chunk.iter().fold(0u8, |a, &b| (a << 1) | b as u8));
    let (ec, lens, _) = SPECS[q.version - 1];
    let mut blocks = vec![vec![]; lens.len()];
    for i in 0..*lens.iter().max()? {
        for (b, &len) in blocks.iter_mut().zip(lens) {
            if i < len {
                b.push(words.next()?)
            }
        }
    }
    for _ in 0..ec {
        for b in &mut blocks {
            b.push(words.next()?)
        }
    }
    // Evaluate the received polynomial at every root. Any nonzero syndrome is a failed check.
    let mut data = vec![];
    for (b, &len) in blocks.iter().zip(lens) {
        let mut root = 1;
        for _ in 0..ec {
            if b.iter().fold(0, |a, &v| mul(a, root) ^ v) != 0 {
                return None;
            }
            root = mul(root, 2);
        }
        data.extend_from_slice(&b[..len]);
    }
    let mut bits = data
        .iter()
        .flat_map(|v| (0..8).rev().map(move |i| ((v >> i) & 1) as usize));
    let mut read = |n| bits.by_ref().take(n).fold(0, |a, b| (a << 1) | b);
    assert_eq!(read(4), 4);
    let len = read(if q.version == 10 { 16 } else { 8 });
    let bytes = (0..len).map(|_| read(8) as u8).collect();
    assert_eq!(read(4), 0);
    String::from_utf8(bytes).ok()
}

#[test]
fn byte_mode_round_trip_and_corruption() {
    for text in [
        String::new(),
        "a".into(),
        "HELLO WORLD".into(),
        "éè € snowman ☃".repeat(3),
        "x".repeat(15),
        "q".repeat(107),
        "q".repeat(160),
    ] {
        let mut q = encode(&text).unwrap();
        assert_eq!(decode(&q).unwrap(), text);
        let last = q.modules.last_mut().unwrap();
        *last = !*last;
        assert!(decode(&q).is_none());
    }
}

#[test]
fn report_links_and_private_pairing() {
    let token = "ab".repeat(32);
    let q = report_link::qr("192.168.1.40", 8473, &token).unwrap();
    assert_eq!(q.version, 6);
    assert_eq!(decode(&q).unwrap(), format!("http://192.168.1.40:8473/?t={token}"));
    let ts = report_link::tailscale_host(Some(" TV-Room.Example.ts.net. ")).unwrap();
    assert_eq!(
        decode(&report_link::qr(&ts, 8473, &token).unwrap()).unwrap(),
        format!("http://tv-room.example.ts.net:8473/?t={token}")
    );
    for bad in [
        "",
        "tv",
        "tv.ts.net",
        "tv..ts.net",
        "-tv.example.ts.net",
        "tv.example-.ts.net",
        "tv.example.ts.net.evil.org",
        "tv.example.ts.net:8473",
        "http://tv.example.ts.net",
        "evil.org@tv.example.ts.net",
        "evil.org/tv.example.ts.net",
        "evil.org?tv.example.ts.net",
        &format!("{}.example.ts.net", "a".repeat(64)),
    ] {
        assert!(report_link::tailscale_host(Some(bad)).is_none())
    }
    let label = "a".repeat(63);
    let huge = format!("{label}.{label}.ts.net");
    assert!(report_link::qr(&huge, 8473, &token).is_none());
    for bad in [
        "8.8.8.8",
        "172.32.0.1",
        "192.168.1",
        "192.168.01.2",
        "192.168.1.256",
        "host",
        "",
        "100.128.1.2",
    ] {
        assert!(phone_pair::link(bad, 8473, &token, None).is_none())
    }
    assert_eq!(phone_pair::lan_host("100.100.1.2"), Some("100.100.1.2"));
    for (port, t) in [
        (0, token.as_str()),
        (65536, &token),
        (8473, "short"),
        (8473, &token.to_uppercase()),
    ] {
        assert!(phone_pair::link("10.0.0.5", port, t, None).is_none())
    }
    assert_eq!(
        phone_pair::link("172.16.0.9", 8473, &token, Some("evil.com/x?")).unwrap(),
        format!("playd-pair://pair?h=172.16.0.9&p=8473&t={token}")
    );
    let q = phone_pair::qr("192.168.100.200", 65535, &token, Some(&huge)).unwrap();
    assert_eq!(
        decode(&q).unwrap(),
        format!("playd-pair://pair?h=192.168.100.200&p=65535&t={token}")
    );
    let q = server_panel::pair_qr("http://10.0.0.5", &token, Some("Shield.tail1234.ts.net.")).unwrap();
    assert_eq!(
        decode(&q).unwrap(),
        format!("playd-pair://pair?h=10.0.0.5&p=80&ts=shield.tail1234.ts.net&t={token}")
    );
    for url in [
        "https://192.168.1.20",
        "http://playd.local:8473",
        "http://8.8.8.8:8473",
        "http://172.15.0.1:8473",
    ] {
        assert!(server_panel::pair_qr(url, &token, None).is_none())
    }
}

#[test]
fn svg_has_a_quiet_zone_and_draws_every_dark_module() {
    let q = encode("http://192.168.1.20:8473/?code=ABCDEFGH").unwrap();
    let svg = server_panel::svg(&q);
    let n = q.size + 8;
    assert!(
        svg.starts_with("<svg")
            && svg.contains("fill=\"#fff\"")
            && svg.contains("fill=\"#000\"")
            && svg.contains(&format!("viewBox=\"0 0 {n} {n}\""))
    );
    let drawn: usize = svg
        .split('h')
        .filter_map(|s| s.split_once("v1")?.0.parse::<usize>().ok())
        .sum();
    assert_eq!(drawn, q.modules.iter().filter(|&&v| v).count());
}
