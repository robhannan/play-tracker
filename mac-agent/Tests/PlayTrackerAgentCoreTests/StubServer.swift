import Foundation
import Darwin
@testable import PlayTrackerAgentCore

/// A tiny HTTP server on 127.0.0.1 (random port) for sender tests. One connection at a time, `Connection: close`.
final class StubServer: @unchecked Sendable {
    struct Request: Sendable { var method: String; var path: String; var headers: [String: String]; var body: Data }
    private let lock = NSLock()
    private var _requests: [Request] = []
    private var _status = 200
    private var _body = #"{"stored":1,"duplicates":0}"#
    private var fd: Int32 = -1
    private var running = true
    private(set) var port: UInt16 = 0

    struct Reply: Sendable { var status = 200; var headers: [String: String] = [:]; var body = "" }
    private var _handler: (@Sendable (Request) -> Reply)?
    /// When set, answers every request (status, extra headers, body) instead of the fixed `respond` answer.
    func handler(_ h: (@Sendable (Request) -> Reply)?) { lock.lock(); _handler = h; lock.unlock() }
    var requests: [Request] { lock.lock(); defer { lock.unlock() }; return _requests }
    func respond(status: Int, body: String = "{}") { lock.lock(); _status = status; _body = body; lock.unlock() }
    var url: URL { URL(string: "http://127.0.0.1:\(port)")! }

    init() {
        fd = socket(AF_INET, SOCK_STREAM, 0)
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        addr.sin_port = 0
        withUnsafePointer(to: &addr) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { _ = bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) } }
        listen(fd, 8)
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        withUnsafeMutablePointer(to: &addr) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { _ = getsockname(fd, $0, &len) } }
        port = UInt16(bigEndian: addr.sin_port)
        let listener = fd
        Thread.detachNewThread { [self] in
            while true {
                let c = accept(listener, nil, nil)
                if c < 0 { return }
                handle(c)
                close(c)
            }
        }
    }

    func stop() { shutdown(fd, SHUT_RDWR); close(fd) }

    private func handle(_ c: Int32) {
        var data = Data()
        var buf = [UInt8](repeating: 0, count: 65536)
        func readMore() -> Bool { let n = read(c, &buf, buf.count); if n <= 0 { return false }; data.append(buf, count: n); return true }
        let sep = Data("\r\n\r\n".utf8)
        while data.range(of: sep) == nil { if !readMore() { return } }
        let r = data.range(of: sep)!
        let head = String(decoding: data[..<r.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
        let first = head[0].split(separator: " ")
        var headers: [String: String] = [:]
        for l in head.dropFirst() { if let i = l.firstIndex(of: ":") { headers[l[..<i].lowercased()] = l[l.index(after: i)...].trimmingCharacters(in: .whitespaces) } }
        let want = Int(headers["content-length"] ?? "0") ?? 0
        while data.count - r.upperBound < want { if !readMore() { break } }
        let body = data[r.upperBound...]
        lock.lock()
        let req = Request(method: String(first[0]), path: String(first[1]), headers: headers, body: Data(body))
        _requests.append(req)
        var status = _status, out = _body
        var extra = ""
        let h = _handler
        lock.unlock()
        if let h { let r = h(req); status = r.status; out = r.body; for (k, v) in r.headers { extra += "\(k): \(v)\r\n" } }
        let resp = "HTTP/1.1 \(status) X\r\nContent-Type: application/json\r\n\(extra)Content-Length: \(out.utf8.count)\r\nConnection: close\r\n\r\n\(out)"
        _ = resp.withCString { write(c, $0, strlen($0)) }
    }
}

struct FakeTokens: TokenStore { var value: String? = "test-token-not-secret"; func token() -> String? { value } }
