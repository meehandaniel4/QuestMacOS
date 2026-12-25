import Foundation
import XCTest
@testable import QuestMacCore

final class FairQueueTests: XCTestCase {
    /// Packets that say which monitor, frame and position they are.
    private func frame(_ stream: UInt8, _ number: UInt8, _ count: Int) -> [Data] { (0..<count).map { Data([stream, number, UInt8($0)]) } }

    private func drain(_ q: inout FairQueue) -> [Data] {
        var out: [Data] = []
        while !q.isEmpty { out += q.next() }
        return out
    }

    func testSmallFrameDoesNotWaitForABigOne() {
        var q = FairQueue()
        let big = frame(1, 1, 40), small = frame(2, 1, 3)
        XCTAssertTrue(q.add(big, key: true, stream: 1))
        XCTAssertTrue(q.add(small, key: false, stream: 2))
        XCTAssertEqual(q.next(), Array(big[0..<16]))
        XCTAssertEqual(q.next(), small)
        XCTAssertEqual(drain(&q), Array(big[16...]))
        XCTAssertEqual(q.next(), [])
    }

    func testRepairsGoFirstInTheirStream() {
        var q = FairQueue()
        let f = frame(1, 5, 20), again = frame(1, 4, 2)
        XCTAssertTrue(q.add(f, key: false, stream: 1))
        XCTAssertEqual(q.next(), Array(f[0..<16]))
        q.addFirst(again, stream: 1)
        XCTAssertEqual(q.next(), again + f[16...])
        XCTAssertTrue(q.isEmpty)
    }

    func testOverfullStreamStartsOverAndLeavesOthersAlone() {
        var q = FairQueue()
        let other = frame(2, 1, 2)
        for n in 1...3 { XCTAssertTrue(q.add(frame(1, UInt8(n), 5), key: false, stream: 1)) }
        XCTAssertTrue(q.add(other, key: false, stream: 2))
        XCTAssertFalse(q.add(frame(1, 4, 5), key: false, stream: 1))
        XCTAssertEqual(drain(&q), other)
    }

    func testKeyframeReplacesAnOverfullStream() {
        var q = FairQueue()
        for n in 1...3 { XCTAssertTrue(q.add(frame(1, UInt8(n), 5), key: false, stream: 1)) }
        let key = frame(1, 4, 5)
        XCTAssertTrue(q.add(key, key: true, stream: 1))
        XCTAssertEqual(drain(&q), key)
    }

    func testAFrameOnItsWayDoesNotCount() {
        var q = FairQueue()
        XCTAssertTrue(q.add(frame(1, 1, 20), key: false, stream: 1))
        _ = q.next()
        for n in 2...4 { XCTAssertTrue(q.add(frame(1, UInt8(n), 1), key: false, stream: 1)) }
        XCTAssertFalse(q.add(frame(1, 5, 1), key: false, stream: 1))
    }

    func testClear() {
        var q = FairQueue()
        XCTAssertTrue(q.add(frame(1, 1, 3), key: false, stream: 1))
        q.clear(1)
        XCTAssertTrue(q.isEmpty)
        q.clear(7)
        XCTAssertEqual(q.next(), [])
    }

    func testOneBatchCanSpanSmallFrames() {
        var q = FairQueue()
        let a = frame(1, 1, 3), b = frame(1, 2, 4)
        XCTAssertTrue(q.add(a, key: false, stream: 1))
        XCTAssertTrue(q.add(b, key: false, stream: 1))
        XCTAssertEqual(q.next(), a + b)
    }
}
