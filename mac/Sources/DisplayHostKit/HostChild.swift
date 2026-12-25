import CVirtualDisplay
import Foundation

/// Body of the child process: owns one virtual display until stdin closes.
public enum HostChild {
    public static let argument = "--display-host"

    /// Arguments after `--display-host`: name serial maxW maxH
    public static func run(_ args: [String]) -> Never {
        setvbuf(stdout, nil, _IOLBF, 0)
        func fail(_ why: String) -> Never { print(HostReply.failed(why).line); exit(1) }
        guard args.count == 4, let serial = UInt32(args[1]),
              let maxW = UInt32(args[2]), let maxH = UInt32(args[3]) else { fail("bad arguments") }
        // ~110 dpi keeps macOS's default UI scale sensible.
        let mm = 25.4 / 110
        let display: QMVirtualDisplay
        do {
            display = try QMVirtualDisplay(name: args[0], serial: serial, maxWidth: maxW, maxHeight: maxH,
                                           millimetersW: Double(maxW) * mm, millimetersH: Double(maxH) * mm)
        } catch { fail(error.localizedDescription) }
        print(HostReply.ready(displayID: display.displayID).line)

        Thread.detachNewThread {
            while let line = readLine() {
                switch HostCommand(line: line) {
                case let .apply(w, h, r, hi):
                    let ok = DispatchQueue.main.sync { display.applyWidth(w, height: h, refresh: r, hiDPI: hi) }
                    print(HostReply.applied(ok).line)
                case .quit: exit(0)
                case nil: print(HostReply.failed("bad command").line)
                }
            }
            exit(0)
        }
        RunLoop.main.add(Port(), forMode: .default)
        while true { RunLoop.main.run(mode: .default, before: .distantFuture) }
    }
}
