//! The HTTP client against a scripted loopback server (WP16 R5a). No real API, no TLS server: only `127.0.0.1`.
use flate2::{Compression, write::GzEncoder};
use playd_core::http::{Http, HttpRequest, HttpResult};
use playd_host::http_client::{Cancel, MAX_ERR, MAX_OK, UrlHttp};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::mpsc;
use std::thread;
use std::time::{Duration, Instant};

/// One request as the server saw it.
#[derive(Debug)]
struct Seen {
    line: String,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
    at: Instant,
}

impl Seen {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }
}

/// Serves `replies` in order, one connection each, and reports each request. A reply of `None` reads the request and
/// never answers (a read timeout).
fn server(replies: Vec<Option<Vec<u8>>>) -> (String, mpsc::Receiver<Seen>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://127.0.0.1:{}", listener.local_addr().unwrap().port());
    let (tx, rx) = mpsc::channel();
    thread::spawn(move || {
        for reply in replies {
            let (socket, _) = listener.accept().unwrap();
            let seen = read_request(&socket);
            tx.send(seen).unwrap();
            match reply {
                Some(bytes) => {
                    let mut s = socket;
                    let _ = s.write_all(&bytes);
                }
                None => {
                    thread::spawn(move || {
                        thread::sleep(Duration::from_secs(3));
                        drop(socket);
                    });
                }
            }
        }
    });
    (base, rx)
}

fn read_request(socket: &TcpStream) -> Seen {
    let mut r = BufReader::new(socket);
    let mut line = String::new();
    r.read_line(&mut line).unwrap();
    let mut headers = vec![];
    loop {
        let mut h = String::new();
        r.read_line(&mut h).unwrap();
        let h = h.trim_end();
        if h.is_empty() {
            break;
        }
        let (k, v) = h.split_once(':').unwrap();
        headers.push((k.to_string(), v.trim().to_string()));
    }
    let len: usize = headers
        .iter()
        .find(|(k, _)| k.eq_ignore_ascii_case("content-length"))
        .map_or(0, |(_, v)| v.parse().unwrap());
    let mut body = vec![0; len];
    r.read_exact(&mut body).unwrap();
    Seen {
        line: line.trim_end().to_string(),
        headers,
        body,
        at: Instant::now(),
    }
}

fn reply(status: &str, headers: &[(&str, &str)], body: &[u8]) -> Option<Vec<u8>> {
    let mut out = format!("HTTP/1.1 {status}\r\n");
    for (k, v) in headers {
        out += &format!("{k}: {v}\r\n");
    }
    out += &format!("Content-Length: {}\r\nConnection: close\r\n\r\n", body.len());
    let mut bytes = out.into_bytes();
    bytes.extend_from_slice(body);
    Some(bytes)
}

fn gzip(data: &[u8]) -> Vec<u8> {
    let mut e = GzEncoder::new(Vec::new(), Compression::default());
    e.write_all(data).unwrap();
    e.finish().unwrap()
}

fn client() -> playd_host::http_client::Client {
    UrlHttp::new().handle(Cancel::default())
}

#[test]
fn a_gzip_answer_is_decoded_with_the_jdk_header_rules() {
    let body = gzip("{\"ok\":\"ünïcode\"}".as_bytes());
    let (base, seen) = server(vec![reply(
        "200 OK",
        &[
            ("Content-Encoding", "GZIP"),
            ("X-A", "first"),
            ("Set-Cookie", "a=1"),
            ("X-A", "second"),
            ("Set-Cookie", "a=2; Max-Age=0"),
        ],
        &body,
    )]);
    let req = HttpRequest {
        headers: vec![
            ("X-Token".into(), "fixture-header".into()),
            ("Accept".into(), "application/json".into()),
        ],
        ..HttpRequest::get(format!("{base}/path?q=1"))
    };
    let r = client().request(&req);
    let HttpResult::Ok {
        status,
        body,
        headers,
        set_cookies,
    } = r
    else {
        panic!("{r:?}")
    };
    assert_eq!((status, body.as_str()), (200, "{\"ok\":\"ünïcode\"}"));
    assert_eq!(headers["x-a"], "first");
    assert_eq!(headers["content-encoding"], "GZIP");
    // HttpURLConnection lists a name's values last first (checked on JDK 17).
    assert_eq!(set_cookies, vec!["a=2; Max-Age=0", "a=1"]);
    let s = seen.recv().unwrap();
    assert_eq!(s.line, "GET /path?q=1 HTTP/1.1");
    assert_eq!(s.header("accept-encoding"), Some("gzip"));
    assert_eq!(s.header("x-token"), Some("fixture-header"));
    assert_eq!(s.header("accept"), Some("application/json"));
    assert_eq!(s.header("user-agent"), Some("Java/17"));
}

#[test]
fn status_kinds_and_retry_after() {
    let (base, _seen) = server(vec![
        reply(
            "429 Too Many Requests",
            &[("Retry-After", "5"), ("Retry-After", "9")],
            b"",
        ),
        reply("429 Too Many Requests", &[("Retry-After", "soon")], b""),
        reply("404 Not Found", &[("X-B", "1")], b"missing"),
        reply("204 No Content", &[], b""),
    ]);
    let mut c = client();
    let get = |c: &mut playd_host::http_client::Client| c.request(&HttpRequest::get(format!("{base}/")));
    assert_eq!(
        get(&mut c),
        HttpResult::RateLimited {
            retry_after_seconds: Some(9)
        }
    );
    assert_eq!(
        get(&mut c),
        HttpResult::RateLimited {
            retry_after_seconds: None
        }
    );
    match get(&mut c) {
        HttpResult::Failure { status, body, headers } => {
            assert_eq!((status, body.as_str(), headers["x-b"].as_str()), (404, "missing", "1"))
        }
        r => panic!("{r:?}"),
    }
    assert!(matches!(get(&mut c), HttpResult::Ok { status: 204, ref body, .. } if body.is_empty()));
}

#[test]
fn redirects_only_when_asked_and_only_to_the_same_scheme() {
    let (base, seen) = server(vec![
        // Not followed: the 3xx is the answer, with its body capped as an error body.
        reply("302 Found", &[("Location", "/final")], b"abc"),
        // Followed: a POST becomes a GET without its body.
        reply("302 Found", &[("Location", "/final")], b""),
        reply("200 OK", &[], b"F"),
        // 307 keeps the method and body.
        reply("307 Temporary Redirect", &[("Location", "next")], b""),
        reply("200 OK", &[], b"G"),
        // Another scheme is not followed.
        reply("301 Moved", &[("Location", "https://example.invalid/x")], b""),
        // 308 is not followed by HttpURLConnection.
        reply("308 Permanent Redirect", &[("Location", "/p")], b""),
    ]);
    let mut c = client();
    let no_follow = HttpRequest {
        follow_redirects: false,
        ..HttpRequest::get(format!("{base}/start"))
    };
    match c.request(&no_follow) {
        HttpResult::Failure { status, body, headers } => {
            assert_eq!(
                (status, body.as_str(), headers["location"].as_str()),
                (302, "abc", "/final")
            )
        }
        r => panic!("{r:?}"),
    }
    let post = |path: &str| HttpRequest {
        method: "POST".into(),
        body: Some(b"a=1".to_vec()),
        headers: vec![("Content-Type".into(), "application/x-www-form-urlencoded".into())],
        ..HttpRequest::get(format!("{base}{path}"))
    };
    assert_eq!(sb(c.request(&post("/form"))), (200, "F".to_string()));
    assert_eq!(sb(c.request(&post("/dir/keep"))), (200, "G".to_string()));
    assert!(matches!(
        c.request(&HttpRequest::get(format!("{base}/s"))),
        HttpResult::Failure { status: 301, .. }
    ));
    assert!(matches!(
        c.request(&HttpRequest::get(format!("{base}/s"))),
        HttpResult::Failure { status: 308, .. }
    ));
    let lines: Vec<(String, Vec<u8>)> = seen.iter().take(7).map(|s| (s.line, s.body)).collect();
    let paths: Vec<&str> = lines.iter().map(|(l, _)| l.as_str()).collect();
    assert_eq!(
        paths,
        [
            "GET /start HTTP/1.1",
            "POST /form HTTP/1.1",
            "GET /final HTTP/1.1",
            "POST /dir/keep HTTP/1.1",
            "POST /dir/next HTTP/1.1",
            "GET /s HTTP/1.1",
            "GET /s HTTP/1.1"
        ]
    );
    assert_eq!(lines[2].1, b"");
    assert_eq!(lines[4].1, b"a=1");
}

#[test]
fn bodies_are_capped() {
    let big = vec![b'x'; MAX_OK + 10];
    let (base, _seen) = server(vec![
        reply("200 OK", &[], &big),
        reply("500 Oops", &[], &vec![b'e'; MAX_ERR * 2]),
        reply("200 OK", &[("Content-Encoding", "gzip")], &gzip(&big)),
    ]);
    let mut c = client();
    let body = |r: HttpResult| match r {
        HttpResult::Ok { body, .. } | HttpResult::Failure { body, .. } => body.len(),
        r => panic!("{r:?}"),
    };
    assert_eq!(body(c.request(&HttpRequest::get(format!("{base}/")))), MAX_OK);
    assert_eq!(body(c.request(&HttpRequest::get(format!("{base}/")))), MAX_ERR);
    assert_eq!(body(c.request(&HttpRequest::get(format!("{base}/")))), MAX_OK);
}

#[test]
fn failures_without_a_response_are_named_like_the_jvm_exceptions() {
    let (base, _seen) = server(vec![
        None,
        reply("200 OK", &[("Content-Encoding", "gzip")], b"not gzip at all"),
    ]);
    let mut c = UrlHttp::with_timeouts(2_000, 2_000).handle(Cancel::default());
    let started = Instant::now();
    let timed = HttpRequest {
        timeout_ms: Some(300),
        ..HttpRequest::get(format!("{base}/slow"))
    };
    assert_eq!(c.request(&timed), net("SocketTimeoutException"));
    assert!(
        started.elapsed() < Duration::from_millis(2_500),
        "{:?}",
        started.elapsed()
    );
    assert_eq!(c.request(&HttpRequest::get(format!("{base}/"))), net("ZipException"));

    let closed = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = closed.local_addr().unwrap().port();
    drop(closed);
    assert_eq!(
        c.request(&HttpRequest::get(format!("http://127.0.0.1:{port}/"))),
        net("ConnectException")
    );
    assert_eq!(c.request(&HttpRequest::get("not a url")), net("MalformedURL"));
    assert_eq!(c.request(&HttpRequest::get("foo://x/")), net("MalformedURL"));
    assert_eq!(c.request(&HttpRequest::get("ftp://x/")), net("BadScheme"));
}

#[test]
fn https_to_a_plain_server_is_a_tls_failure() {
    let (base, _seen) = server(vec![reply("200 OK", &[], b"plain")]);
    let r = client().request(&HttpRequest::get(base.replace("http://", "https://")));
    let HttpResult::NetworkError { what } = r else {
        panic!("{r:?}")
    };
    assert!(what.starts_with("SSL") || what == "SocketException", "{what}");
}

#[test]
fn requests_to_one_host_are_spaced_and_cancelling_stops_the_wait() {
    let (base, seen) = server(vec![
        reply("200 OK", &[], b"1"),
        reply("200 OK", &[], b"2"),
        reply("200 OK", &[], b"3"),
    ]);
    let http = UrlHttp::new();
    let mut a = http.handle(Cancel::default());
    let spaced = HttpRequest {
        min_spacing_ms: 400,
        ..HttpRequest::get(format!("{base}/"))
    };
    assert_eq!(sb(a.request(&spaced)), (200, "1".to_string()));
    let first = seen.recv().unwrap().at;
    // A second handle of the same client shares the gap (the run's sources and phases do).
    let mut b = http.handle(Cancel::default());
    assert_eq!(sb(b.request(&spaced)), (200, "2".to_string()));
    let second = seen.recv().unwrap().at;
    assert!(second - first >= Duration::from_millis(380), "{:?}", second - first);
    // Unspaced requests do not wait.
    let started = Instant::now();
    assert_eq!(
        sb(b.request(&HttpRequest::get(format!("{base}/")))),
        (200, "3".to_string())
    );
    assert!(started.elapsed() < Duration::from_millis(300));

    // A cancelled handle sends nothing; a cancel during the spacing wait ends it.
    let cancel = Cancel::default();
    let mut c = http.handle(cancel.clone());
    let long = HttpRequest {
        min_spacing_ms: 5_000,
        ..HttpRequest::get(format!("{base}/"))
    };
    let stopper = thread::spawn(move || {
        thread::sleep(Duration::from_millis(200));
        cancel.cancel();
    });
    let started = Instant::now();
    assert_eq!(c.request(&long), net("InterruptedIOException"));
    assert!(started.elapsed() < Duration::from_secs(2));
    stopper.join().unwrap();
    assert_eq!(
        c.request(&HttpRequest::get(format!("{base}/"))),
        net("InterruptedIOException")
    );
}

fn net(what: &str) -> HttpResult {
    HttpResult::NetworkError { what: what.into() }
}

/// An answer's status and body (the headers include the server's own Content-Length and Connection).
fn sb(r: HttpResult) -> (i32, String) {
    match r {
        HttpResult::Ok { status, body, .. } | HttpResult::Failure { status, body, .. } => (status, body),
        r => panic!("{r:?}"),
    }
}
