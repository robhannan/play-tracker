use crate::ServiceError;
use playd_core::{
    art::urls,
    receiver::{Failure, reason},
    report::{favicon, platform_logos, web_app},
};
use serde_json::{Value, json};
use std::io::{self, Write};

type Stream = Box<dyn FnOnce(&mut dyn Write) -> io::Result<()>>;
enum Body {
    Bytes(Vec<u8>),
    Stream(Stream),
}
pub struct Response {
    status: u16,
    content_type: &'static str,
    body: Body,
    cache: &'static str,
    headers: Vec<(&'static str, String)>,
}

impl Response {
    pub fn new(status: u16, content_type: &'static str, body: impl Into<Vec<u8>>) -> Self {
        Self {
            status,
            content_type,
            body: Body::Bytes(body.into()),
            cache: "no-store",
            headers: vec![],
        }
    }
    /// Close-delimited responses (Replay cover and backup export).
    pub fn stream(content_type: &'static str, send: impl FnOnce(&mut dyn Write) -> io::Result<()> + 'static) -> Self {
        Self {
            body: Body::Stream(Box::new(send)),
            ..Self::new(200, content_type, vec![])
        }
    }
    pub fn header(mut self, key: &'static str, value: impl Into<String>) -> Self {
        self.headers.push((key, value.into()));
        self
    }
    pub fn cache(mut self, value: &'static str) -> Self {
        self.cache = value;
        self
    }
    pub fn json(status: u16, body: Value) -> Self {
        Self::new(status, "application/json", body.to_string())
    }
    pub fn error(status: u16, msg: &str) -> Self {
        Self::json(status, json!({"error":msg}))
    }
    pub fn page(status: u16, body: String) -> Self {
        Self::new(status, "text/html; charset=utf-8", body).page_headers()
    }
    fn protected(self, csp: impl Into<String>) -> Self {
        self.header("Content-Security-Policy", csp)
            .header("X-Content-Type-Options", "nosniff")
            .header("Referrer-Policy", "no-referrer")
    }
    pub fn page_headers(self) -> Self {
        let csp = format!(
            "default-src 'none'; {} 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; \
             connect-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
            urls::csp_img_src()
        );
        self.protected(csp).header("X-Frame-Options", "DENY")
    }
    pub fn asset(path: &str) -> Option<Self> {
        if path == web_app::PATH {
            return Some(
                Self::new(200, web_app::CONTENT_TYPE, web_app::json())
                    .cache(web_app::MANIFEST_CACHE_CONTROL)
                    .protected("default-src 'none'"),
            );
        }
        let bytes = if path == favicon::PATH {
            favicon::SVG.as_bytes()
        } else {
            web_app::icon(path).or_else(|| platform_logos::logo(path))?
        };
        let (mime, csp) = if path.ends_with(".svg") {
            ("image/svg+xml", "default-src 'none'; style-src 'unsafe-inline'")
        } else {
            ("image/png", "default-src 'none'")
        };
        Some(Self::new(200, mime, bytes).cache(favicon::CACHE_CONTROL).protected(csp))
    }
    pub fn write_to(self, out: &mut impl Write) -> io::Result<()> {
        write!(
            out,
            "HTTP/1.1 {} {}\r\nContent-Type: {}\r\n",
            self.status,
            reason(self.status),
            self.content_type
        )?;
        if let Body::Bytes(bytes) = &self.body {
            write!(out, "Content-Length: {}\r\n", bytes.len())?
        }
        write!(out, "Cache-Control: {}\r\nConnection: close\r\n", self.cache)?;
        for (key, value) in &self.headers {
            write!(out, "{key}: {value}\r\n")?
        }
        out.write_all(b"\r\n")?;
        match self.body {
            Body::Bytes(bytes) => out.write_all(&bytes),
            Body::Stream(send) => send(out),
        }
    }
}
impl From<Failure> for Response {
    fn from(Failure(status, msg): Failure) -> Self {
        Self::error(status, msg)
    }
}
impl From<ServiceError> for Response {
    fn from(error: ServiceError) -> Self {
        match error {
            ServiceError::Invalid(msg) => Self::error(400, &msg),
            ServiceError::Failed => Self::error(500, "storage failed"),
        }
    }
}
