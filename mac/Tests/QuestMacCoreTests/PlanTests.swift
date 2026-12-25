import XCTest
@testable import QuestMacCore

final class PlanTests: XCTestCase {
    private func ask(_ id: Int, _ w: Int = 1920, _ h: Int = 1080, retina: Bool = false, level: Int = 3) -> StreamPlan.Ask {
        StreamPlan.Ask(id: id, width: w, height: h, retina: retina, level: level)
    }

    func testOneRetinaMonitorGets2560x1440At60() {
        let p = StreamPlan.plan([ask(1, retina: true)])
        XCTAssertEqual(p.map(\.width), [2560])
        XCTAssertEqual(p.map(\.height), [1440])
        XCTAssertEqual(p.map(\.fps), [60])
        XCTAssertTrue((29_000_000...31_000_000).contains(p[0].bitrate), "about 30 Mbps")
    }

    func testOneNonRetinaWideMonitorStaysAt1x() {
        let s = StreamPlan.size(width: 2560, height: 1080, retina: false, count: 1)
        XCTAssertEqual(s.width, 2560)
        XCTAssertEqual(s.height, 1080)
    }

    func testSizesAreMultiplesOf8() {
        for (w, h) in [(1728, 1117), (2560, 1600), (3440, 1440), (1366, 769), (5120, 2880)] {
            for retina in [true, false] {
                for count in [1, 3, 6] {
                    let s = StreamPlan.size(width: w, height: h, retina: retina, count: count)
                    XCTAssertEqual(s.width % 8, 0)
                    XCTAssertEqual(s.height % 8, 0)
                }
            }
        }
    }

    func testLevelZeroHasNoStream() {
        let p = StreamPlan.plan([ask(1, level: 0), ask(2)])
        XCTAssertEqual(p.map(\.id), [2])
    }

    func testLevelsChangeRatesNotSizes() {
        let looked = StreamPlan.plan([ask(1, level: 3), ask(2, level: 3)])
        let far = StreamPlan.plan([ask(1, level: 1), ask(2, level: 3)])
        XCTAssertEqual(looked.map(\.width), far.map(\.width))
        XCTAssertEqual(looked.map(\.height), far.map(\.height))
        XCTAssertEqual(looked.map(\.fps), [60, 60])
        XCTAssertEqual(far.map(\.fps), [10, 60])
    }

    func testTotalBitrateIsCapped() {
        let p = StreamPlan.plan((1...6).map { ask($0, 2560, 1440, retina: true) })
        XCTAssertEqual(p.count, 6)
        XCTAssertLessThanOrEqual(p.reduce(0) { $0 + $1.bitrate }, 60_000_000)
        XCTAssertTrue(p.allSatisfy { $0.bitrate >= 2_000_000 })
    }

    func testRetinaOnlyWhereAffordable() {
        XCTAssertTrue(DisplayPlan.retina(width: 1920, height: 1080))
        XCTAssertFalse(DisplayPlan.retina(width: 2560, height: 1080))
        XCTAssertFalse(DisplayPlan.retina(width: 5120, height: 2880))
    }

    private func want(_ monitors: [WantedMonitor], main: Bool = false) -> WantedMonitors {
        WantedMonitors(rev: 1, primary: 1, main: main, monitors: monitors)
    }
    private func m(_ id: Int, _ w: Int = 1920, _ h: Int = 1080, name: String = "Monitor") -> WantedMonitor {
        WantedMonitor(id: id, name: name, w: w, h: h)
    }
    private func have(_ id: Int, _ w: Int = 1920, _ h: Int = 1080) -> HaveMonitor {
        HaveMonitor(id: id, width: w, height: h, name: "Monitor")
    }

    func testReconcileAdds() {
        let r = Reconcile(have: [], want: want([m(1), m(2)]), max: 6)
        XCTAssertEqual(r.create, [m(1), m(2)])
        XCTAssertEqual(r.remove, [])
        XCTAssertEqual(r.resize, [])
        XCTAssertEqual(r.refused, [])
    }

    func testReconcileRemoves() {
        let r = Reconcile(have: [have(1), have(2)], want: want([m(1)]), max: 6)
        XCTAssertEqual(r.remove, [2])
        XCTAssertEqual(r.create, [])
        XCTAssertEqual(r.resize, [])
    }

    func testReconcileResizesWhenSizeChanges() {
        let r = Reconcile(have: [have(1)], want: want([m(1, 2560, 1440)]), max: 6)
        XCTAssertEqual(r.resize, [m(1, 2560, 1440)])
        XCTAssertEqual(r.create, [])
        XCTAssertEqual(r.remove, [])
    }

    func testNameChangeAloneDoesNothing() {
        let r = Reconcile(have: [have(1)], want: want([m(1, name: "Other")]), max: 6)
        XCTAssertEqual(r, Reconcile(have: [], want: want([]), max: 6))
    }

    func testSwapAtTheCap() {
        let r = Reconcile(have: [have(1), have(2)], want: want([m(3), m(4)]), max: 2)
        XCTAssertEqual(r.remove, [1, 2])
        XCTAssertEqual(r.create, [m(3), m(4)])
        XCTAssertEqual(r.refused, [])
    }

    func testRefusesBeyondTheCapAndKeepsExisting() {
        let r = Reconcile(have: [have(1)], want: want([m(1), m(2), m(3)]), max: 2)
        XCTAssertEqual(r.create, [m(2)])
        XCTAssertEqual(r.refused, [m(3)])
        XCTAssertEqual(r.remove, [])
        XCTAssertEqual(r.resize, [])
    }

    func testMainScreenTakesASlotAndIsNeverListed() {
        let r = Reconcile(have: [], want: want([m(0, 1470, 956), m(1), m(2)], main: true), max: 2)
        XCTAssertEqual(r.create, [m(1)])
        XCTAssertEqual(r.refused, [m(2)])
        XCTAssertEqual(r.remove, [])
    }

    func testTurningMainOnAtTheCapClosesNothing() {
        let r = Reconcile(have: [have(1), have(2)], want: want([m(1), m(2), m(3)], main: true), max: 2)
        XCTAssertEqual(r.remove, [])
        XCTAssertEqual(r.create, [])
        XCTAssertEqual(r.refused, [m(3)])
    }

    func testNoWorkWhenEqual() {
        let r = Reconcile(have: [have(1), have(2, 2560, 1440)], want: want([m(1), m(2, 2560, 1440)]), max: 6)
        XCTAssertEqual(r, Reconcile(have: [], want: want([]), max: 6))
    }

    func testLimitReason() {
        XCTAssertEqual(limitReason(max: 1, cause: nil), "This Mac can show 1 monitor at once.")
        XCTAssertEqual(limitReason(max: 6, cause: nil), "This Mac can show 6 monitors at once.")
        XCTAssertEqual(limitReason(max: 6, cause: ""), "This Mac can show 6 monitors at once.")
        XCTAssertEqual(limitReason(max: 6, cause: "The lid is closed."), "The lid is closed.")
    }
}
