import Testing
import Foundation
@testable import PlayTrackerAgentCore

struct MachineTests {
    let t0 = Date(timeIntervalSince1970: 1_800_000_000)
    func at(_ s: TimeInterval) -> Date { t0.addingTimeInterval(s) }
    let a = GameInfo(id: "com.a", title: "A")
    let b = GameInfo(id: "com.b", title: "B", via: "steam")

    func run(_ steps: [(TimeInterval, AgentEvent)]) -> (closed: [ClosedSession], machine: SessionMachine) {
        var m = SessionMachine()
        var out: [ClosedSession] = []
        var n = 0
        for (s, e) in steps { out += m.handle(e, at: at(s), newID: { n += 1; return "s\(n)" }) }
        return (out, m)
    }

    @Test func fiveMinutesAwayOneMinuteBackThenQuitIsOneSixMinuteSession() {
        // play 0-300, switch to another app 300-360, back, play until 420 (total 7 min wall; 6 min of play), then quit
        let r = run([(0, .frontmostChanged(a)), (300, .frontmostChanged(nil)), (360, .frontmostChanged(a)), (420, .terminated(gameID: "com.a"))])
        #expect(r.closed.count == 1)
        #expect(r.closed[0].start == at(0) && r.closed[0].end == at(420))
        #expect(r.machine.open == nil)
    }

    @Test func awayLongerThanGraceSplitsAtTheTimeFocusWasLost() {
        let r = run([(0, .frontmostChanged(a)), (300, .frontmostChanged(nil)), (300 + 121, .frontmostChanged(a)), (900, .terminated(gameID: "com.a"))])
        #expect(r.closed.count == 2)
        #expect(r.closed[0].start == at(0) && r.closed[0].end == at(300))
        #expect(r.closed[1].start == at(421) && r.closed[1].end == at(900))
    }

    @Test func exactlyTheGraceStillContinues() {
        let r = run([(0, .frontmostChanged(a)), (60, .frontmostChanged(nil)), (180, .frontmostChanged(a)), (240, .terminated(gameID: "com.a"))])
        #expect(r.closed.count == 1 && r.closed[0].end == at(240))
    }

    @Test func gameQuitWhileNotFrontmostClosesWhenFocusWasLost() {
        let r = run([(0, .frontmostChanged(a)), (200, .frontmostChanged(nil)), (260, .terminated(gameID: "com.a"))])
        #expect(r.closed.count == 1 && r.closed[0].end == at(200))
    }

    @Test func gameQuitMuchLaterStillEndsWhenFocusWasLost() {
        let r = run([(0, .frontmostChanged(a)), (200, .frontmostChanged(nil)), (7200, .terminated(gameID: "com.a"))])
        #expect(r.closed.count == 1 && r.closed[0].end == at(200))
    }

    @Test func unrelatedLaterEventClosesTheExpiredSession() {
        let r = run([(0, .frontmostChanged(a)), (200, .frontmostChanged(nil)), (200 + 500, .other)])
        #expect(r.closed.count == 1 && r.closed[0].end == at(200))
        #expect(r.machine.open == nil)
    }

    @Test func unrelatedEventWithinGraceKeepsItOpen() {
        let r = run([(0, .frontmostChanged(a)), (200, .frontmostChanged(nil)), (230, .other), (240, .terminated(gameID: "com.zzz"))])
        #expect(r.closed.isEmpty)
        #expect(r.machine.open?.awaySince == at(200))
    }

    @Test func sleepEndsTheSessionAtSleepTimeAfterALongNap() {
        let r = run([(0, .frontmostChanged(a)), (600, .blocker(.asleep, on: true)), (600 + 28800, .blocker(.asleep, on: false))])
        #expect(r.closed.count == 1 && r.closed[0].end == at(600))
        // the game is still frontmost on wake, so a new session starts at the wake
        #expect(r.machine.open?.start == at(600 + 28800))
    }

    @Test func shortLockDoesNotSplit() {
        let r = run([(0, .frontmostChanged(a)), (600, .blocker(.locked, on: true)), (630, .blocker(.locked, on: false)), (700, .terminated(gameID: "com.a"))])
        #expect(r.closed.count == 1 && r.closed[0].end == at(700))
    }

    @Test func longLockEndsAtLockTime() {
        let r = run([(0, .frontmostChanged(a)), (600, .blocker(.locked, on: true)), (1800, .blocker(.locked, on: false)), (2000, .terminated(gameID: "com.a"))])
        #expect(r.closed.count == 2)
        #expect(r.closed[0].end == at(600))
        #expect(r.closed[1].start == at(1800) && r.closed[1].end == at(2000))
    }

    @Test func gameActivatedWhileLockedDoesNotStart() {
        let r = run([(0, .blocker(.locked, on: true)), (10, .frontmostChanged(a))])
        #expect(r.machine.open == nil)
    }

    @Test func sessionResignEndsLikeLock() {
        let r = run([(0, .frontmostChanged(a)), (300, .blocker(.sessionResigned, on: true)), (3000, .blocker(.sessionResigned, on: false))])
        #expect(r.closed.count == 1 && r.closed[0].end == at(300))
    }

    @Test func switchingDirectlyBetweenTwoGames() {
        let r = run([(0, .frontmostChanged(a)), (300, .frontmostChanged(b)), (900, .terminated(gameID: "com.b"))])
        #expect(r.closed.count == 2)
        #expect(r.closed[0].game == a && r.closed[0].end == at(300))
        #expect(r.closed[1].game == b && r.closed[1].start == at(300) && r.closed[1].end == at(900))
    }

    @Test func gameBThroughANonGameWithinGrace() {
        let r = run([(0, .frontmostChanged(a)), (300, .frontmostChanged(nil)), (330, .frontmostChanged(b)), (900, .shutdown)])
        #expect(r.closed.count == 2)
        #expect(r.closed[0].end == at(300))
        #expect(r.closed[1].start == at(330) && r.closed[1].end == at(900))
    }

    @Test func shutdownClosesAtOnce() {
        let r = run([(0, .frontmostChanged(a)), (500, .shutdown)])
        #expect(r.closed.count == 1 && r.closed[0].end == at(500))
    }

    @Test func blipsUnderTenSecondsAreDropped() {
        let r = run([(0, .frontmostChanged(a)), (4, .frontmostChanged(nil)), (200, .other)])
        #expect(r.closed.isEmpty && r.machine.open == nil)
    }

    @Test func noGameNoSession() {
        let r = run([(0, .frontmostChanged(nil)), (100, .other), (200, .blocker(.asleep, on: true)), (300, .blocker(.asleep, on: false))])
        #expect(r.closed.isEmpty && r.machine.open == nil)
    }

    @Test func eachSessionGetsItsOwnID() {
        let r = run([(0, .frontmostChanged(a)), (100, .shutdown), (200, .frontmostChanged(a)), (300, .shutdown)])
        #expect(r.closed.map(\.id) == ["s1", "s2"])
    }
}
