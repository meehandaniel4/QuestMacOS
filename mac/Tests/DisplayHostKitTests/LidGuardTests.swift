import Foundation
import XCTest
@testable import DisplayHostKit

/// Tests the parent's handling of the hold child with stand-in helpers. None of them
/// touches the lid; the real call needs hardware.
final class LidGuardTests: XCTestCase {
    /// A shell script that stands in for the hold child.
    private func helper(_ body: String) throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("lid-helper-\(UUID().uuidString).sh")
        try "#!/bin/sh\n\(body)\n".write(to: url, atomically: true, encoding: .utf8)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: url.path)
        addTeardownBlock { try? FileManager.default.removeItem(at: url) }
        return url
    }

    func testMissingHelperRefuses() {
        let lid = LidGuard()
        XCTAssertFalse(lid.hold(executable: URL(fileURLWithPath: "/nonexistent/questmac-lid-helper")))
        XCTAssertFalse(lid.isHolding)
    }

    func testHelperThatFailsRefuses() throws {
        let lid = LidGuard()
        XCTAssertFalse(lid.hold(executable: try helper("echo \(LidGuard.failedLine)")))
        XCTAssertFalse(lid.isHolding)
    }

    func testHelperThatExitsSilentlyRefuses() throws {
        let lid = LidGuard()
        XCTAssertFalse(lid.hold(executable: try helper("exit 0")))
        XCTAssertFalse(lid.isHolding)
    }

    func testSilentHelperIsKilledAfterTheWait() throws {
        let lid = LidGuard()
        // exec so the timeout kills the sleep itself, not a shell that would keep it alive.
        XCTAssertFalse(lid.hold(executable: try helper("exec sleep 30")))
        XCTAssertFalse(lid.isHolding)
    }

    func testHoldAndReleaseWithAHelperThatConfirms() throws {
        let lid = LidGuard()
        addTeardownBlock { lid.release() }
        // Confirms, then waits for stdin to close, as the real child does.
        let helperURL = try helper("echo \(LidGuard.heldLine)\ncat > /dev/null")
        XCTAssertTrue(lid.hold(executable: helperURL))
        XCTAssertTrue(lid.isHolding)
        XCTAssertTrue(lid.hold(executable: helperURL), "a second hold reuses the running helper")
        lid.release()
        XCTAssertFalse(lid.isHolding)
    }

    func testReleaseWithoutHoldDoesNothing() {
        LidGuard().release()
    }
}
