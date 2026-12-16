import Foundation

public enum SendResult: Equatable, Sendable {
    case sent(stored: Int, duplicates: Int)
    /// Anything but a 200 (or no token, or the network failing). The spool keeps the entries.
    case failed(String)
}

public protocol ObservationSender: Sendable {
    func send(_ batch: [WireObservation]) async -> SendResult
}

/// The receiver token: Keychain service `play-tracker`, account `receiver.token` in the real agent; faked in tests.
public protocol TokenStore: Sendable {
    func token() -> String?
    /// The receiver said 401: forget any cached token so the next `token()` reads the source again.
    func invalidate()
}

public extension TokenStore {
    func invalidate() {}
}

/// POST /v1/observations with a Bearer token (plan 4.4). Short timeouts; the token and the URL's query are never
/// logged or put in an error message.
public struct ReceiverSender: ObservationSender {
    let endpoint: @Sendable () -> URL
    let tokens: TokenStore
    let session: URLSession

    public init(endpoint: @escaping @Sendable () -> URL, tokens: TokenStore, requestTimeout: TimeInterval = 8) {
        self.endpoint = endpoint
        self.tokens = tokens
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = requestTimeout
        cfg.timeoutIntervalForResource = requestTimeout * 2
        cfg.waitsForConnectivity = false
        cfg.httpCookieStorage = nil
        cfg.urlCache = nil
        session = URLSession(configuration: cfg)
    }

    public func send(_ batch: [WireObservation]) async -> SendResult {
        guard !batch.isEmpty else { return .sent(stored: 0, duplicates: 0) }
        guard let token = tokens.token(), !token.isEmpty else { return .failed("no receiver token in the Keychain") }
        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        guard let body = try? enc.encode(batch) else { return .failed("could not encode the batch") }
        var req = URLRequest(url: endpoint().appendingPathComponent("v1/observations"))
        req.httpMethod = "POST"
        req.httpBody = body
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        do {
            let (data, resp) = try await session.data(for: req)
            guard let http = resp as? HTTPURLResponse else { return .failed("not an HTTP response") }
            if http.statusCode == 401 { tokens.invalidate() }
            guard http.statusCode == 200 else { return .failed("HTTP \(http.statusCode)") }
            struct Ack: Decodable { var stored: Int; var duplicates: Int }
            guard let ack = try? JSONDecoder().decode(Ack.self, from: data) else { return .failed("HTTP 200 without a stored/duplicates answer") }
            return .sent(stored: ack.stored, duplicates: ack.duplicates)
        } catch {
            return .failed("network: \((error as? URLError)?.code.rawValue.description ?? "error")")
        }
    }
}

/// WP10 backup (`FileBackupTask` in Backup.swift): the Tracker calls `runIfDue` at agent start and right after a wake's send attempt; the task
/// keeps its own once-a-day bookkeeping.
public protocol BackupTask: Sendable {
    func runIfDue(now: Date) async
}

public struct NoBackup: BackupTask {
    public init() {}
    public func runIfDue(now: Date) async {}
}
