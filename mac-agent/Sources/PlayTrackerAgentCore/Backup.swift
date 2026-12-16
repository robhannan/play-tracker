import Foundation
import CryptoKit
import Darwin

/// What the backup remembers between runs (`state.json`, next to the data file, 0600).
public struct BackupState: Codable, Equatable, Sendable {
    /// Highest observation id in the data file (0 = nothing yet).
    public var lastId: Int64 = 0
    /// SHA-256 (hex) of that observation's line as the receiver sent it, without the newline: proves, next time, that the SHIELD still has the same row there.
    public var lastHash: String = ""
    /// Length in bytes of the data file as of the last committed page. A longer file is an interrupted append; the excess is cut off.
    public var bytes: Int64 = 0
    /// When the last complete run finished (ISO-8601 UTC); a run that could not finish does not set it, so the next wake tries again.
    public var lastRun: String?

    enum CodingKeys: String, CodingKey { case lastId = "last_id", lastHash = "last_hash", bytes, lastRun = "last_run" }
    public init() {}
}

/// WP10 backup: when the Mac wakes (and at agent start), at most once a day, pull `GET /v1/export?since=<last id>` from the SHIELD until
/// there is no more, appending the JSON Lines to `<dir>/observations.jsonl` (dir 0700, files 0600).
///
/// Safe to interrupt: each page is appended and fsynced *before* `state.json` (last id, its line's hash, the file's length) is replaced
/// atomically (temp file, fsync, rename). A crash between the two leaves a longer file than the state says; the next run cuts it back to the
/// state's length and fetches that page again, so there are no duplicates and no gaps.
///
/// Reinstall detection: every run starts by asking for the page from `last id - 1` and checks that its first row is the row the state
/// remembers (same id, same hash). If not (the SHIELD has fewer rows, or other ones, because it was reinstalled), the old file is kept as
/// `observations-<date>.jsonl`, a fresh one is started and everything is pulled again. A SHIELD that is unreachable, answers an error or has
/// no token in the Keychain just ends the run quietly; the next wake tries again. The token is never logged.
public final class FileBackupTask: BackupTask, @unchecked Sendable {
    public static let dataName = "observations.jsonl"
    public static let stateName = "state.json"
    public static let maxPages = 2000

    let dir: URL
    let endpoint: @Sendable () -> URL
    let tokens: TokenStore
    let session: URLSession
    let log: @Sendable (String) -> Void
    let interval: TimeInterval
    let pageLimit: Int
    private let lock = NSLock()
    private var running = false

    public init(dir: URL, endpoint: @escaping @Sendable () -> URL, tokens: TokenStore, interval: TimeInterval = 86_400, pageLimit: Int = 5000,
                requestTimeout: TimeInterval = 15, log: @escaping @Sendable (String) -> Void = { _ in }) {
        self.dir = dir; self.endpoint = endpoint; self.tokens = tokens; self.log = log
        self.interval = interval; self.pageLimit = pageLimit
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = requestTimeout
        cfg.timeoutIntervalForResource = requestTimeout * 4
        cfg.waitsForConnectivity = false
        cfg.httpCookieStorage = nil
        cfg.urlCache = nil
        session = URLSession(configuration: cfg)
    }

    var dataURL: URL { dir.appendingPathComponent(Self.dataName) }
    var stateURL: URL { dir.appendingPathComponent(Self.stateName) }

    public func runIfDue(now: Date) async {
        guard begin() else { return }
        defer { end() }

        if let s = loadState(), let last = s.lastRun.flatMap(ISO.date), last <= now, now.timeIntervalSince(last) < interval { return }
        do {
            try prepareDirectory()
            try await run(now: now)
        } catch let e as BackupError {
            log("backup: \(e.message); will try again at the next wake")
        } catch {
            log("backup: failed (\((error as? URLError)?.code.rawValue.description ?? "io error")); will try again at the next wake")
        }
    }

    private func begin() -> Bool { lock.withLock { if running { return false }; running = true; return true } }
    private func end() { lock.withLock { running = false } }

    struct BackupError: Error { var message: String }

    // MARK: run

    func run(now: Date) async throws {
        var state = loadState() ?? BackupState()
        try reconcileFile(&state)
        var added = 0
        var pages = 0
        var verified = state.lastId == 0
        while pages < Self.maxPages {
            pages += 1
            let since = verified ? state.lastId : state.lastId - 1
            let page = try await fetch(since: since)
            var lines = page.lines
            if !verified {
                // The page starts at the last row we hold: it must be that very row.
                guard let first = lines.first, first.id == state.lastId, Self.hash(first.bytes) == state.lastHash else {
                    try rotate(&state, now: now)
                    verified = true
                    continue
                }
                lines.removeFirst()
                verified = true
            }
            if !lines.isEmpty {
                var ids = state.lastId
                for l in lines { guard l.id > ids else { throw BackupError(message: "the SHIELD sent ids out of order") }; ids = l.id }
                guard ids == page.lastId else { throw BackupError(message: "the page's last id does not match its rows") }
                var data = Data()
                for l in lines { data.append(l.bytes); data.append(0x0A) }
                let newBytes = try appendDurably(data, expecting: state.bytes)
                state.lastId = ids; state.lastHash = Self.hash(lines[lines.count - 1].bytes); state.bytes = newBytes
                try saveState(state)
                added += lines.count
            }
            if !page.more { break }
            if lines.isEmpty { throw BackupError(message: "the SHIELD says there is more but sent nothing") }
        }
        state.lastRun = ISO.string(now)
        try saveState(state)
        log("backup: \(added) new observation(s), last id \(state.lastId)")
    }

    struct Line { var id: Int64; var bytes: Data }
    struct Page { var lines: [Line]; var lastId: Int64; var more: Bool }

    func fetch(since: Int64) async throws -> Page {
        guard let token = tokens.token(), !token.isEmpty else { throw BackupError(message: "no receiver token in the Keychain") }
        var comps = URLComponents(url: endpoint().appendingPathComponent("v1/export"), resolvingAgainstBaseURL: false)!
        comps.queryItems = [URLQueryItem(name: "since", value: String(max(0, since))), URLQueryItem(name: "limit", value: String(pageLimit))]
        var req = URLRequest(url: comps.url!)
        req.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        let (data, resp): (Data, URLResponse)
        do { (data, resp) = try await session.data(for: req) } catch {
            throw BackupError(message: "the SHIELD is not reachable (network \((error as? URLError)?.code.rawValue.description ?? "error"))")
        }
        guard let http = resp as? HTTPURLResponse else { throw BackupError(message: "not an HTTP response") }
        if http.statusCode == 401 { tokens.invalidate() }
        guard http.statusCode == 200 else { throw BackupError(message: "the export answered HTTP \(http.statusCode)") }
        guard let lastId = http.value(forHTTPHeaderField: "X-Last-Id").flatMap({ Int64($0) }) else { throw BackupError(message: "the export sent no X-Last-Id") }
        let more = http.value(forHTTPHeaderField: "X-More") == "1"
        var lines: [Line] = []
        if !data.isEmpty {
            guard data.last == 0x0A else { throw BackupError(message: "the export ended in the middle of a line") }
            for raw in data.dropLast().split(separator: 0x0A, omittingEmptySubsequences: false) {
                let bytes = Data(raw)
                guard let o = try? JSONSerialization.jsonObject(with: bytes) as? [String: Any], let id = (o["id"] as? NSNumber)?.int64Value else {
                    throw BackupError(message: "the export sent a line that is not an observation")
                }
                lines.append(Line(id: id, bytes: bytes))
            }
        }
        return Page(lines: lines, lastId: lastId, more: more)
    }

    // MARK: files

    func prepareDirectory() throws {
        let fm = FileManager.default
        if !fm.fileExists(atPath: dir.path) { try fm.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700]) }
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path)
    }

    func loadState() -> BackupState? {
        guard let d = try? Data(contentsOf: stateURL) else { return nil }
        return try? JSONDecoder().decode(BackupState.self, from: d)
    }

    /// Replace state.json atomically: temp file (0600), fsync, rename.
    func saveState(_ s: BackupState) throws {
        let enc = JSONEncoder(); enc.outputFormatting = [.sortedKeys]
        let tmp = dir.appendingPathComponent(".state.json.tmp")
        let fd = open(tmp.path, O_WRONLY | O_CREAT | O_TRUNC, 0o600)
        guard fd >= 0 else { throw BackupError(message: "cannot write the state file") }
        defer { close(fd) }
        fchmod(fd, 0o600)
        let bytes = try enc.encode(s)
        try Self.writeAll(fd, bytes)
        guard fsync(fd) == 0, rename(tmp.path, stateURL.path) == 0 else { throw BackupError(message: "cannot replace the state file") }
    }

    /// Make the data file agree with the state before appending: cut an interrupted tail; a file that is missing or shorter than the state says is lost, so start over.
    func reconcileFile(_ s: inout BackupState) throws {
        let size = (try? FileManager.default.attributesOfItem(atPath: dataURL.path)[.size] as? NSNumber)?.int64Value ?? 0
        if size > s.bytes {
            guard truncate(dataURL.path, off_t(s.bytes)) == 0 else { throw BackupError(message: "cannot trim the interrupted tail of the backup file") }
            log("backup: cut \(size - s.bytes) byte(s) left by an interrupted run")
        } else if size < s.bytes {
            log("backup: the backup file is shorter than recorded (\(size) < \(s.bytes) bytes); starting a new one")
            s = BackupState()
            try? FileManager.default.removeItem(at: dataURL)
            try saveState(s)
        }
    }

    /// The SHIELD no longer holds the row we last saw: keep the old file under a dated name, start fresh.
    func rotate(_ s: inout BackupState, now: Date) throws {
        let fm = FileManager.default
        let day = ISO.string(now).prefix(10)
        var target = dir.appendingPathComponent("observations-\(day).jsonl")
        var n = 1
        while fm.fileExists(atPath: target.path) { n += 1; target = dir.appendingPathComponent("observations-\(day)-\(n).jsonl") }
        if fm.fileExists(atPath: dataURL.path) { try fm.moveItem(at: dataURL, to: target) }
        log("backup: the SHIELD's observations do not continue the backup (reinstalled?); kept the old file as \(target.lastPathComponent) and started a new one")
        s = BackupState()
        try saveState(s)
    }

    /// Append, fsync, return the new length. `expecting` is the length the file must have (the state's): anything else means someone else wrote to it.
    func appendDurably(_ data: Data, expecting: Int64) throws -> Int64 {
        let fd = open(dataURL.path, O_WRONLY | O_APPEND | O_CREAT, 0o600)
        guard fd >= 0 else { throw BackupError(message: "cannot open the backup file") }
        defer { close(fd) }
        fchmod(fd, 0o600)
        var st = stat()
        guard fstat(fd, &st) == 0, Int64(st.st_size) == expecting else { throw BackupError(message: "the backup file changed under us") }
        try Self.writeAll(fd, data)
        guard fsync(fd) == 0 else { throw BackupError(message: "cannot flush the backup file") }
        return expecting + Int64(data.count)
    }

    static func writeAll(_ fd: Int32, _ data: Data) throws {
        try data.withUnsafeBytes { (p: UnsafeRawBufferPointer) in
            var off = 0
            while off < p.count {
                let n = write(fd, p.baseAddress! + off, p.count - off)
                if n < 0 { if errno == EINTR { continue }; throw BackupError(message: "write failed") }
                off += n
            }
        }
    }

    static func hash(_ d: Data) -> String { SHA256.hash(data: d).map { String(format: "%02x", $0) }.joined() }
}
