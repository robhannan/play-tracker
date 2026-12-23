//! Pairing with Playd: the server address and the 8-character code the user types, and the token that comes back
//! (`POST /v1/pair-3ds {"code":"…"}` → `{"token":"…"}`, 401 on a wrong code).

pub const DEFAULT_PORT: u16 = 8473;
pub const CODE_LEN: usize = 8;
/// The code's alphabet: no 0/O, 1/I or L, which look alike.
pub const CODE_ALPHABET: &str = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";

/// Upper-cases the typed code and drops spaces and dashes; an error says what is wrong with it.
pub fn normalise_code(input: &str) -> Result<String, String> {
    let code: String = input
        .chars()
        .filter(|c| !c.is_whitespace() && *c != '-')
        .map(|c| c.to_ascii_uppercase())
        .collect();
    if let Some(bad) = code.chars().find(|c| !CODE_ALPHABET.contains(*c)) {
        return Err(format!("'{bad}' isn't in a pairing code (no 0, O, 1, I or L)."));
    }
    if code.chars().count() != CODE_LEN {
        return Err(format!(
            "The code has {CODE_LEN} characters; this has {}.",
            code.chars().count()
        ));
    }
    Ok(code)
}

/// `192.168.1.20` → `http://192.168.1.20:8473`. Only plain `http://` on the LAN: the 3DS's TLS is too old.
pub fn normalise_address(input: &str) -> Result<String, String> {
    let s = input.trim();
    if s.is_empty() {
        return Err("Type Playd's address, e.g. http://192.168.1.20:8473".into());
    }
    let lower = s.to_ascii_lowercase();
    if lower.starts_with("https://") {
        return Err("Use http://, not https:// (the 3DS can't use Playd's TLS).".into());
    }
    let rest = if lower.starts_with("http://") { &s[7..] } else { s };
    let rest = rest.trim_end_matches('/');
    if rest.contains('/') || rest.contains('?') || rest.contains('#') {
        return Err("Type only the address and port, e.g. http://192.168.1.20:8473".into());
    }
    let (host, port) = match rest.rsplit_once(':') {
        Some((h, p)) => {
            let port: u16 = p.parse().map_err(|_| format!("'{p}' isn't a port number."))?;
            if port == 0 {
                return Err("The port can't be 0.".into());
            }
            (h, port)
        }
        None => (rest, DEFAULT_PORT),
    };
    if host.is_empty() || !host.chars().all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-') {
        return Err(format!("'{host}' isn't a host name or IPv4 address."));
    }
    if host.ends_with('.') || host.contains("..") {
        return Err(format!("'{host}' looks unfinished."));
    }
    Ok(format!("http://{host}:{port}"))
}

/// What the keyboard starts with: the console's own network with the last number left to type. The console's address
/// isn't looked up on the 3DS: opening soc:U for it froze a real console (WP17 S4), so the app passes `None`.
pub fn suggested_address(console_ip: Option<[u8; 4]>) -> String {
    match console_ip {
        Some([a, b, c, _]) if a != 0 => format!("http://{a}.{b}.{c}."),
        _ => "http://192.168.1.".into(),
    }
}

pub fn pair_url(address: &str) -> String {
    format!("{address}/v1/pair-3ds")
}

pub fn time_url(address: &str) -> String {
    format!("{address}/v1/time")
}

pub fn observations_url(address: &str) -> String {
    format!("{address}/v1/observations")
}

/// The pairing request's body. The code is already normalised, so it needs no escaping.
pub fn pair_body(code: &str) -> Vec<u8> {
    format!("{{\"code\":\"{code}\"}}").into_bytes()
}

/// The string value of a top-level `"key"` in a small JSON object; enough for `{"token":"…"}`.
pub fn json_string_field(body: &[u8], key: &str) -> Option<String> {
    let text = std::str::from_utf8(body).ok()?;
    let needle = format!("\"{key}\"");
    let at = text.find(&needle)? + needle.len();
    let rest = text[at..]
        .trim_start()
        .strip_prefix(':')?
        .trim_start()
        .strip_prefix('"')?;
    let mut out = String::new();
    let mut chars = rest.chars();
    loop {
        match chars.next()? {
            '"' => return Some(out),
            '\\' => match chars.next()? {
                '"' => out.push('"'),
                '\\' => out.push('\\'),
                '/' => out.push('/'),
                'n' => out.push('\n'),
                't' => out.push('\t'),
                'u' => {
                    let hex: String = chars.by_ref().take(4).collect();
                    out.push(char::from_u32(u32::from_str_radix(&hex, 16).ok()?)?);
                }
                _ => return None,
            },
            c => out.push(c),
        }
    }
}

/// The number value of a top-level `"key"`, e.g. `stored` in `{"stored":3,"duplicates":0}`.
pub fn json_number_field(body: &[u8], key: &str) -> Option<u64> {
    let text = std::str::from_utf8(body).ok()?;
    let needle = format!("\"{key}\"");
    let at = text.find(&needle)? + needle.len();
    let rest = text[at..].trim_start().strip_prefix(':')?.trim_start();
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn codes() {
        assert_eq!(normalise_code("abcd-efgh").unwrap(), "ABCDEFGH");
        assert_eq!(normalise_code(" 2345 6789 ").unwrap(), "23456789");
        assert!(normalise_code("ABCDEFG").is_err());
        assert!(normalise_code("ABCDEFGHJ").is_err());
        for bad in ["ABCDEFG0", "ABCDEFGO", "ABCDEFG1", "ABCDEFGI", "ABCDEFGL", "ABCDEFG!"] {
            assert!(normalise_code(bad).is_err(), "{bad}");
        }
        assert_eq!(CODE_ALPHABET.len(), 31);
    }

    #[test]
    fn addresses() {
        assert_eq!(normalise_address("192.168.1.20").unwrap(), "http://192.168.1.20:8473");
        assert_eq!(
            normalise_address(" http://192.168.1.20:8473/ ").unwrap(),
            "http://192.168.1.20:8473"
        );
        assert_eq!(
            normalise_address("HTTP://nas.local:9000").unwrap(),
            "http://nas.local:9000"
        );
        for bad in [
            "",
            "https://192.168.1.20:8473",
            "http://192.168.1.:8473",
            "http://192.168.1.20:port",
            "http://192.168.1.20:0",
            "http://192.168.1.20:8473/v1",
            "http://user@host",
        ] {
            assert!(normalise_address(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn suggestions_and_urls() {
        assert_eq!(suggested_address(Some([10, 0, 0, 7])), "http://10.0.0.");
        assert_eq!(suggested_address(Some([0, 0, 0, 0])), "http://192.168.1.");
        assert_eq!(suggested_address(None), "http://192.168.1.");
        assert_eq!(pair_url("http://h:1"), "http://h:1/v1/pair-3ds");
        assert_eq!(observations_url("http://h:1"), "http://h:1/v1/observations");
        assert_eq!(pair_body("ABCDEFGH"), br#"{"code":"ABCDEFGH"}"#);
    }

    #[test]
    fn reads_json_fields() {
        assert_eq!(
            json_string_field(br#"{"token":"abc"}"#, "token").as_deref(),
            Some("abc")
        );
        assert_eq!(
            json_string_field(br#"{ "x":1, "token" : "a\"b\/c\u0041" }"#, "token").as_deref(),
            Some("a\"b/cA")
        );
        assert_eq!(json_string_field(br#"{"token":5}"#, "token"), None);
        assert_eq!(json_string_field(br#"{"token":"unterminated"#, "token"), None);
        assert_eq!(
            json_number_field(br#"{"stored":12,"duplicates":3}"#, "duplicates"),
            Some(3)
        );
        assert_eq!(json_number_field(br#"{"stored": 7}"#, "stored"), Some(7));
        assert_eq!(json_number_field(br#"{}"#, "stored"), None);
    }
}
