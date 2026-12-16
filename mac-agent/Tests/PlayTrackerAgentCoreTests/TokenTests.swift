import Foundation
import Testing
@testable import PlayTrackerAgentCore

final class CountingStore: TokenStore, @unchecked Sendable {
    private let lock = NSLock()
    private var _reads = 0
    var values: [String?]
    init(_ values: [String?]) { self.values = values }
    var reads: Int { lock.lock(); defer { lock.unlock() }; return _reads }
    func token() -> String? {
        lock.lock(); defer { lock.unlock() }
        _reads += 1
        return values.isEmpty ? nil : (values.count > 1 ? values.removeFirst() : values[0])
    }
}

@Suite struct TokenTests {
    @Test func readsOnceThenServesFromMemory() {
        let src = CountingStore(["t1"])
        let c = CachedTokenStore(src)
        #expect(c.token() == "t1" && c.token() == "t1" && c.token() == "t1")
        #expect(src.reads == 1)
    }

    @Test func invalidateRereadsOnce() {
        let src = CountingStore(["old", "new"])
        let c = CachedTokenStore(src)
        #expect(c.token() == "old")
        c.invalidate()
        #expect(c.token() == "new" && c.token() == "new")
        #expect(src.reads == 2)
    }

    @Test func missingTokenIsNotCached() {
        let src = CountingStore([nil, "later"])
        let c = CachedTokenStore(src)
        #expect(c.token() == nil)
        #expect(c.token() == "later")
        #expect(src.reads == 2)
    }

    @Test func senderReReadsAfter401() async {
        let server = StubServer(); defer { server.stop() }
        server.respond(status: 401)
        let src = CountingStore(["old", "new"])
        let sender = ReceiverSender(endpoint: { server.url }, tokens: CachedTokenStore(src))
        let obs = [WireObservation(entry: SpoolEntry(id: "x1", gameID: "com.a", title: "Game A", via: nil, start: "2026-12-15T10:00:00Z", end: "2026-12-15T10:06:00Z", lastSeen: "2026-12-15T10:06:00Z"))]
        _ = await sender.send(obs)   // 401: cache dropped
        server.respond(status: 200, body: #"{"stored":1,"duplicates":0}"#)
        _ = await sender.send(obs)   // re-reads, then keeps it
        _ = await sender.send(obs)
        #expect(src.reads == 2)
        #expect(server.requests.map { $0.headers["authorization"] } == ["Bearer old", "Bearer new", "Bearer new"])
    }

    @Test func stdinParsing() {
        #expect(TokenInput.parse(Data("abc123_-.=\n".utf8)) == "abc123_-.=")
        #expect(TokenInput.parse(Data("abc\r\n\n".utf8)) == "abc")
        #expect(TokenInput.parse(Data()) == nil)
        #expect(TokenInput.parse(Data("\n\n".utf8)) == nil)
        #expect(TokenInput.parse(Data("ab cd".utf8)) == nil)
        #expect(TokenInput.parse(Data("ab\tcd".utf8)) == nil)
        #expect(TokenInput.parse(Data([0x61, 0x00, 0x62])) == nil)
        #expect(TokenInput.parse(Data("tok\u{e9}n".utf8)) == nil)
    }
}
