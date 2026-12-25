import CoreGraphics
import XCTest
@testable import DisplayHostKit

final class ArrangementTests: XCTestCase {
    func testParsesPlace() {
        XCTAssertEqual(
            Arrangement.parse(["place", "1", "0", "0", "2", "-1920", "0"]),
            .place([Arrangement.Place(id: 1, x: 0, y: 0), Arrangement.Place(id: 2, x: -1920, y: 0)]))
    }

    func testParsesMirrorAndStopMirroring() {
        XCTAssertEqual(Arrangement.parse(["mirror", "1", "2"]), .mirror(1, 2))
        XCTAssertEqual(Arrangement.parse(["mirror", "1", "0"]), .mirror(1, 0))
    }

    func testParsesRead() {
        XCTAssertEqual(Arrangement.parse(["read"]), .read)
    }

    func testRejectsBadArguments() {
        let cases: [[String]] = [
            [],
            ["zap"],
            ["place"],
            ["place", "1", "0"],                      // odd count
            ["place", "1", "0", "0", "1"],            // odd count
            ["place", "0", "0", "0"],                 // zero id
            ["place", "1", "0", "0", "1", "5", "5"],  // duplicate id
            ["place", "x", "0", "0"],
            ["place", "1", "a", "0"],
            ["mirror"],
            ["mirror", "1"],
            ["mirror", "0", "1"],                     // zero id
            ["mirror", "1", "1"],                     // mirrors itself
            ["mirror", "1", "2", "3"],
            ["mirror", "-1", "2"],
            ["read", "now"],
        ]
        for bad in cases {
            XCTAssertNil(Arrangement.parse(bad), bad.joined(separator: " "))
        }
    }

    func testUnlistedDisplaysGoRightOfTheListedOnesTopAligned() {
        let placed = [CGRect(x: 0, y: 0, width: 1920, height: 1080), CGRect(x: -1440, y: 120, width: 1440, height: 900)]
        let spots = Arrangement.spill(placed: placed, unlisted: [CGSize(width: 2560, height: 1440), CGSize(width: 1280, height: 800)])
        XCTAssertEqual(spots, [CGPoint(x: 1920, y: 0), CGPoint(x: 4480, y: 0)])
    }

    func testUnlistedTopFollowsTheHighestPlacedDisplay() {
        let spots = Arrangement.spill(placed: [CGRect(x: 0, y: 100, width: 1000, height: 500)], unlisted: [CGSize(width: 800, height: 600)])
        XCTAssertEqual(spots, [CGPoint(x: 1000, y: 100)])
    }

    func testNothingMovesWhenNothingWasPlaced() {
        XCTAssertEqual(Arrangement.spill(placed: [], unlisted: [CGSize(width: 800, height: 600)]), [])
    }

    func testNothingMovesWhenEveryDisplayWasListed() {
        XCTAssertEqual(Arrangement.spill(placed: [CGRect(x: 0, y: 0, width: 800, height: 600)], unlisted: []), [])
    }
}
