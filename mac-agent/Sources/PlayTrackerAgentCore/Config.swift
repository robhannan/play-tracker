import Foundation

/// `~/Library/Application Support/play-tracker/config.json` (path injectable). Every field is optional.
///
///     { "receiver_url": "http://192.168.1.40:8473",
///       "allow": ["com.example.SomeGame", "Some Game Name", "/Applications/Games/"],
///       "deny":  ["com.example.NotAGame"] }
///
/// An entry matches an app by bundle id (exact), by display name (case-insensitive, exact), or, when it starts with
/// "/", by a path prefix of the app bundle.
public struct AgentConfig: Codable, Equatable, Sendable {
    public static let defaultReceiver = "http://192.168.1.40:8473"

    public var receiverURL: String
    public var allow: [String]
    public var deny: [String]

    public init(receiverURL: String = AgentConfig.defaultReceiver, allow: [String] = [], deny: [String] = []) {
        self.receiverURL = receiverURL
        self.allow = allow
        self.deny = deny
    }

    enum CodingKeys: String, CodingKey { case receiverURL = "receiver_url", allow, deny }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        receiverURL = try c.decodeIfPresent(String.self, forKey: .receiverURL) ?? AgentConfig.defaultReceiver
        allow = try c.decodeIfPresent([String].self, forKey: .allow) ?? []
        deny = try c.decodeIfPresent([String].self, forKey: .deny) ?? []
    }

    /// Missing or unreadable file gives the defaults (the agent must keep working without a config).
    public static func load(from url: URL) -> AgentConfig {
        guard let data = try? Data(contentsOf: url),
              let cfg = try? JSONDecoder().decode(AgentConfig.self, from: data) else { return AgentConfig() }
        return cfg
    }

    /// Only plain http(s) URLs are used; anything else falls back to the default.
    public var receiverEndpoint: URL {
        if let u = URL(string: receiverURL), let s = u.scheme?.lowercased(), s == "http" || s == "https", u.host != nil { return u }
        return URL(string: AgentConfig.defaultReceiver)!
    }
}
