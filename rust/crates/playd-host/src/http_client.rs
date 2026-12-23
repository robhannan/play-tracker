//! `UrlHttp` (`core/host/Http.kt`; WP16 R5a): the outbound client behind [`Http`], on `ureq` with rustls (ring) and the
//! Mozilla roots built in. It keeps `HttpURLConnection`'s meanings where a source can see them:
//! - connect and read timeouts (10 s and 15 s, or the request's own), `Accept-Encoding: gzip` decoded with flate2;
//! - bodies capped at 4 MiB (2xx) or 4 KiB (anything else), decoded as UTF-8 with replacement;
//! - redirects followed only when the request asks, only for 300–307 (not 304, 305 or 306), only to the same scheme, at
//!   most 20, a POST becoming a GET except on 307, every header kept; otherwise the 3xx comes back as a failure;
//! - response headers lower-cased, the first of repeated ones kept, `Set-Cookie` lines in the JDK's order (each spelling's
//!   lines last first), `Retry-After` the last one sent;
//! - a 429 as [`HttpResult::RateLimited`], no response as [`HttpResult::NetworkError`] named like the Java exception;
//! - a minimum gap between requests to one host (`min_spacing_ms`, one second for PSN and Nintendo), per client.
//!
//! The collect run's 20 s source limit is a [`Cancel`] flag: a cancelled client sends nothing more and cuts its spacing
//! sleep short (Kotlin interrupts the source's thread). Errors never carry a URL, header or body.
use flate2::read::GzDecoder;
use playd_core::http::{Http, HttpRequest, HttpResult, parse_retry_after};
use playd_core::zone::Instant;
use std::collections::{BTreeMap, HashMap};
use std::io::{self, Read};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock, PoisonError};
use std::time::Duration;
use ureq::Agent;
use ureq::http::{Method, Request};
use ureq::tls::{RootCerts, TlsConfig, TlsProvider};

/// `MAX_OK`.
pub const MAX_OK: usize = 4 * 1024 * 1024;
/// `MAX_ERR`.
pub const MAX_ERR: usize = 4 * 1024;
/// `HttpURLConnection`'s `http.maxRedirects` default.
pub const MAX_REDIRECTS: usize = 20;
/// The JVM's own request headers, kept so the unofficial APIs see what they saw from the Kotlin server.
pub(crate) const USER_AGENT: &str = "Java/17";
pub(crate) const ACCEPT: &str = "text/html, image/gif, image/jpeg, */*; q=0.2";

/// The User-Agent a host sets once at start in place of [`USER_AGENT`]. The SHIELD's Kotlin app sent Android's own
/// (`http.agent`, `Dalvik/2.1.0 (Linux; U; Android 11; …)`), and EA's GraphQL edge stalls `Java/17` until the read times
/// out, so the Android library passes Android's here (WP16 R8).
static USER_AGENT_OVERRIDE: std::sync::OnceLock<String> = std::sync::OnceLock::new();

/// Sets the process's User-Agent for clients built after this call. Blank is ignored; only the first call counts.
pub fn set_user_agent(ua: &str) {
    if !ua.trim().is_empty() {
        let _ = USER_AGENT_OVERRIDE.set(ua.to_string());
    }
}

/// The User-Agent clients send: [`set_user_agent`]'s, else [`USER_AGENT`].
pub(crate) fn user_agent() -> &'static str {
    USER_AGENT_OVERRIDE.get().map_or(USER_AGENT, String::as_str)
}

/// A cancellation flag shared by a source's client and the collect run (Kotlin's thread interrupt).
#[derive(Clone, Default, Debug)]
pub struct Cancel(Arc<AtomicBool>);

impl Cancel {
    pub fn cancel(&self) {
        self.0.store(true, Ordering::Release)
    }
    pub fn is_cancelled(&self) -> bool {
        self.0.load(Ordering::Acquire)
    }
    /// Sleeps `ms`, waking early when cancelled; false when cancelled.
    pub fn sleep(&self, ms: u64) -> bool {
        let end = std::time::Instant::now() + Duration::from_millis(ms);
        loop {
            if self.is_cancelled() {
                return false;
            }
            let now = std::time::Instant::now();
            if now >= end {
                return true;
            }
            std::thread::sleep((end - now).min(Duration::from_millis(50)));
        }
    }
}

/// The client: one per collect run (or per receiver request, `UrlHttp(5_000, 8_000)`), shared by its sources and phases
/// through [`UrlHttp::handle`], so the per-host spacing spans the run.
pub struct UrlHttp {
    agent: Agent,
    connect_ms: u64,
    read_ms: u64,
    last_by_host: Mutex<HashMap<String, std::time::Instant>>,
    clock: Box<dyn Fn() -> Instant + Send + Sync>,
}

/// rustls's ring provider. Deprecated since 0.23.48 only because ring has no post-quantum key exchange; the alternative,
/// aws-lc-rs, needs CMake and a C toolchain in the image and is not on WP16's list. Classic X25519/P-256 is what the
/// JVM's TLS offers too.
#[allow(deprecated)]
pub(crate) fn crypto() -> Arc<rustls::crypto::CryptoProvider> {
    static P: OnceLock<Arc<rustls::crypto::CryptoProvider>> = OnceLock::new();
    P.get_or_init(|| Arc::new(rustls::crypto::ring::default_provider()))
        .clone()
}

impl UrlHttp {
    /// `UrlHttp()`: 10 s to connect, 15 s per read.
    pub fn new() -> Arc<UrlHttp> {
        UrlHttp::with_timeouts(10_000, 15_000)
    }

    /// `UrlHttp(connectTimeoutMs, readTimeoutMs)`.
    pub fn with_timeouts(connect_ms: u64, read_ms: u64) -> Arc<UrlHttp> {
        let tls = TlsConfig::builder()
            .provider(TlsProvider::Rustls)
            .root_certs(RootCerts::WebPki)
            .unversioned_rustls_crypto_provider(crypto())
            .build();
        let agent: Agent = Agent::config_builder()
            .http_status_as_error(false)
            .max_redirects(0)
            .max_redirects_will_error(false)
            .user_agent(user_agent())
            .accept(ACCEPT)
            .accept_encoding("gzip")
            // `conn.disconnect()` after every request: no connection is kept for the next one.
            .max_idle_connections(0)
            .allow_non_standard_methods(true)
            // The JVM ignores HTTP_PROXY and friends (only `-Dhttp.proxyHost`, which the image never sets).
            .proxy(None)
            .tls_config(tls)
            .build()
            .into();
        Arc::new(UrlHttp {
            agent,
            connect_ms,
            read_ms,
            last_by_host: Mutex::new(HashMap::new()),
            clock: Box::new(crate::now),
        })
    }

    /// A handle for one user of the client (a source, a phase), cancelled through `cancel`.
    pub fn handle(self: &Arc<Self>, cancel: Cancel) -> Client {
        Client {
            inner: self.clone(),
            cancel,
        }
    }

    /// `request`.
    pub fn send(&self, req: &HttpRequest, cancel: &Cancel) -> HttpResult {
        let Some(url) = Url::parse(&req.url) else {
            return net("MalformedURL");
        };
        if url.scheme != "http" && url.scheme != "https" {
            return net("BadScheme");
        }
        if cancel.is_cancelled() {
            return net("InterruptedIOException");
        }
        if req.min_spacing_ms > 0 && !self.space(&url.host, req.min_spacing_ms as u64, cancel) {
            return net("InterruptedIOException");
        }
        let timeout = req.timeout_ms.map(|t| t.max(0) as u64);
        let connect = timeout.unwrap_or(self.connect_ms);
        let read = timeout.unwrap_or(self.read_ms);
        let mut method = req.method.clone();
        let mut body = req.body.clone();
        let mut current = url.clone();
        let mut redirects = 0;
        let response = loop {
            let mut response = match self.call(&current, &method, &req.headers, body.as_deref(), connect, read) {
                Ok(r) => r,
                Err(what) => return net(what),
            };
            let status = response.status().as_u16();
            let target = (req.follow_redirects && follows(status))
                .then(|| first_header(&response, "location"))
                .flatten()
                .and_then(|l| current.resolve(&l))
                .filter(|t| t.scheme == current.scheme);
            let Some(target) = target else { break response };
            redirects += 1;
            if redirects > MAX_REDIRECTS {
                return net("ProtocolException");
            }
            // Drain what is left of this answer, as HttpURLConnection does before the next hop.
            let _ = io::copy(
                &mut response.body_mut().as_reader().take(MAX_ERR as u64),
                &mut io::sink(),
            );
            if method == "POST" && status != 307 {
                method = "GET".into();
                body = None;
            }
            current = target;
        };
        if req.min_spacing_ms > 0 {
            self.stamp(&url.host);
        }
        self.answer(response)
    }

    fn call(
        &self,
        url: &Url,
        method: &str,
        headers: &[(String, String)],
        body: Option<&[u8]>,
        connect_ms: u64,
        read_ms: u64,
    ) -> Result<ureq::http::Response<ureq::Body>, &'static str> {
        let method = Method::from_bytes(method.as_bytes()).map_err(|_| "ProtocolException")?;
        let mut builder = Request::builder().method(method).uri(url.text.as_str());
        for (k, v) in headers {
            builder = builder.header(k.as_str(), v.as_str());
        }
        let read = Some(Duration::from_millis(read_ms));
        let result = match body {
            Some(b) => {
                let request = builder.body(b.to_vec()).map_err(|_| "MalformedURL")?;
                let request = self.configure(request, connect_ms, read);
                self.agent.run(request)
            }
            None => {
                let request = builder.body(()).map_err(|_| "MalformedURL")?;
                let request = self.configure(request, connect_ms, read);
                self.agent.run(request)
            }
        };
        result.map_err(|e| exception(&e))
    }

    fn configure<S: ureq::AsSendBody>(
        &self,
        request: Request<S>,
        connect_ms: u64,
        read: Option<Duration>,
    ) -> Request<S> {
        self.agent
            .configure_request(request)
            .timeout_connect(Some(Duration::from_millis(connect_ms)))
            .timeout_recv_response(read)
            .timeout_per_read(read)
            .timeout_recv_body(None)
            .build()
    }

    fn answer(&self, mut response: ureq::http::Response<ureq::Body>) -> HttpResult {
        let status = i32::from(response.status().as_u16());
        let mut headers = BTreeMap::new();
        for (name, value) in response.headers() {
            let value = String::from_utf8_lossy(value.as_bytes()).into_owned();
            headers.entry(name.as_str().to_string()).or_insert(value);
        }
        // `headerFields` keeps each spelling of a name apart; ureq's `http` lower-cases them, so all lines are one spelling.
        let set_cookies: Vec<String> = response
            .headers()
            .get_all("set-cookie")
            .iter()
            .rev()
            .map(|v| String::from_utf8_lossy(v.as_bytes()).into_owned())
            .collect();
        let retry_after = response
            .headers()
            .get_all("retry-after")
            .iter()
            .next_back()
            .map(|v| String::from_utf8_lossy(v.as_bytes()).into_owned());
        let gzip = headers
            .get("content-encoding")
            .is_some_and(|e| e.eq_ignore_ascii_case("gzip"));
        let max = if (200..=299).contains(&status) { MAX_OK } else { MAX_ERR };
        let body = match read_body(response.body_mut().as_reader(), gzip, max) {
            Ok(b) => b,
            Err(what) => return net(what),
        };
        match status {
            200..=299 => HttpResult::Ok {
                status,
                body,
                headers,
                set_cookies,
            },
            429 => HttpResult::RateLimited {
                retry_after_seconds: parse_retry_after(retry_after.as_deref(), (self.clock)()),
            },
            _ => HttpResult::Failure { status, body, headers },
        }
    }

    /// `space`: waits out the rest of the host's gap; false when cancelled meanwhile.
    fn space(&self, host: &str, gap_ms: u64, cancel: &Cancel) -> bool {
        let last = self
            .last_by_host
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .get(host)
            .copied();
        match last {
            Some(t) => {
                let due = t + Duration::from_millis(gap_ms);
                let now = std::time::Instant::now();
                now >= due || cancel.sleep((due - now).as_millis() as u64)
            }
            None => true,
        }
    }

    fn stamp(&self, host: &str) {
        self.last_by_host
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(host.to_string(), std::time::Instant::now());
    }
}

/// One user's view of a [`UrlHttp`]: the [`Http`] the sources and phases are given.
pub struct Client {
    inner: Arc<UrlHttp>,
    cancel: Cancel,
}

impl Http for Client {
    fn request(&mut self, req: &HttpRequest) -> HttpResult {
        self.inner.send(req, &self.cancel)
    }
}

fn net(what: &str) -> HttpResult {
    HttpResult::NetworkError { what: what.into() }
}

/// `HttpURLConnection.followRedirect`'s codes.
fn follows(status: u16) -> bool {
    (300..=307).contains(&status) && !matches!(status, 304..=306)
}

fn first_header(r: &ureq::http::Response<ureq::Body>, name: &str) -> Option<String> {
    r.headers()
        .get(name)
        .map(|v| String::from_utf8_lossy(v.as_bytes()).into_owned())
}

/// `read`: at most `max` bytes (decoded, for gzip), then UTF-8 with replacement.
fn read_body(input: impl Read, gzip: bool, max: usize) -> Result<String, &'static str> {
    let mut out = Vec::new();
    let r = if gzip {
        GzDecoder::new(input).take(max as u64).read_to_end(&mut out)
    } else {
        input.take(max as u64).read_to_end(&mut out)
    };
    match r {
        Ok(_) => Ok(String::from_utf8_lossy(&out).into_owned()),
        Err(e) if gzip && e.kind() == io::ErrorKind::UnexpectedEof => Err("EOFException"),
        Err(e) if gzip && e.kind() == io::ErrorKind::InvalidInput => Err("ZipException"),
        Err(e) if gzip && e.kind() == io::ErrorKind::InvalidData => Err("ZipException"),
        Err(e) => Err(io_exception(&e)),
    }
}

/// The simple name of the `IOException` `HttpURLConnection` throws for the same failure.
fn exception(e: &ureq::Error) -> &'static str {
    match e {
        ureq::Error::Timeout(_) => "SocketTimeoutException",
        ureq::Error::HostNotFound => "UnknownHostException",
        ureq::Error::ConnectionFailed => "ConnectException",
        ureq::Error::BadUri(_) | ureq::Error::Http(_) => "MalformedURL",
        ureq::Error::TooManyRedirects => "ProtocolException",
        ureq::Error::Tls(_) | ureq::Error::Rustls(_) => "SSLHandshakeException",
        ureq::Error::Io(e) => io_exception(e),
        _ => "IOException",
    }
}

fn io_exception(e: &io::Error) -> &'static str {
    use io::ErrorKind::*;
    match e.kind() {
        ConnectionRefused => "ConnectException",
        TimedOut | WouldBlock => "SocketTimeoutException",
        ConnectionReset | ConnectionAborted | UnexpectedEof | BrokenPipe => "SocketException",
        _ if e.get_ref().is_some_and(|i| i.is::<rustls::Error>()) => "SSLHandshakeException",
        _ => "IOException",
    }
}

/// The parts of `java.net.URL` the client needs: scheme, host (for spacing) and resolving a `Location`.
#[derive(Clone, Debug, PartialEq)]
struct Url {
    text: String,
    scheme: String,
    /// `scheme://authority`.
    origin: String,
    host: String,
    path: String,
}

impl Url {
    fn parse(s: &str) -> Option<Url> {
        let (scheme, rest) = s.split_once("://")?;
        let first = scheme.chars().next()?;
        if !first.is_ascii_alphabetic()
            || !scheme
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.'))
        {
            return None;
        }
        let scheme = scheme.to_ascii_lowercase();
        // `new URL` knows these protocols; any other is a MalformedURLException ("unknown protocol").
        if !matches!(scheme.as_str(), "http" | "https" | "ftp" | "file" | "jar" | "mailto") {
            return None;
        }
        let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
        let authority = &rest[..end];
        let host_port = authority.rsplit_once('@').map_or(authority, |(_, h)| h);
        let host = if host_port.starts_with('[') {
            host_port.split_inclusive(']').next().unwrap_or(host_port)
        } else {
            host_port.split(':').next().unwrap_or(host_port)
        };
        let path = rest[end..].split(['?', '#']).next().unwrap_or("").to_string();
        Some(Url {
            text: s.to_string(),
            origin: format!("{scheme}://{authority}"),
            scheme,
            host: host.to_string(),
            path,
        })
    }

    /// `new URL(base, location)` for the forms servers send: absolute, scheme-relative, absolute path, relative path.
    fn resolve(&self, location: &str) -> Option<Url> {
        let loc = location.trim();
        if loc.contains("://") {
            return Url::parse(loc);
        }
        let text = if let Some(rest) = loc.strip_prefix("//") {
            format!("{}://{rest}", self.scheme)
        } else if loc.starts_with('/') {
            format!("{}{loc}", self.origin)
        } else if loc.starts_with('?') {
            format!("{}{}{loc}", self.origin, self.path)
        } else {
            let dir = self.path.rsplit_once('/').map_or("", |(d, _)| d);
            format!("{}{dir}/{loc}", self.origin)
        };
        Url::parse(&text)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn urls() {
        let u = Url::parse("https://Example.com:8443/a/b?c=1#f").unwrap();
        assert_eq!(
            (u.scheme.as_str(), u.host.as_str(), u.path.as_str()),
            ("https", "Example.com", "/a/b")
        );
        assert_eq!(u.resolve("/x").unwrap().text, "https://Example.com:8443/x");
        assert_eq!(u.resolve("y?z").unwrap().text, "https://Example.com:8443/a/y?z");
        assert_eq!(u.resolve("//other/p").unwrap().text, "https://other/p");
        assert_eq!(u.resolve("http://h/").unwrap().scheme, "http");
        assert!(Url::parse("nope").is_none());
        assert!(Url::parse("foo://x").is_none());
        assert_eq!(Url::parse("ftp://x/y").unwrap().scheme, "ftp");
        assert!(follows(302) && follows(307) && !follows(304) && !follows(308) && !follows(200));
    }
}
