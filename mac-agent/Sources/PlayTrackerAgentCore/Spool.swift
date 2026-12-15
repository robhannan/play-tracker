import Foundation

/// One session in the spool. `end == nil` means open: kept only for crash recovery, never sent (the receiver ignores
/// a repeated dedupe_key, so an open row sent early could never be completed).
public struct SpoolEntry: Codable, Equatable, Sendable {
    public var id: String            // per-session UUID; the dedupe_key is "mac:" + id
    public var gameID: String
    public var title: String
    public var via: String?
    public var start: String
    public var end: String?
    public var lastSeen: String      // last time the machine knew the session was alive (recovery closes at this)

    public var isOpen: Bool { end == nil }

    enum CodingKeys: String, CodingKey { case id, gameID = "game_id", title, via, start, end, lastSeen = "last_seen" }

    public init(id: String, gameID: String, title: String, via: String?, start: String, end: String?, lastSeen: String) {
        self.id = id; self.gameID = gameID; self.title = title; self.via = via; self.start = start; self.end = end; self.lastSeen = lastSeen
    }
}

public protocol SpoolStore: AnyObject {
    func load() -> [SpoolEntry]
    /// Insert or replace by id.
    func upsert(_ entry: SpoolEntry)
    func remove(ids: Set<String>)
}

/// `spool.jsonl`: one entry per line, rewritten atomically on each change (it holds a handful of lines). A corrupt
/// line is skipped, not fatal.
public final class FileSpool: SpoolStore {
    let url: URL
    private var entries: [SpoolEntry]

    public init(url: URL) {
        self.url = url
        var loaded: [SpoolEntry] = []
        if let text = try? String(contentsOf: url, encoding: .utf8) {
            let dec = JSONDecoder()
            for line in text.split(separator: "\n") where !line.isEmpty {
                if let e = try? dec.decode(SpoolEntry.self, from: Data(line.utf8)) { loaded.append(e) }
            }
        }
        entries = loaded
    }

    public func load() -> [SpoolEntry] { entries }

    public func upsert(_ entry: SpoolEntry) {
        if let i = entries.firstIndex(where: { $0.id == entry.id }) {
            if entries[i] == entry { return }
            entries[i] = entry
        } else { entries.append(entry) }
        save()
    }

    public func remove(ids: Set<String>) {
        let before = entries.count
        entries.removeAll { ids.contains($0.id) }
        if entries.count != before { save() }
    }

    private func save() {
        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        var out = Data()
        for e in entries { if let d = try? enc.encode(e) { out.append(d); out.append(10) } }
        let dir = url.deletingLastPathComponent()
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        try? out.write(to: url, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }
}

public final class MemorySpool: SpoolStore {
    public var entries: [SpoolEntry]
    public init(_ entries: [SpoolEntry] = []) { self.entries = entries }
    public func load() -> [SpoolEntry] { entries }
    public func upsert(_ entry: SpoolEntry) {
        if let i = entries.firstIndex(where: { $0.id == entry.id }) { entries[i] = entry } else { entries.append(entry) }
    }
    public func remove(ids: Set<String>) { entries.removeAll { ids.contains($0.id) } }
}
