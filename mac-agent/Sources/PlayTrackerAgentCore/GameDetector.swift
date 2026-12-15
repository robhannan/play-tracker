import Foundation

/// What the agent knows about a running app. Built by the executable from NSRunningApplication and the bundle's
/// Info.plist; nothing here needs a window, Screen Recording or Accessibility.
public struct AppDescriptor: Equatable, Sendable {
    public var bundleID: String?
    public var path: String          // the .app bundle path, or the executable path when there is no bundle
    public var name: String
    public var category: String?     // LSApplicationCategoryType

    public init(bundleID: String?, path: String, name: String, category: String?) {
        self.bundleID = bundleID; self.path = path; self.name = name; self.category = category
    }
}

/// A game as it goes on the wire: source_game_id = id, title, and payload.via.
public struct GameInfo: Equatable, Hashable, Codable, Sendable {
    public var id: String
    public var title: String
    public var via: String?
    public init(id: String, title: String, via: String? = nil) { self.id = id; self.title = title; self.via = via }
}

public enum GameDetector {
    /// Not games even though some carry a games category: stores, launchers and compatibility layers.
    public static let builtinNonGames: Set<String> = [
        "com.valvesoftware.steam", "com.epicgames.launcher", "com.epicgames.epicgameslauncher",
        "net.battle.app", "com.blizzard.battle.net", "com.gog.galaxy", "com.codeweavers.crossover",
        "com.codeweavers.crossover.launcher", "com.heroicgameslauncher.hgl", "com.ea.app", "com.ea.mac.origin",
        "org.winehq.wine", "com.apple.gamecenter", "com.apple.games", "com.itch.itch", "io.itch.app",
        "com.ubisoft.uplay", "com.ubisoft.connect", "com.parallels.desktop.console", "com.utmapp.utm",
    ]
    public static let builtinNonGameNames: Set<String> = ["steam", "crossover", "steam helper", "epic games launcher", "battle.net", "gog galaxy"]

    /// Steam libraries (the default one in Application Support, or any `SteamLibrary` on another volume) all have
    /// `steamapps/common/<game>` in the path.
    public static func isInSteamLibrary(path: String) -> Bool {
        path.range(of: "/steamapps/common/", options: .caseInsensitive) != nil
    }

    /// A CrossOver bottle holds Windows games run through Wine; those are games without a `via`.
    public static func isInCrossOverBottle(path: String) -> Bool {
        path.range(of: "/CrossOver/Bottles/", options: .caseInsensitive) != nil
    }

    public static func isGamesCategory(_ category: String?) -> Bool {
        guard let c = category?.lowercased() else { return false }
        if c == "public.app-category.games" { return true }
        return c.hasPrefix("public.app-category.") && c.hasSuffix("-games")
    }

    static func matches(_ entries: [String], _ app: AppDescriptor) -> Bool {
        for e in entries where !e.isEmpty {
            if e.hasPrefix("/") { if app.path.hasPrefix(e) { return true } }
            else if let b = app.bundleID, b == e { return true }
            else if app.name.caseInsensitiveCompare(e) == .orderedSame { return true }
        }
        return false
    }

    /// Order: user deny, user allow, built-in non-games, Steam library path, CrossOver bottle, games category.
    public static func detect(_ app: AppDescriptor, config: AgentConfig) -> GameInfo? {
        if matches(config.deny, app) { return nil }
        let id = app.bundleID ?? app.path
        let title = app.name.isEmpty ? id : app.name
        let steam = isInSteamLibrary(path: app.path)
        if matches(config.allow, app) { return GameInfo(id: id, title: title, via: steam ? "steam" : nil) }
        if let b = app.bundleID, builtinNonGames.contains(b.lowercased()) { return nil }
        if builtinNonGameNames.contains(app.name.lowercased()) && !steam { return nil }
        if steam { return GameInfo(id: id, title: title, via: "steam") }
        if isInCrossOverBottle(path: app.path) { return GameInfo(id: id, title: title) }
        if isGamesCategory(app.category) { return GameInfo(id: id, title: title) }
        return nil
    }
}
