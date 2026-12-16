import Foundation

/// Reads the underlying store (the Keychain) at most once per process: a Keychain read can raise a macOS prompt, so the
/// token is kept in memory. `invalidate()` (called on a 401) drops it so the next call re-reads, which picks up a token
/// that was rotated on the SHIELD. A missing token is not cached (no item means no prompt, and it may be stored later).
public final class CachedTokenStore: TokenStore, @unchecked Sendable {
    private let source: TokenStore
    private let lock = NSLock()
    private var cached: String?

    public init(_ source: TokenStore) { self.source = source }

    public func token() -> String? {
        lock.lock(); defer { lock.unlock() }
        if let cached { return cached }
        let t = source.token()
        if let t, !t.isEmpty { cached = t }
        return t
    }

    public func invalidate() {
        lock.lock(); cached = nil; lock.unlock()
    }
}

public enum TokenInput {
    /// The token piped to `--store-token`: trailing newlines are dropped; it must be non-empty and made only of
    /// printable ASCII (no spaces, no control characters). Returns nil otherwise. Never reports the content.
    public static func parse(_ data: Data) -> String? {
        var bytes = Array(data)
        while let last = bytes.last, last == 10 || last == 13 { bytes.removeLast() }
        guard !bytes.isEmpty, bytes.allSatisfy({ $0 > 0x20 && $0 < 0x7F }) else { return nil }
        return String(decoding: bytes, as: UTF8.self)
    }
}
