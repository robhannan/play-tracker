// play-tracker-agent: wires NSWorkspace / DistributedNotificationCenter events into PlayTrackerAgentCore.
// Events only: no timers, no polling. No Screen Recording, no Accessibility, no window contents, no screenshots.
//
//   play-tracker-agent                          run (launchd does this at login)
//   play-tracker-agent --support-dir DIR        keep spool/config in DIR (default ~/Library/Application Support/play-tracker)
//   play-tracker-agent --config FILE            config path (default DIR/config.json)
//
// Test mode: with --support-dir the token is taken from the environment variable PLAY_TRACKER_TEST_TOKEN instead of the
// Keychain, so a run against a local stub receiver never touches the real Keychain.
import AppKit
import Foundation
import PlayTrackerAgentCore
import Security

struct KeychainTokenStore: TokenStore {
    func token() -> String? {
        let q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "play-tracker",
            kSecAttrAccount as String: "receiver.token",
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return String(data: d, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

struct EnvTokenStore: TokenStore {
    func token() -> String? { ProcessInfo.processInfo.environment["PLAY_TRACKER_TEST_TOKEN"] }
}

func argValue(_ name: String) -> String? {
    let a = CommandLine.arguments
    guard let i = a.firstIndex(of: name), i + 1 < a.count else { return nil }
    return a[i + 1]
}

func log(_ s: String) {
    let f = ISO8601DateFormatter()
    FileHandle.standardError.write(Data("\(f.string(from: Date())) \(s)\n".utf8))
}

nonisolated(unsafe) var signalSources: [DispatchSourceSignal] = []
let testMode = argValue("--support-dir") != nil
let supportDir = argValue("--support-dir").map { URL(fileURLWithPath: $0) }
    ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support/play-tracker")
let configURL = argValue("--config").map { URL(fileURLWithPath: $0) } ?? supportDir.appendingPathComponent("config.json")

func descriptor(_ app: NSRunningApplication) -> AppDescriptor? {
    guard app.activationPolicy == .regular else { return nil }
    let bundle = app.bundleURL.flatMap { Bundle(url: $0) }
    let path = app.bundleURL?.path ?? app.executableURL?.path
    guard let path else { return nil }
    return AppDescriptor(bundleID: app.bundleIdentifier, path: path,
                         name: app.localizedName ?? (path as NSString).lastPathComponent,
                         category: bundle?.object(forInfoDictionaryKey: "LSApplicationCategoryType") as? String)
}

MainActor.assumeIsolated {
    let tokens: TokenStore = testMode ? EnvTokenStore() : KeychainTokenStore()
    let sender = ReceiverSender(endpoint: { AgentConfig.load(from: configURL).receiverEndpoint }, tokens: tokens)
    // WP10: once a day (at start and on wake) pull the SHIELD's observations into <support dir>/backup/observations.jsonl
    let backup = FileBackupTask(dir: supportDir.appendingPathComponent("backup"), endpoint: { AgentConfig.load(from: configURL).receiverEndpoint },
                                tokens: tokens, log: log)
    let tracker = Tracker(spool: FileSpool(url: supportDir.appendingPathComponent("spool.jsonl")),
                          sender: sender, backup: backup, log: log)

    func game(_ app: NSRunningApplication?) -> GameInfo? {
        guard let app, let d = descriptor(app) else { return nil }
        return GameDetector.detect(d, config: AgentConfig.load(from: configURL))
    }
    func runningApp(_ n: Notification) -> NSRunningApplication? { n.userInfo?[NSWorkspace.applicationUserInfoKey] as? NSRunningApplication }

    let ws = NSWorkspace.shared.notificationCenter
    let dist = DistributedNotificationCenter.default()
    func on(_ center: NotificationCenter, _ name: Notification.Name, _ body: @escaping @MainActor (Notification) -> Void) {
        center.addObserver(forName: name, object: nil, queue: .main) { n in nonisolated(unsafe) let note = n; MainActor.assumeIsolated { body(note) } }
    }

    on(ws, NSWorkspace.didActivateApplicationNotification) { n in tracker.handle(.frontmostChanged(game(runningApp(n)))) }
    on(ws, NSWorkspace.didTerminateApplicationNotification) { n in tracker.handle(.terminated(gameID: game(runningApp(n))?.id)) }
    on(ws, NSWorkspace.didLaunchApplicationNotification) { _ in tracker.handle(.other) }
    on(ws, NSWorkspace.didDeactivateApplicationNotification) { _ in tracker.handle(.other) }
    on(ws, NSWorkspace.willSleepNotification) { _ in tracker.handle(.blocker(.asleep, on: true)) }
    on(ws, NSWorkspace.didWakeNotification) { _ in tracker.handle(.blocker(.asleep, on: false)) }
    on(ws, NSWorkspace.sessionDidResignActiveNotification) { _ in tracker.handle(.blocker(.sessionResigned, on: true)) }
    on(ws, NSWorkspace.sessionDidBecomeActiveNotification) { _ in tracker.handle(.blocker(.sessionResigned, on: false)) }
    on(ws, NSWorkspace.willPowerOffNotification) { _ in tracker.handle(.shutdown) }
    on(dist, Notification.Name("com.apple.screenIsLocked")) { _ in tracker.handle(.blocker(.locked, on: true)) }
    on(dist, Notification.Name("com.apple.screenIsUnlocked")) { _ in tracker.handle(.blocker(.locked, on: false)) }

    // launchd stops the agent with SIGTERM: close the open session at once (spooled; sent at the next start).
    for sig in [SIGTERM, SIGINT] {
        signal(sig, SIG_IGN)
        let src = DispatchSource.makeSignalSource(signal: sig, queue: .main)
        src.setEventHandler { MainActor.assumeIsolated { tracker.handle(.shutdown, flush: false); exit(0) } }
        src.resume()
        signalSources.append(src)
    }

    log("play-tracker-agent started")
    Task { await tracker.start(frontmost: game(NSWorkspace.shared.frontmostApplication)) }
}
RunLoop.main.run()
