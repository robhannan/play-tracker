//! A blocking accept loop with at most eight short-lived workers. Never log a request or its target.
use crate::{Host, Response, pages};
use playd_core::{
    model::{Kind, Observation},
    receiver::*,
    report::html,
};
use serde_json::json;
use std::{
    io::{self, BufReader, BufWriter, Read, Write},
    net::{TcpListener, TcpStream},
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    thread,
    time::Duration,
};

const MAX_CONCURRENT: usize = 8;

/// Who sent a batch of observations: the full token, or one of the narrow ones (4.4).
#[derive(Clone, Copy, PartialEq, Eq)]
enum Sender {
    Receiver,
    Phone,
    ThreeDs,
}

const THREE_DS_SOURCE: &str = "import:3ds";

/// The 3DS token's scope (WP17): its own play days, exactly what `tools/import-3ds` sends.
fn three_ds_may_store(o: &Observation) -> bool {
    o.source == THREE_DS_SOURCE && o.kind == Kind::Daily && o.platform.as_deref() == Some("nintendo3ds")
}

// Release the slot even if the worker panics or spawning fails.
struct Worker(Arc<AtomicUsize>);
impl Drop for Worker {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::Relaxed);
    }
}

pub fn serve(listener: TcpListener, host: Arc<dyn Host>) -> io::Result<()> {
    serve_until(listener, host, &AtomicBool::new(false))
}

/// [`serve`] until `stop` is set: the next connection after that (the stopper's own, see [`wake`]) ends the loop and
/// the listener is closed, as `ReceiverServer.stop` closes its socket (the SHIELD's service stopping, R8).
pub fn serve_until(listener: TcpListener, host: Arc<dyn Host>, stop: &AtomicBool) -> io::Result<()> {
    let active = Arc::new(AtomicUsize::new(0));
    for socket in listener.incoming() {
        if stop.load(Ordering::SeqCst) {
            break;
        }
        let socket = socket?;
        let worker = Worker(active.clone());
        if active.fetch_add(1, Ordering::Relaxed) >= MAX_CONCURRENT {
            continue;
        }
        let host = host.clone();
        thread::Builder::new().name("receiver-req".into()).spawn(move || {
            let _worker = worker;
            let _ = handle(socket, host);
        })?;
    }
    Ok(())
}

/// Unblocks a [`serve_until`] whose `stop` was just set: one connection to its port on the loopback address.
pub fn wake(port: u16) {
    let _ = TcpStream::connect_timeout(&(std::net::Ipv4Addr::LOCALHOST, port).into(), Duration::from_secs(2));
}

fn handle(socket: TcpStream, host: Arc<dyn Host>) -> io::Result<()> {
    let timeout = Some(Duration::from_secs(10));
    socket.set_read_timeout(timeout)?;
    socket.set_write_timeout(timeout)?;
    let mut reader = BufReader::new(&socket);
    let (response, unread) = match read_head(&mut reader) {
        Ok(None) => return Ok(()),
        Err(f) => (Response::from(f), 0),
        Ok(Some(head)) => {
            let mut input = Counted {
                inner: &mut reader,
                read: 0,
            };
            let response = route(&head, &mut input, host).unwrap_or_else(|r| r);
            let declared = head.length(MAX_BODY).unwrap_or(0) as u64;
            (response, declared.saturating_sub(input.read))
        }
    };
    let mut out = BufWriter::new(&socket);
    response.write_to(&mut out)?;
    out.flush()?;
    // A body the route never read (a 401 or 403 answered before reading it): read it now, after the answer is out, so
    // closing doesn't reset the connection and lose the answer (the 3DS sends the whole body first, then reads; WP17).
    if unread > 0 {
        let _ = io::copy(&mut reader.take(unread), &mut io::sink());
    }
    Ok(())
}

/// Counts the bytes a route reads after the head.
struct Counted<'a, R> {
    inner: &'a mut R,
    read: u64,
}

impl<R: Read> Read for Counted<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.read += n as u64;
        Ok(n)
    }
}

fn read_head(input: &mut impl Read) -> Result<Option<Head>, Failure> {
    let mut buf = Vec::new();
    let bad = Failure(400, "bad request");
    while buf.len() < MAX_HEAD {
        let mut byte = [0];
        if input.read_exact(&mut byte).is_err() {
            return if buf.is_empty() { Ok(None) } else { Err(bad) };
        }
        buf.push(byte[0]);
        if complete(&buf) {
            return Head::parse(&buf).map(Some).ok_or(bad);
        }
    }
    // Kotlin reads the first excess byte before rejecting the head. Leaving it unread can reset TCP on close.
    let _ = input.read_exact(&mut [0]);
    Err(bad)
}

pub(crate) fn body(head: &Head, input: &mut impl Read, max: usize) -> Result<Vec<u8>, Failure> {
    let mut bytes = vec![0; head.length(max)?];
    input.read_exact(&mut bytes).map_err(|e| match e.kind() {
        io::ErrorKind::UnexpectedEof => Failure(400, "truncated body"),
        _ => Failure(408, "read failed"),
    })?;
    Ok(bytes)
}

fn route(head: &Head, input: &mut impl Read, host: Arc<dyn Host>) -> Result<Response, Response> {
    let path = head.path();
    if let Some(pkg) = path.strip_prefix("/v1/android-icon/") {
        return crate::icons::route(head, input, host.as_ref(), pkg);
    }
    if let Some(r) = crate::setup_routes::route(head, input, host.as_ref()) {
        return r;
    }
    match (head.method.as_str(), path) {
        ("GET", "/v1/export") => crate::storage::export(head, host),
        ("POST", "/v1/gpg") => {
            if !matches_token(&host.receiver_token(), head.bearer()) {
                return Err(UNAUTHORIZED.into());
            }
            let bytes = body(head, input, MAX_BODY)?;
            let parsed = playd_core::ach::gpg::parse(&String::from_utf8_lossy(&bytes), host.now())
                .map_err(|e| Response::error(400, &e.0))?;
            crate::storage::store_gpg(host.as_ref(), &parsed)
        }
        ("GET", "/v1/plays") => plays(head, host.as_ref()),
        ("GET", "/v1/health") => Ok(Response::json(200, json!({"ok":true}))),
        // Today in Playd's time zone, for the 3DS app to check the console clock before an upload (no auth, no data).
        ("GET", "/v1/time") => Ok(Response::json(
            200,
            json!({"today": host.zone().date(host.now().second).to_string()}),
        )),
        ("GET", "/ea-signin") => Ok(Response::page(200, html::ea_sign_in_help())),
        ("GET", _) => {
            if let Some(asset) = Response::asset(path) {
                return Ok(asset);
            }
            pages::get(head, host.as_ref()).map_err(|_| Response::error(500, "storage failed"))
        }
        ("POST", "/v1/report-session") => {
            let token = host.receiver_token();
            if token.is_empty() || !matches_token(&host.phone_token(), head.bearer()) {
                return Err(UNAUTHORIZED.into());
            }
            Ok(Response::json(
                200,
                json!({"cookie":COOKIE,"session":session_value(&token),"max_age":MAX_AGE}),
            ))
        }
        ("POST", "/v1/resolve" | "/v1/art" | "/v1/story" | "/v1/goals" | "/v1/prefs") => {
            crate::decisions::route(head, input, host.as_ref(), path)
        }
        ("POST", p) if crate::catalogue::PATHS.contains(&p) => crate::catalogue::route(head, input, host.as_ref(), p),
        ("POST", "/v1/observations" | "/v1/restore") => {
            let restore = path == "/v1/restore";
            let sender = if matches_token(&host.receiver_token(), head.bearer()) {
                Sender::Receiver
            } else if restore {
                return Err(UNAUTHORIZED.into());
            } else if matches_token(&host.phone_token(), head.bearer()) {
                Sender::Phone
            } else if matches_token(&crate::pair_3ds::token(host.as_ref()), head.bearer()) {
                Sender::ThreeDs
            } else {
                return Err(UNAUTHORIZED.into());
            };
            let bytes = body(head, input, MAX_BODY)?;
            let text = String::from_utf8_lossy(&bytes);
            let rows = if restore {
                playd_core::restore::parse(&text)
            } else {
                Observation::parse_array(&text, true)
            }
            .map_err(|e| Response::error(400, &e.0))?;
            match sender {
                Sender::Phone if rows.iter().any(|r| r.source != "android" || r.kind != Kind::Session) => {
                    return Err(Response::error(403, "the phone token may only send android sessions"));
                }
                Sender::ThreeDs if !rows.iter().all(three_ds_may_store) => {
                    return Err(Response::error(403, "the 3DS token may only send 3DS play days"));
                }
                _ => {}
            }
            let result =
                crate::storage::ingest(host.as_ref(), &rows).map_err(|_| Response::error(500, "storage failed"))?;
            if sender == Sender::ThreeDs {
                crate::storage::record_send(host.as_ref(), THREE_DS_SOURCE, result.stored);
            }
            Ok(Response::json(
                200,
                json!({"stored":result.stored,"duplicates":result.duplicates}),
            ))
        }
        _ => Err(Response::error(404, "not found")),
    }
}

/// `GET /v1/plays?from=&to=` (4.4): the play of a range of local days, for clients on the TV. Receiver token only.
fn plays(head: &Head, host: &dyn Host) -> Result<Response, Response> {
    use playd_core::report::plays::{self, Range};
    if !matches_token(&host.receiver_token(), head.bearer()) {
        return Err(UNAUTHORIZED.into());
    }
    let zone = host.zone();
    let today = zone.date(host.now().second);
    let range = Range::parse(head.query("from").as_deref(), head.query("to").as_deref(), today)
        .map_err(|e| Response::error(400, e))?;
    let input = host
        .db()
        .read(|c| playd_db::report_queries::load_plays(c, range))
        .map_err(|_| Response::error(500, "storage failed"))?;
    Ok(Response::json(200, plays::json(range, today, &zone, &input)))
}

#[cfg(test)]
mod tests {
    use super::*;
    struct Timeout;
    impl Read for Timeout {
        fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
            Err(io::ErrorKind::TimedOut.into())
        }
    }
    #[test]
    fn preconnect_is_silent_only_before_the_first_byte() {
        assert!(read_head(&mut Timeout).unwrap().is_none());
        assert!(read_head(&mut &b""[..]).unwrap().is_none());
        assert!(matches!(
            read_head(&mut (&b"G"[..]).chain(Timeout)),
            Err(Failure(400, _))
        ));
    }
    #[test]
    fn truncated_and_failed_body() {
        let mut input = &b"POST / HTTP/1.1\r\nContent-Length: 4\r\n\r\nabc"[..];
        let head = read_head(&mut input).unwrap().unwrap();
        assert_eq!(body(&head, &mut input, 4), Err(Failure(400, "truncated body")));
        assert_eq!(body(&head, &mut Timeout, 4), Err(Failure(408, "read failed")));
        assert_eq!(body(&head, &mut Timeout, 3), Err(Failure(413, "body too large")));
    }
    #[test]
    fn response_uses_byte_length_and_closes_streams_without_a_length() {
        let mut bytes = vec![];
        Response::error(401, "unauthorized").write_to(&mut bytes).unwrap();
        let s = String::from_utf8(bytes).unwrap();
        assert!(s.starts_with("HTTP/1.1 401 Unauthorized\r\n"));
        assert!(s.contains("Content-Length: 24\r\n"));
        assert!(s.ends_with("\r\n\r\n{\"error\":\"unauthorized\"}"));
        let mut bytes = vec![];
        Response::stream("application/x-ndjson", |w| w.write_all(b"{}\n"))
            .write_to(&mut bytes)
            .unwrap();
        let s = String::from_utf8(bytes).unwrap();
        assert!(!s.contains("Content-Length"));
        assert!(s.ends_with("Connection: close\r\n\r\n{}\n"));
    }
}
