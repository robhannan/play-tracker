import Testing
import Foundation
@testable import PlayTrackerAgentCore

struct DetectorTests {
    func app(_ id: String?, _ name: String = "App", path: String = "/Applications/App.app", cat: String? = nil) -> AppDescriptor {
        AppDescriptor(bundleID: id, path: path, name: name, category: cat)
    }
    let cfg = AgentConfig()

    @Test func gamesCategoryAndSubtypes() {
        #expect(GameDetector.detect(app("a.b", cat: "public.app-category.games"), config: cfg)?.id == "a.b")
        for sub in ["action", "role-playing", "card", "board", "puzzle", "strategy", "simulation", "sports", "racing", "trivia", "word", "adventure", "arcade", "casino", "family", "music", "educational"] {
            #expect(GameDetector.detect(app("a.\(sub)", cat: "public.app-category.\(sub)-games"), config: cfg) != nil, "\(sub)")
        }
        #expect(GameDetector.detect(app("a.b", cat: "public.app-category.productivity"), config: cfg) == nil)
        #expect(GameDetector.detect(app("a.b", cat: "public.app-category.games-guide"), config: cfg) == nil)
        #expect(GameDetector.detect(app("a.b", cat: nil), config: cfg) == nil)
        #expect(GameDetector.detect(app("a.b", cat: "PUBLIC.APP-CATEGORY.ACTION-GAMES"), config: cfg) != nil)
    }

    @Test func fieldsOfTheGame() {
        let g = GameDetector.detect(app("com.x.game", "Cool Game", cat: "public.app-category.games"), config: cfg)
        #expect(g == GameInfo(id: "com.x.game", title: "Cool Game", via: nil))
    }

    @Test func noBundleIDUsesThePath() {
        let g = GameDetector.detect(app(nil, "Raw", path: "/Users/me/Raw/bin/raw", cat: "public.app-category.games"), config: cfg)
        #expect(g?.id == "/Users/me/Raw/bin/raw")
    }

    @Test func allowAndDenyLists() {
        let c = AgentConfig(allow: ["com.allowed.app", "Named Game", "/Games/"], deny: ["com.denied.game", "Denied Name"])
        #expect(GameDetector.detect(app("com.allowed.app"), config: c) != nil)
        #expect(GameDetector.detect(app("x", "named game"), config: c) != nil)
        #expect(GameDetector.detect(app("x", path: "/Games/Foo.app"), config: c) != nil)
        #expect(GameDetector.detect(app("x", path: "/Other/Foo.app"), config: c) == nil)
        #expect(GameDetector.detect(app("com.denied.game", cat: "public.app-category.games"), config: c) == nil)
        #expect(GameDetector.detect(app("y", "Denied Name", cat: "public.app-category.games"), config: c) == nil)
        // deny beats allow
        let both = AgentConfig(allow: ["z"], deny: ["z"])
        #expect(GameDetector.detect(app("z"), config: both) == nil)
    }

    @Test func steamAndLaunchersAreNotGames() {
        for id in ["com.valvesoftware.steam", "com.codeweavers.CrossOver", "com.epicgames.launcher", "net.battle.app"] {
            #expect(GameDetector.detect(app(id, cat: "public.app-category.games"), config: cfg) == nil, "\(id)")
        }
        #expect(GameDetector.detect(app(nil, "Steam", path: "/Applications/Steam.app", cat: "public.app-category.games"), config: cfg) == nil)
    }

    @Test func steamLibraryAppsAreGamesViaSteam() {
        let p = "/Users/me/Library/Application Support/Steam/steamapps/common/Hades/Hades.app"
        let g = GameDetector.detect(app("com.supergiant.hades", "Hades", path: p), config: cfg)
        #expect(g == GameInfo(id: "com.supergiant.hades", title: "Hades", via: "steam"))
        let other = "/Volumes/Games/SteamLibrary/steamapps/common/Foo/Foo.app"
        #expect(GameDetector.detect(app("com.foo", path: other), config: cfg)?.via == "steam")
        #expect(GameDetector.detect(app("com.foo", path: "/Applications/SteamApps/Foo.app"), config: cfg) == nil)
    }

    @Test func crossOverBottleGamesHaveNoVia() {
        let p = "/Users/me/Library/Application Support/CrossOver/Bottles/Win10/drive_c/Game.app"
        let g = GameDetector.detect(app("com.win.game", "Win Game", path: p), config: cfg)
        #expect(g != nil && g?.via == nil)
    }

    @Test func configFileLoads() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("pt-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let f = dir.appendingPathComponent("config.json")
        #expect(AgentConfig.load(from: f) == AgentConfig())
        try Data(#"{"receiver_url":"http://10.0.0.5:8473","allow":["a"]}"#.utf8).write(to: f)
        let c = AgentConfig.load(from: f)
        #expect(c.receiverEndpoint.absoluteString == "http://10.0.0.5:8473")
        #expect(c.allow == ["a"] && c.deny == [])
        try Data("not json".utf8).write(to: f)
        #expect(AgentConfig.load(from: f).receiverEndpoint.absoluteString == "http://192.168.1.40:8473")
        #expect(AgentConfig(receiverURL: "file:///etc/passwd").receiverEndpoint.absoluteString == "http://192.168.1.40:8473")
    }
}
