//! `ReplayCover.kt` (WP16 R5c): a game's stored poster streamed for Replay's PNG export, because some art hosts allow
//! display but not canvas access. The address is normalised (`ArtUrls.normalize`: HTTPS on the known art hosts only);
//! no redirect is followed and nothing is cached or decoded. Only a 200 with a raster image type and at most 5 MiB
//! (declared or read) is passed on, with `X-Content-Type-Options: nosniff`; anything else, or an I/O failure before the
//! body, is `None` (the route's 404).
use crate::Response;
use crate::http_client::{ACCEPT, crypto, user_agent};
use playd_core::art::urls;
use playd_core::text::kt_trim;
use std::io::{self, Read, Write};
use std::time::Duration;
use ureq::Agent;
use ureq::tls::{RootCerts, TlsConfig, TlsProvider};

/// `LIMIT`: 5 MiB.
pub const LIMIT: u64 = 5 * 1024 * 1024;
/// The image types passed on (`substringBefore(';').trim().lowercase()` of the answer's type).
pub const TYPES: [&str; 5] = ["image/png", "image/jpeg", "image/webp", "image/avif", "image/gif"];

/// What the connection answered before its body.
pub struct CoverReply {
    pub status: u16,
    /// `contentLengthLong`: `None` when not declared.
    pub content_length: Option<u64>,
    pub content_type: Option<String>,
    pub body: Box<dyn Read + Send>,
}

/// How the cover is fetched: production opens an HTTPS connection; tests answer from memory.
pub trait CoverOpener: Send + Sync {
    /// `Err` is the connection's `IOException`.
    fn open(&self, url: &str) -> io::Result<CoverReply>;
}

/// `ReplayCover.get`.
pub fn get(src: Option<&str>, opener: &dyn CoverOpener) -> Option<Response> {
    let url = urls::normalize(src)?;
    let reply = opener.open(&url).ok()?;
    if reply.status != 200 || reply.content_length.is_some_and(|n| n > LIMIT) {
        return None;
    }
    let raw = reply.content_type?;
    let ty = kt_trim(raw.split(';').next().unwrap_or("")).to_lowercase();
    let ty: &'static str = TYPES.into_iter().find(|t| *t == ty)?;
    let body = reply.body;
    Some(
        Response::stream(ty, move |out: &mut dyn Write| {
            io::copy(&mut body.take(LIMIT), out)?;
            Ok(())
        })
        .header("X-Content-Type-Options", "nosniff"),
    )
}

/// The production opener: `HttpsURLConnection` without redirects or caches, 4 s to connect and 5 s per read.
pub struct HttpsOpener {
    agent: Agent,
}

impl HttpsOpener {
    pub fn new() -> HttpsOpener {
        let tls = TlsConfig::builder()
            .provider(TlsProvider::Rustls)
            .root_certs(RootCerts::WebPki)
            .unversioned_rustls_crypto_provider(crypto())
            .build();
        let read = Some(Duration::from_millis(5_000));
        let agent: Agent = Agent::config_builder()
            .http_status_as_error(false)
            .max_redirects(0)
            .max_redirects_will_error(false)
            .user_agent(user_agent())
            .accept(ACCEPT)
            .max_idle_connections(0)
            .proxy(None)
            .https_only(true)
            .timeout_connect(Some(Duration::from_millis(4_000)))
            .timeout_recv_response(read)
            .timeout_per_read(read)
            .tls_config(tls)
            .build()
            .into();
        HttpsOpener { agent }
    }
}

impl Default for HttpsOpener {
    fn default() -> Self {
        HttpsOpener::new()
    }
}

impl CoverOpener for HttpsOpener {
    fn open(&self, url: &str) -> io::Result<CoverReply> {
        let r = self.agent.get(url).call().map_err(io::Error::other)?;
        let header = |n: &str| r.headers().get(n).and_then(|v| v.to_str().ok()).map(str::to_string);
        let content_length = header("content-length").and_then(|v| v.trim().parse::<u64>().ok());
        let content_type = header("content-type");
        let status = r.status().as_u16();
        Ok(CoverReply {
            status,
            content_length,
            content_type,
            body: Box::new(r.into_body().into_reader()),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    struct Fake {
        reply: Mutex<Option<io::Result<CoverReply>>>,
        asked: Mutex<Vec<String>>,
    }

    impl CoverOpener for Fake {
        fn open(&self, url: &str) -> io::Result<CoverReply> {
            self.asked.lock().unwrap().push(url.to_string());
            self.reply.lock().unwrap().take().unwrap()
        }
    }

    fn fake(status: u16, len: Option<u64>, ty: Option<&str>, body: Vec<u8>) -> Fake {
        Fake {
            reply: Mutex::new(Some(Ok(CoverReply {
                status,
                content_length: len,
                content_type: ty.map(str::to_string),
                body: Box::new(io::Cursor::new(body)),
            }))),
            asked: Mutex::new(Vec::new()),
        }
    }

    const SRC: &str = "https://cdn2.steamgriddb.com/grid/abc.png";

    fn sent(r: Response) -> Vec<u8> {
        let mut out = Vec::new();
        r.write_to(&mut out).unwrap();
        out
    }

    #[test]
    fn streams_an_allowed_image_with_nosniff() {
        let f = fake(200, Some(3), Some(" Image/PNG ; charset=x"), b"png".to_vec());
        let out = String::from_utf8(sent(get(Some(SRC), &f).unwrap())).unwrap();
        assert!(out.starts_with("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\n"));
        assert!(out.contains("X-Content-Type-Options: nosniff\r\n"));
        assert!(out.ends_with("\r\n\r\npng"));
        assert_eq!(*f.asked.lock().unwrap(), vec![SRC.to_string()]);
    }

    #[test]
    fn refuses_other_answers() {
        assert!(get(Some(SRC), &fake(404, None, Some("image/png"), vec![])).is_none());
        assert!(get(Some(SRC), &fake(302, None, Some("image/png"), vec![])).is_none());
        assert!(get(Some(SRC), &fake(200, Some(LIMIT + 1), Some("image/png"), vec![])).is_none());
        assert!(get(Some(SRC), &fake(200, None, Some("image/svg+xml"), vec![])).is_none());
        assert!(get(Some(SRC), &fake(200, None, None, vec![])).is_none());
        let failing = Fake {
            reply: Mutex::new(Some(Err(io::Error::other("refused")))),
            asked: Mutex::new(Vec::new()),
        };
        assert!(get(Some(SRC), &failing).is_none());
    }

    #[test]
    fn asks_nothing_for_an_unknown_address() {
        let f = fake(200, None, Some("image/png"), vec![]);
        assert!(get(Some("http://example.com/a.png"), &f).is_none());
        assert!(get(None, &f).is_none());
        assert!(f.asked.lock().unwrap().is_empty());
    }

    #[test]
    fn stops_at_the_limit() {
        let body = vec![7u8; LIMIT as usize + 10];
        let f = fake(200, None, Some("image/jpeg"), body);
        let out = sent(get(Some(SRC), &f).unwrap());
        let head = out.windows(4).position(|w| w == b"\r\n\r\n").unwrap() + 4;
        assert_eq!((out.len() - head) as u64, LIMIT);
    }
}
