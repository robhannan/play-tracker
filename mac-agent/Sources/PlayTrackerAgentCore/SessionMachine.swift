import Foundation

public enum Blocker: Hashable, Sendable { case asleep, locked, sessionResigned }

public enum AgentEvent: Equatable, Sendable {
    /// The frontmost regular app changed; nil when it is not a game.
    case frontmostChanged(GameInfo?)
    /// An app quit. `gameID` is the game's id when it was a game, else nil (the event still resolves a pending grace).
    case terminated(gameID: String?)
    /// Sleep, screen lock, fast-user-switch away (on: true) or back (on: false).
    case blocker(Blocker, on: Bool)
    /// Any other event (an app launched, an app deactivated...). Only resolves a pending grace and records activity.
    case other
    /// The agent is stopping (SIGTERM) or the Mac is powering off: everything closes now.
    case shutdown
}

public struct OpenSession: Equatable, Sendable {
    public var id: String
    public var game: GameInfo
    public var start: Date
    /// When the game last stopped being frontmost, awake and unlocked; nil while it is being played.
    public var awaySince: Date?
    /// The last time the machine saw an event while this session was open (crash recovery uses it).
    public var lastEvent: Date
    /// The time the session is known to have lasted until: when it stopped being played, else the last event.
    public var lastKnownActive: Date { awaySince ?? lastEvent }
}

public struct ClosedSession: Equatable, Sendable {
    public var id: String
    public var game: GameInfo
    public var start: Date
    public var end: Date
}

/// The pure session state machine. No timers: the 2-minute "switched away" grace is resolved lazily. When the game
/// stops being played (another app in front, lock, sleep) the session stays open with `awaySince` set. The next event
/// decides it: if more than `grace` has passed the session is closed *at `awaySince`* (the time it lost focus); if
/// the same game is back in front within the grace it carries on as one session. Quitting the game closes it at
/// `awaySince` too. Time only comes in through `at:`, so tests are exact.
public struct SessionMachine: Sendable {
    public static let defaultGrace: TimeInterval = 120
    /// Sessions shorter than this are noise (an accidental cmd-tab) and are dropped.
    public static let minimumDuration: TimeInterval = 10

    public var grace: TimeInterval
    public private(set) var frontmost: GameInfo?
    public private(set) var blockers: Set<Blocker> = []
    public private(set) var open: OpenSession?

    public init(grace: TimeInterval = SessionMachine.defaultGrace) { self.grace = grace }

    /// Closed sessions this event produced (zero, one, or two when a grace expiry and a game switch coincide).
    public mutating func handle(_ event: AgentEvent, at: Date, newID: () -> String = { UUID().uuidString.lowercased() }) -> [ClosedSession] {
        var closed: [ClosedSession] = []
        func close(_ end: Date) {
            guard let o = open else { return }
            open = nil
            let e = max(end, o.start)
            if e.timeIntervalSince(o.start) >= Self.minimumDuration { closed.append(ClosedSession(id: o.id, game: o.game, start: o.start, end: e)) }
        }

        // 1. A pending grace that ran out is closed at the moment focus was lost, whatever this event is.
        if let o = open, let away = o.awaySince, at.timeIntervalSince(away) > grace { close(away) }

        // 2. Apply the event.
        switch event {
        case .frontmostChanged(let g): frontmost = g
        case .terminated(let id):
            if let id, frontmost?.id == id { frontmost = nil }
            if let id, let o = open, o.game.id == id { close(o.awaySince ?? at) }
        case .blocker(let b, let on):
            if on { blockers.insert(b) } else { blockers.remove(b) }
        case .other: break
        case .shutdown:
            if let o = open { close(o.awaySince ?? at) }
            return closed
        }

        // 3. Reconcile: is something being played now?
        let playing = frontmost != nil && blockers.isEmpty
        if var o = open {
            if playing, let f = frontmost, f.id == o.game.id {
                o.awaySince = nil
                o.lastEvent = at
                open = o
            } else if playing, let f = frontmost {
                close(o.awaySince ?? at)
                open = OpenSession(id: newID(), game: f, start: at, awaySince: nil, lastEvent: at)
            } else {
                if o.awaySince == nil { o.awaySince = at }
                o.lastEvent = at
                open = o
            }
        } else if playing, let f = frontmost {
            open = OpenSession(id: newID(), game: f, start: at, awaySince: nil, lastEvent: at)
        }
        return closed
    }
}
