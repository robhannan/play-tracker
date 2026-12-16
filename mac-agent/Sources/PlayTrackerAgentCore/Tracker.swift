import Foundation

/// Glue between events, the session machine, the spool and the sender. All on the main actor; no timers.
///
/// Spool/dedupe design: the open session is written to the spool at start (`end: null`) and updated on each event, so
/// a crash loses at most the time since the last event. Only closed sessions are sent (the receiver ignores a repeated
/// dedupe_key, so an open row could never be updated). Closing is idempotent: dedupe_key `mac:<session uuid>`.
@MainActor
public final class Tracker {
    public private(set) var machine: SessionMachine
    let spool: SpoolStore
    let sender: ObservationSender
    let backup: BackupTask
    let now: () -> Date
    let log: (String) -> Void
    let newID: () -> String
    static let batchSize = 1000

    private var flushing = false
    private var flushAgain = false
    private var flushTask: Task<Void, Never>?

    public init(spool: SpoolStore, sender: ObservationSender, backup: BackupTask = NoBackup(),
                grace: TimeInterval = SessionMachine.defaultGrace,
                now: @escaping () -> Date = Date.init, log: @escaping (String) -> Void = { _ in },
                newID: @escaping () -> String = { UUID().uuidString.lowercased() }) {
        self.spool = spool; self.sender = sender; self.backup = backup
        self.machine = SessionMachine(grace: grace)
        self.now = now; self.log = log; self.newID = newID
    }

    /// Agent start: close sessions left open by a previous run, feed in the current frontmost app, then send.
    public func start(frontmost: GameInfo?) async {
        recoverDanglingSessions()
        handle(.frontmostChanged(frontmost), at: now(), flush: false)
        await flush()
        await backup.runIfDue(now: now())   // WP10: also at agent start (the task itself limits it to once a day)
    }

    /// A session left open (crash, kill -9, power cut) is closed at its last recorded activity: the time it lost focus
    /// if it had, else the last event the agent saw. That undercounts the unobserved tail rather than inventing time.
    func recoverDanglingSessions() {
        for e in spool.load() where e.isOpen {
            let start = ISO.date(e.start) ?? now()
            let last = max(start, ISO.date(e.lastSeen) ?? start)
            if last.timeIntervalSince(start) < SessionMachine.minimumDuration {
                spool.remove(ids: [e.id])
                log("dropped a dangling session shorter than \(Int(SessionMachine.minimumDuration)) s")
            } else {
                var c = e; c.end = ISO.string(last)
                spool.upsert(c)
                log("closed a dangling session from a previous run at its last recorded activity")
            }
        }
    }

    /// Feed one event. Sends are started (not awaited) when the event ended a session or is a wake; use
    /// `waitForSends()` in tests.
    public func handle(_ event: AgentEvent, at: Date? = nil, flush doFlush: Bool = true) {
        let t = at ?? now()
        let wasOpenID = machine.open?.id
        let closed = machine.handle(event, at: t, newID: newID)
        for c in closed {
            spool.upsert(SpoolEntry(id: c.id, gameID: c.game.id, title: c.game.title, via: c.game.via,
                                    start: ISO.string(c.start), end: ISO.string(c.end), lastSeen: ISO.string(c.end)))
        }
        // A session that was open and is now neither open nor closed was shorter than the minimum: drop its row.
        if let id = wasOpenID, machine.open?.id != id, !closed.contains(where: { $0.id == id }) { spool.remove(ids: [id]) }
        if let o = machine.open {
            spool.upsert(SpoolEntry(id: o.id, gameID: o.game.id, title: o.game.title, via: o.game.via,
                                    start: ISO.string(o.start), end: nil, lastSeen: ISO.string(o.lastKnownActive)))
        }
        var wake = false
        if case .blocker(.asleep, on: false) = event { wake = true }
        if doFlush && (!closed.isEmpty || wake) {
            flushTask = Task { [weak self] in
                await self?.flush()
                if wake, let self { await self.backup.runIfDue(now: self.now()) }
            }
        }
    }

    public func waitForSends() async { await flushTask?.value }

    /// Send every closed entry. Entries leave the spool only after a 200; any failure keeps them for the next of
    /// session end, wake, agent start. Serialised: a request during a send makes it go round once more.
    public func flush() async {
        if flushing { flushAgain = true; return }
        flushing = true
        defer { flushing = false }
        repeat {
            flushAgain = false
            let closed = spool.load().filter { !$0.isOpen }
            var index = 0
            while index < closed.count {
                let chunk = Array(closed[index..<min(index + Self.batchSize, closed.count)])
                switch await sender.send(chunk.map(WireObservation.init(entry:))) {
                case .sent(let stored, let dups):
                    spool.remove(ids: Set(chunk.map(\.id)))
                    log("sent \(chunk.count) session(s): stored \(stored), duplicates \(dups)")
                case .failed(let why):
                    log("send failed (\(why)); \(closed.count - index) session(s) kept in the spool")
                    return
                }
                index += Self.batchSize
            }
        } while flushAgain
    }
}
