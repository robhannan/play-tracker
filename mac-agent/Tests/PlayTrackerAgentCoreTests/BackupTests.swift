import Testing
import Foundation
import Darwin
@testable import PlayTrackerAgentCore

/// A fake SHIELD: rows with ids, served through the stub as /v1/export would (JSON Lines, X-Last-Id, X-More). Not real data.
final class FakeShield: @unchecked Sendable {
    let lock = NSLock()
    var rows: [(id: Int64, line: String)] = []
    var tokenSeen: [String] = []
    var failNext = false
    var cap = 3                      // rows a page may hold, whatever the limit asked for

    func fill(_ ids: ClosedRange<Int64>, tag: String = "a") {
        rows = ids.map { ($0, #"{"dedupe_key":"\#(tag):\#($0)","id":\#($0),"kind":"session","payload":{"end":"2026-12-12T21:06:00Z","start":"2026-12-12T21:00:00Z"},"source":"mac"}"#) }
    }

    func reply(_ r: StubServer.Request) -> StubServer.Reply {
        lock.lock(); defer { lock.unlock() }
        tokenSeen.append(r.headers["authorization"] ?? "")
        if failNext { failNext = false; return .init(status: 500, body: "{}") }
        let q = URLComponents(string: "http://x" + r.path)!.queryItems ?? []
        let since = Int64(q.first { $0.name == "since" }?.value ?? "0") ?? 0
        let limit = Int(q.first { $0.name == "limit" }?.value ?? "5000") ?? 5000
        let after = rows.filter { $0.id > since }
        let page = Array(after.prefix(min(limit, cap)))
        return .init(status: 200, headers: ["X-Last-Id": String(page.last?.id ?? since), "X-More": after.count > page.count ? "1" : "0"],
                     body: page.map { $0.line + "\n" }.joined())
    }
}

struct BackupTests {
    let t0 = Date(timeIntervalSince1970: 1_800_000_000)
    func tmp() throws -> URL {
        let d = FileManager.default.temporaryDirectory.appendingPathComponent("ptb-\(UUID().uuidString)").appendingPathComponent("backup")
        return d
    }
    func make(_ shield: FakeShield, _ server: StubServer, dir: URL, tokens: TokenStore = FakeTokens(), logs: LogBox = LogBox()) -> FileBackupTask {
        server.handler { shield.reply($0) }
        let url = server.url
        return FileBackupTask(dir: dir, endpoint: { url }, tokens: tokens, log: { logs.add($0) })
    }
    final class LogBox: @unchecked Sendable { let l = NSLock(); var lines: [String] = []; func add(_ s: String) { l.lock(); lines.append(s); l.unlock() } }
    func lines(_ dir: URL, _ name: String = "observations.jsonl") throws -> [String] {
        String(decoding: try Data(contentsOf: dir.appendingPathComponent(name)), as: UTF8.self).split(separator: "\n").map(String.init)
    }
    func ids(_ ls: [String]) throws -> [Int64] { try ls.map { (try JSONSerialization.jsonObject(with: Data($0.utf8)) as! [String: Any])["id"] as! Int64 } }
    func mode(_ url: URL) throws -> Int { (try FileManager.default.attributesOfItem(atPath: url.path)[.posixPermissions] as! NSNumber).intValue & 0o777 }
    func state(_ dir: URL) throws -> BackupState { try JSONDecoder().decode(BackupState.self, from: Data(contentsOf: dir.appendingPathComponent("state.json"))) }

    @Test func pagesUntilThereIsNoMoreAndSetsTheModes() async throws {
        let shield = FakeShield(); shield.fill(1...8)
        let server = StubServer(); defer { server.stop() }
        let dir = try tmp()
        let task = make(shield, server, dir: dir)
        await task.runIfDue(now: t0)
        #expect(try ids(lines(dir)) == Array(1...8))
        #expect(try state(dir).lastId == 8 && state(dir).bytes == Int64(try Data(contentsOf: dir.appendingPathComponent("observations.jsonl")).count))
        #expect(server.requests.count == 3)                       // 3 + 3 + 2 rows
        #expect(server.requests.allSatisfy { $0.headers["authorization"] == "Bearer test-token-not-secret" })
        #expect(try mode(dir) == 0o700)
        #expect(try mode(dir.appendingPathComponent("observations.jsonl")) == 0o600)
        #expect(try mode(dir.appendingPathComponent("state.json")) == 0o600)
    }

    @Test func atMostOncePerDayAndThenOnlyTheNewRows() async throws {
        let shield = FakeShield(); shield.fill(1...4)
        let server = StubServer(); defer { server.stop() }
        let dir = try tmp()
        let task = make(shield, server, dir: dir)
        await task.runIfDue(now: t0)
        let n = server.requests.count
        shield.fill(1...6)
        await task.runIfDue(now: t0.addingTimeInterval(3600))     // same day: nothing
        #expect(server.requests.count == n)
        #expect(try ids(lines(dir)) == [1, 2, 3, 4])
        await task.runIfDue(now: t0.addingTimeInterval(86_400 + 1))
        #expect(try ids(lines(dir)) == Array(1...6))              // appended, no duplicates
        // the first request of the next run is the check page: since = last id - 1
        #expect(server.requests[n].path.contains("since=3"))
        // nothing new: still the same file
        await task.runIfDue(now: t0.addingTimeInterval(3 * 86_400))
        #expect(try ids(lines(dir)) == Array(1...6))
    }

    @Test func resumesAfterAnInterruptionWithoutDuplicatesOrGaps() async throws {
        let shield = FakeShield(); shield.fill(1...9)
        let server = StubServer(); defer { server.stop() }
        let dir = try tmp()
        let task = make(shield, server, dir: dir)
        // The SHIELD goes away after the first page (the second request fails)...
        shield.cap = 3
        server.handler { r in
            let n = server.requests.count
            return n >= 2 ? .init(status: 500, body: "{}") : shield.reply(r)
        }
        await task.runIfDue(now: t0)
        #expect(try ids(lines(dir)) == [1, 2, 3])
        #expect(try state(dir).lastRun == nil)                    // an unfinished run is not "done for today"
        // ...and the Mac stopped between an append and its state write: a torn extra tail sits in the file.
        let fh = try FileHandle(forWritingTo: dir.appendingPathComponent("observations.jsonl"))
        try fh.seekToEnd(); try fh.write(contentsOf: Data(#"{"id":4,"dedupe_key":"torn"#.utf8)); try fh.close()
        let logs = LogBox()
        let again = make(shield, server, dir: dir, logs: logs)    // a fresh process, same files
        await again.runIfDue(now: t0.addingTimeInterval(60))
        let got = try lines(dir)
        #expect(try ids(got) == Array(1...9))
        #expect(Set(got).count == 9)
        #expect(!got.contains { $0.contains("torn") })
        #expect(logs.lines.contains { $0.contains("interrupted") })
    }

    @Test func aWholePageAppendedButNotRecordedIsFetchedAgainNotDuplicated() async throws {
        let shield = FakeShield(); shield.fill(1...6)
        let server = StubServer(); defer { server.stop() }
        let dir = try tmp()
        await make(shield, server, dir: dir).runIfDue(now: t0)
        // simulate: rows 4-6 were appended and fsynced, but state.json still says 3 (roll the state back)
        var s = try state(dir)
        let all = try lines(dir)
        s.lastId = 3; s.lastHash = FileBackupTask.hash(Data(all[2].utf8))
        s.bytes = Int64(all[0...2].map { $0.utf8.count + 1 }.reduce(0, +)); s.lastRun = nil
        try JSONEncoder().encode(s).write(to: dir.appendingPathComponent("state.json"))
        await make(shield, server, dir: dir).runIfDue(now: t0.addingTimeInterval(10))
        #expect(try ids(lines(dir)) == Array(1...6))
    }

    @Test func anUnreachableShieldKeepsTheFileAndTriesAgainNextWake() async throws {
        let shield = FakeShield(); shield.fill(1...5)
        let server = StubServer()
        let dir = try tmp()
        let url = server.url
        server.stop()                                             // nothing is listening on that port now
        let logs = LogBox()
        let dead = FileBackupTask(dir: dir, endpoint: { url }, tokens: FakeTokens(), requestTimeout: 2, log: { logs.add($0) })
        await dead.runIfDue(now: t0)
        #expect(logs.lines.contains { $0.contains("not reachable") })
        #expect(!FileManager.default.fileExists(atPath: dir.appendingPathComponent("observations.jsonl").path))
        let live = StubServer(); defer { live.stop() }
        let ok = make(shield, live, dir: dir)
        await ok.runIfDue(now: t0.addingTimeInterval(60))        // next wake, minutes later: not "once a day" blocked
        #expect(try ids(lines(dir)) == Array(1...5))
    }

    @Test func noTokenOrAServerErrorAreQuietFailures() async throws {
        let shield = FakeShield(); shield.fill(1...2)
        let server = StubServer(); defer { server.stop() }
        let dir = try tmp()
        let logs = LogBox()
        await make(shield, server, dir: dir, tokens: FakeTokens(value: nil), logs: logs).runIfDue(now: t0)
        #expect(server.requests.isEmpty)
        shield.failNext = true
        await make(shield, server, dir: dir, logs: logs).runIfDue(now: t0)
        #expect(logs.lines.contains { $0.contains("HTTP 500") })
        #expect(logs.lines.allSatisfy { !$0.contains("test-token-not-secret") })
        await make(shield, server, dir: dir, logs: logs).runIfDue(now: t0)
        #expect(try ids(lines(dir)) == [1, 2])
    }

    @Test func aReinstalledShieldRotatesTheOldFileAndStartsFresh() async throws {
        let shield = FakeShield(); shield.fill(1...7)
        let server = StubServer(); defer { server.stop() }
        let dir = try tmp()
        let logs = LogBox()
        let task = make(shield, server, dir: dir, logs: logs)
        await task.runIfDue(now: t0)
        let old = try lines(dir)
        #expect(old.count == 7)
        // reinstall: fewer rows, other content
        shield.fill(1...3, tag: "new")
        await task.runIfDue(now: t0.addingTimeInterval(2 * 86_400))
        let rotated = dir.appendingPathComponent("observations-\(String(ISO.string(t0.addingTimeInterval(2 * 86_400)).prefix(10))).jsonl")
        #expect(FileManager.default.fileExists(atPath: rotated.path))
        #expect(try lines(dir, rotated.lastPathComponent) == old)          // the old file is intact
        let fresh = try lines(dir)
        #expect(try ids(fresh) == [1, 2, 3] && fresh.allSatisfy { $0.contains("\"new:") })
        #expect(try state(dir).lastId == 3)
        #expect(logs.lines.contains { $0.contains("reinstalled") })
        #expect(try mode(rotated) == 0o600)
        // the SHIELD then grows past our old last id with different rows: still detected (same ids are not enough, the row must match)
        shield.fill(1...9, tag: "third")
        await task.runIfDue(now: t0.addingTimeInterval(4 * 86_400))
        #expect(try ids(lines(dir)) == Array(1...9))
        #expect(try lines(dir).allSatisfy { $0.contains("\"third:") })
    }

    @Test func aRestoredShieldWithTheSameRowsContinuesTheSameFile() async throws {
        let shield = FakeShield(); shield.fill(1...5)
        let server = StubServer(); defer { server.stop() }
        let dir = try tmp()
        let task = make(shield, server, dir: dir)
        await task.runIfDue(now: t0)
        shield.fill(1...8)                                        // same first five (same tag), then new ones
        await task.runIfDue(now: t0.addingTimeInterval(2 * 86_400))
        #expect(try ids(lines(dir)) == Array(1...8))
        let files = try FileManager.default.contentsOfDirectory(atPath: dir.path).sorted()
        #expect(files == ["observations.jsonl", "state.json"])
    }
}
