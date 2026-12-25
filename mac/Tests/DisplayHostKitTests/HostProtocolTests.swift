import XCTest
@testable import DisplayHostKit

final class HostProtocolTests: XCTestCase {
    func testRoundTrips() {
        for c in [HostCommand.quit, .apply(width: 5120, height: 2880, refresh: 60, hiDPI: true)] {
            XCTAssertEqual(HostCommand(line: c.line), c)
        }
        for r in [HostReply.ready(displayID: 7), .applied(false), .failed("no more displays")] {
            XCTAssertEqual(HostReply(line: r.line), r)
        }
    }

    func testRejectsMalformedInput() {
        for bad in ["", "apply", "apply 0 100 60 1", "apply 100 100 60 2", "apply -1 5 60 0", "quit now"] {
            XCTAssertNil(HostCommand(line: bad), bad)
        }
        XCTAssertNil(HostReply(line: "ready x"))
    }

    func testModeStateRoundTrips() {
        let retina = ModeInfo(width: 1280, height: 720, pixelWidth: 2560, pixelHeight: 1440, refresh: 60)
        var s = ModeState()
        XCTAssertEqual(ModeState(text: s.text), s)
        s.current = retina
        s.isActive = true
        s.mirrors = 7
        s.available = [retina, ModeInfo(width: 2560, height: 1440, pixelWidth: 2560, pixelHeight: 1440, refresh: 60)]
        XCTAssertEqual(ModeState(text: s.text), s)
        XCTAssertTrue(retina.isRetina)
    }
}
