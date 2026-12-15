import Foundation

public enum ISO {
    /// UTC, whole seconds, "2026-12-15T10:00:00Z": what the receiver's Instant.parse and derive expect.
    public static func string(_ d: Date) -> String {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        return f.string(from: Date(timeIntervalSince1970: d.timeIntervalSince1970.rounded(.down)))
    }
    public static func date(_ s: String) -> Date? {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        if let d = f.date(from: s) { return d }
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f.date(from: s)
    }
}

/// The receiver's observation shape (core/Model.kt `Observation.toJson`, plan 4.2/4.3/4.4), kind `session`.
public struct WireObservation: Codable, Equatable, Sendable {
    public struct Payload: Codable, Equatable, Sendable {
        public var start: String
        public var end: String?
        public var via: String?
        enum CodingKeys: String, CodingKey { case start, end, via }
        public func encode(to encoder: Encoder) throws {
            var c = encoder.container(keyedBy: CodingKeys.self)
            try c.encode(start, forKey: .start)
            try c.encode(end, forKey: .end)                 // null when open (never sent), a time when closed
            try c.encodeIfPresent(via, forKey: .via)        // only ever "steam"; absent otherwise
        }
    }
    public var source = "mac"
    public var kind = "session"
    public var observedAt: String
    public var sourceGameId: String
    public var title: String
    public var platform = "mac"
    public var payload: Payload
    public var dedupeKey: String

    enum CodingKeys: String, CodingKey {
        case source, kind, observedAt = "observed_at", sourceGameId = "source_game_id", title, platform, payload, dedupeKey = "dedupe_key"
    }

    static func clip(_ s: String) -> String { s.count <= 512 ? s : String(s.prefix(512)) }  // receiver MAX_FIELD

    public init(entry: SpoolEntry) {
        observedAt = entry.end ?? entry.start
        sourceGameId = Self.clip(entry.gameID)
        title = Self.clip(entry.title)
        payload = Payload(start: entry.start, end: entry.end, via: entry.via)
        dedupeKey = "mac:" + entry.id
    }
}
