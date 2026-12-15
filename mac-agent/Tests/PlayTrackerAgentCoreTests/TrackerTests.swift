import Testing
import Foundation
@testable import PlayTrackerAgentCore

@MainActor
struct TrackerTests {
    let t0 = Date(timeIntervalSince1970: 1_800_000_000)
    func at(_ s: TimeInterval) -> Date { t0.addingTimeInterval(s) }
    let a = GameInfo(id: "com.a", title: "Game A", via: "steam")

    func tmpDir() throws -> URL {
        let d = FileManager.default.temporaryDirectory.appendingPathComponent("pt-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }

    final class FakeSender: ObservationSender, @unchecked Sendable {
        let lock = NSLock()
        var results: [SendResult] = []
        var batches: [[WireObservation]] = []
        func send(_ batch: [WireObservation]) async -> SendResult {
            lock.withLock {
                batches.append(batch)
                return results.isEmpty ? .sent(stored: batch.count, duplicates: 0) : results.removeFirst()
            }
        }
    }

    func tracker(_ spool: SpoolStore, _ sender: ObservationSender) -> Tracker {
        var n = 0
        return Tracker(spool: spool, sender: sender, newID: { n += 1; return "id\(n)" })
    }

    @Test func wireShapeMatchesTheReceiversObservation() throws {
        let e = SpoolEntry(id: "u-1", gameID: "com.a", title: "Game A", via: "steam", start: "2026-12-15T10:00:00Z", end: "2026-12-15T10:06:00Z", lastSeen: "2026-12-15T10:06:00Z")
        let json = try #require(try JSONSerialization.jsonObject(with: JSONEncoder().encode(WireObservation(entry: e))) as? [String: Any])
        // Kotlin Observation.toJson fields, exactly
        #expect(Set(json.keys) == ["source", "kind", "observed_at", "source_game_id", "title", "platform", "payload", "dedupe_key"])
        #expect(json["source"] as? String == "mac" && json["kind"] as? String == "session" && json["platform"] as? String == "mac")
        #expect(json["observed_at"] as? String == "2026-12-15T10:06:00Z")
        #expect(json["source_game_id"] as? String == "com.a" && json["title"] as? String == "Game A")
        #expect(json["dedupe_key"] as? String == "mac:u-1")
        let p = try #require(json["payload"] as? [String: Any])
        #expect(p["start"] as? String == "2026-12-15T10:00:00Z" && p["end"] as? String == "2026-12-15T10:06:00Z" && p["via"] as? String == "steam")
        // via is absent, not null, when there is none
        var n = e; n.via = nil
        let p2 = try #require((try JSONSerialization.jsonObject(with: JSONEncoder().encode(WireObservation(entry: n))) as? [String: Any])?["payload"] as? [String: Any])
        #expect(Set(p2.keys) == ["start", "end"])
    }

    @Test func isoTimesAreWholeSecondUTC() {
        #expect(ISO.string(Date(timeIntervalSince1970: 1_800_000_000.9)) == "2027-01-15T08:00:00Z")
        #expect(ISO.date("2027-01-15T08:00:00Z") == Date(timeIntervalSince1970: 1_800_000_000))
    }

    @Test func fiveMinutesAwayOneBackThenQuitIsSentOnceAsOneSession() async throws {
        let spool = MemorySpool(), sender = FakeSender()
        let t = tracker(spool, sender)
        t.handle(.frontmostChanged(a), at: at(0))
        #expect(spool.entries.count == 1 && spool.entries[0].isOpen)       // open one is spooled at start
        t.handle(.frontmostChanged(nil), at: at(300))
        t.handle(.frontmostChanged(a), at: at(360))
        t.handle(.terminated(gameID: "com.a"), at: at(360 + 0))
        await t.waitForSends()
        #expect(sender.batches.count == 1 && sender.batches[0].count == 1)
        let w = sender.batches[0][0]
        #expect(w.payload.start == ISO.string(at(0)) && w.payload.end == ISO.string(at(360)) && w.payload.via == "steam")
        #expect(w.dedupeKey == "mac:id1")
        #expect(spool.entries.isEmpty)
    }

    @Test func openSessionsAreNeverSent() async {
        let spool = MemorySpool(), sender = FakeSender()
        let t = tracker(spool, sender)
        t.handle(.frontmostChanged(a), at: at(0))
        t.handle(.blocker(.asleep, on: false), at: at(50))   // a wake triggers a send of closed ones only
        await t.waitForSends()
        #expect(sender.batches.allSatisfy { $0.isEmpty } || sender.batches.isEmpty)
        #expect(spool.entries.count == 1 && spool.entries[0].isOpen)
    }

    @Test func failureKeepsAndNextEventRetriesTogether() async {
        let spool = MemorySpool(), sender = FakeSender()
        sender.results = [.failed("HTTP 500")]
        let t = tracker(spool, sender)
        t.handle(.frontmostChanged(a), at: at(0))
        t.handle(.shutdown, at: at(100))
        await t.waitForSends()
        #expect(spool.entries.count == 1 && !spool.entries[0].isOpen)       // kept
        t.handle(.frontmostChanged(a), at: at(200))
        t.handle(.shutdown, at: at(400))                                    // second session ends: both go in one batch
        await t.waitForSends()
        #expect(sender.batches.count == 2 && sender.batches[1].count == 2)
        #expect(spool.entries.isEmpty)
    }

    @Test func wakeRetriesTheSpool() async {
        let spool = MemorySpool(), sender = FakeSender()
        sender.results = [.failed("network")]
        let t = tracker(spool, sender)
        t.handle(.frontmostChanged(a), at: at(0)); t.handle(.shutdown, at: at(100))
        await t.waitForSends()
        #expect(spool.entries.count == 1)
        t.handle(.blocker(.asleep, on: false), at: at(5000))
        await t.waitForSends()
        #expect(spool.entries.allSatisfy { $0.isOpen })   // only the new open session (game still in front on wake) remains
    }

    @Test func crashRecoveryClosesAtLastRecordedActivityAndSends() async throws {
        let dir = try tmpDir(); defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("spool.jsonl")
        // previous run: session started 10:00, last event (focus lost) 10:20, then the agent died
        let dead = FileSpool(url: url)
        dead.upsert(SpoolEntry(id: "old", gameID: "com.a", title: "Game A", via: nil, start: "2026-12-15T10:00:00Z", end: nil, lastSeen: "2026-12-15T10:20:00Z"))
        dead.upsert(SpoolEntry(id: "blip", gameID: "com.a", title: "Game A", via: nil, start: "2026-12-15T11:00:00Z", end: nil, lastSeen: "2026-12-15T11:00:03Z"))
        let sender = FakeSender()
        let t = tracker(FileSpool(url: url), sender)    // a fresh process reads the file
        await t.start(frontmost: nil)
        #expect(sender.batches.count == 1 && sender.batches[0].count == 1)
        #expect(sender.batches[0][0].payload.start == "2026-12-15T10:00:00Z" && sender.batches[0][0].payload.end == "2026-12-15T10:20:00Z")
        #expect(FileSpool(url: url).load().isEmpty)
    }

    @Test func spoolRoundTripAndCorruptLine() throws {
        let dir = try tmpDir(); defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("sub/spool.jsonl")
        let s = FileSpool(url: url)
        let e1 = SpoolEntry(id: "1", gameID: "g", title: "T é \"q\"", via: "steam", start: "2026-12-15T10:00:00Z", end: nil, lastSeen: "2026-12-15T10:00:00Z")
        var e2 = e1; e2.id = "2"; e2.via = nil
        s.upsert(e1); s.upsert(e2)
        var closed = e1; closed.end = "2026-12-15T10:05:00Z"
        s.upsert(closed)
        #expect(FileSpool(url: url).load() == [closed, e2])
        let attrs = try FileManager.default.attributesOfItem(atPath: url.path)
        #expect((attrs[.posixPermissions] as? Int) == 0o600)
        // a damaged line is skipped, the rest survive
        let text = try String(contentsOf: url, encoding: .utf8)
        try ("garbage\n" + text).write(to: url, atomically: true, encoding: .utf8)
        #expect(FileSpool(url: url).load() == [closed, e2])
        s.remove(ids: ["1"])
        #expect(FileSpool(url: url).load() == [e2])
    }

    @Test func sendsAreChunkedAndStopAtTheFirstFailure() async {
        let spool = MemorySpool(), sender = FakeSender()
        for i in 0..<(Tracker.batchSize + 5) {
            spool.upsert(SpoolEntry(id: "e\(i)", gameID: "g", title: "T", via: nil, start: "2026-12-15T10:00:00Z", end: "2026-12-15T10:05:00Z", lastSeen: "x"))
        }
        sender.results = [.sent(stored: 1000, duplicates: 0), .failed("HTTP 500")]
        let t = tracker(spool, sender)
        await t.flush()
        #expect(sender.batches.map(\.count) == [Tracker.batchSize, 5])
        #expect(spool.entries.count == 5)
    }

    // MARK: against a real HTTP stub on 127.0.0.1

    func realSender(_ server: StubServer, token: String? = "test-token-not-secret") -> ReceiverSender {
        ReceiverSender(endpoint: { server.url }, tokens: FakeTokens(value: token), requestTimeout: 2)
    }
    func closedEntry(_ id: String = "x1") -> SpoolEntry {
        SpoolEntry(id: id, gameID: "com.a", title: "Game A", via: "steam", start: "2026-12-15T10:00:00Z", end: "2026-12-15T10:06:00Z", lastSeen: "2026-12-15T10:06:00Z")
    }

    @Test func http200RemovesAndSendsBearerAndJSONArray() async throws {
        let server = StubServer(); defer { server.stop() }
        let spool = MemorySpool([closedEntry()])
        let t = Tracker(spool: spool, sender: realSender(server))
        await t.flush()
        #expect(spool.entries.isEmpty)
        let r = try #require(server.requests.first)
        #expect(r.method == "POST" && r.path == "/v1/observations")
        #expect(r.headers["authorization"] == "Bearer test-token-not-secret")
        #expect(r.headers["content-type"] == "application/json")
        let arr = try #require(try JSONSerialization.jsonObject(with: r.body) as? [[String: Any]])
        #expect(arr.count == 1 && arr[0]["dedupe_key"] as? String == "mac:x1")
    }

    @Test func nonOKStatusesKeepTheSpool() async {
        for status in [401, 400, 413, 500, 503] {
            let server = StubServer(); defer { server.stop() }
            server.respond(status: status, body: #"{"error":"x"}"#)
            let spool = MemorySpool([closedEntry()])
            await Tracker(spool: spool, sender: realSender(server)).flush()
            #expect(spool.entries.count == 1, "status \(status)")
        }
    }

    @Test func unreachableReceiverKeepsTheSpool() async {
        let server = StubServer(); let url = server.url; server.stop()      // nothing listens on this port now
        let spool = MemorySpool([closedEntry()])
        let sender = ReceiverSender(endpoint: { url }, tokens: FakeTokens(), requestTimeout: 2)
        await Tracker(spool: spool, sender: sender).flush()
        #expect(spool.entries.count == 1)
    }

    @Test func missingTokenSendsNothing() async {
        let server = StubServer(); defer { server.stop() }
        let spool = MemorySpool([closedEntry()])
        await Tracker(spool: spool, sender: realSender(server, token: nil)).flush()
        #expect(spool.entries.count == 1 && server.requests.isEmpty)
    }

    @Test func logsNeverContainTheToken() async {
        let server = StubServer(); defer { server.stop() }
        server.respond(status: 401)
        nonisolated(unsafe) var lines: [String] = []
        let t = Tracker(spool: MemorySpool([closedEntry()]), sender: realSender(server), log: { lines.append($0) })
        await t.flush()
        #expect(!lines.isEmpty && !lines.joined().contains("test-token-not-secret"))
    }
}
