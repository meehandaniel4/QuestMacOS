import Foundation
import IOKit

/// Keeps the Mac awake with the lid closed.
///
/// Undocumented: the lid switch is controlled by a private power management call. It may stop
/// working in any macOS update. Everything still works without it on power with an external
/// display attached, which macOS allows by itself. All of the private call stays in this file.
///
/// The hold lives in a child process, like a virtual display does. The child undoes it when
/// its stdin closes (the app is gone) or when it is asked to stop, so a crash of the app can't
/// leave the Mac unable to sleep in a bag. `clear()` is the backstop when both processes die.
public final class LidGuard {
    public static let argument = "--lid-hold"
    /// One line from the child: whether the hold took.
    static let heldLine = "held"
    static let failedLine = "failed"

    /// `kPMSetClamshellSleepState` in Apple's published power management header (xnu, IOKit/pwr_mgt/IOPM.h).
    private static let setClamshellSleep: UInt32 = 12
    /// macOS's power service can drop the setting, so the child re-sends it this often.
    private static let renewEvery = DispatchTimeInterval.seconds(30)

    // Child side. Only touched on the child's serial queue, or before it starts.
    private static var childConnection: io_connect_t = 0
    private static var childTimers: [DispatchSourceTimer] = []
    private static var childSignals: [DispatchSourceSignal] = []

    // Parent side. Guarded by `lock`.
    private let lock = NSLock()
    private var child: Process?
    private var input: FileHandle?

    public init() {}
    deinit { release() }

    /// Nil on a Mac without a lid.
    public static func isClosed() -> Bool? {
        let service = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
        guard service != 0 else { return nil }
        defer { IOObjectRelease(service) }
        return IORegistryEntryCreateCFProperty(service, "AppleClamshellState" as CFString, kCFAllocatorDefault, 0)?
            .takeRetainedValue() as? Bool
    }

    /// Starts the hold child and waits up to 5 s for it to confirm. Returns false when macOS refuses
    /// or the child doesn't answer; then no child is left running. Blocks: never call it on the main thread.
    public func hold(executable: URL = Bundle.main.executableURL!) -> Bool {
        lock.lock(); defer { lock.unlock() }
        reap()
        if child?.isRunning == true { return true }
        // A child that has gone away must not take the app down with a broken pipe.
        signal(SIGPIPE, SIG_IGN)
        let p = Process(), toChild = Pipe(), fromChild = Pipe()
        p.executableURL = executable
        p.arguments = [Self.argument]
        p.standardInput = toChild
        p.standardOutput = fromChild
        do { try p.run() } catch { return false }
        let reply = LineReader(fromChild.fileHandleForReading).next(timeout: 5)
        if reply == Self.heldLine {
            child = p
            input = toChild.fileHandleForWriting
            return true
        }
        // Refused or silent. Stop the child, then undo anything it may have applied.
        try? toChild.fileHandleForWriting.close()
        if p.isRunning { kill(p.processIdentifier, SIGKILL) }
        p.waitUntilExit()
        Self.clear()
        return false
    }

    /// Ends the hold. Closing the child's stdin makes it undo the hold and exit. If it doesn't exit
    /// within 2 s it is killed, and the hold is undone directly. Blocks: never call it on the main thread.
    public func release() {
        lock.lock(); defer { lock.unlock() }
        guard let p = child else { return }
        try? input?.close()
        child = nil
        input = nil
        if waitUntil(2, { !p.isRunning }) {
            if !Self.exitedCleanly(p) { Self.clear() }
        } else {
            kill(p.processIdentifier, SIGKILL)
            p.waitUntilExit()
            Self.clear()
        }
    }

    /// Whether a hold child is running.
    var isHolding: Bool {
        lock.lock(); defer { lock.unlock() }
        return child?.isRunning == true
    }

    /// Undoes a hold left behind by a crash of both processes. Call at launch, before any hold.
    public static func clear() {
        guard let c = open() else { return }
        _ = call(c, 0)
        IOServiceClose(c)
    }

    /// Forgets a child that died on its own, undoing its hold if it didn't do so itself.
    /// Caller holds `lock`.
    private func reap() {
        guard let p = child, !p.isRunning else { return }
        child = nil
        input = nil
        if !Self.exitedCleanly(p) { Self.clear() }
    }

    private static func exitedCleanly(_ p: Process) -> Bool {
        p.terminationReason == .exit && p.terminationStatus == 0
    }

    /// The hold child's whole life: take the hold, say so on stdout, renew it, and undo it when stdin
    /// closes or a stop signal arrives. Everything after the first reply runs on one serial queue.
    public static func run(_ args: [String]) -> Never {
        setvbuf(stdout, nil, _IOLBF, 0)
        // The app may already be gone when we reply, so a failed write must not kill us.
        signal(SIGPIPE, SIG_IGN)
        guard let c = Self.open() else { print(failedLine); exit(1) }
        guard Self.call(c, 1) else { IOServiceClose(c); print(failedLine); exit(1) }
        Self.childConnection = c
        print(heldLine)

        let queue = DispatchQueue(label: "dev.questmac.lid-hold")
        let renew = DispatchSource.makeTimerSource(queue: queue)
        renew.schedule(deadline: .now() + Self.renewEvery, repeating: Self.renewEvery)
        renew.setEventHandler { _ = Self.call(Self.childConnection, 1) }
        renew.resume()
        Self.childTimers = [renew]

        // Stop signals undo the hold too. Ignored first so the default action doesn't end us unprepared.
        for sig in [SIGTERM, SIGINT, SIGHUP] {
            signal(sig, SIG_IGN)
            let source = DispatchSource.makeSignalSource(signal: sig, queue: queue)
            source.setEventHandler { Self.finishChild() }
            source.resume()
            Self.childSignals.append(source)
        }

        // The app closes our stdin when it quits or crashes.
        Thread.detachNewThread {
            while readLine() != nil {}
            queue.async { Self.finishChild() }
        }
        dispatchMain()
    }

    /// Runs only on the child's queue.
    private static func finishChild() -> Never {
        if childConnection != 0 {
            _ = call(childConnection, 0)
            IOServiceClose(childConnection)
            childConnection = 0
        }
        exit(0)
    }

    private static func open() -> io_connect_t? {
        let service = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
        guard service != 0 else { return nil }
        defer { IOObjectRelease(service) }
        var c: io_connect_t = 0
        guard IOServiceOpen(service, mach_task_self_, 0, &c) == KERN_SUCCESS else { return nil }
        return c
    }

    private static func call(_ c: io_connect_t, _ on: UInt64) -> Bool {
        var value = on
        return IOConnectCallScalarMethod(c, setClamshellSleep, &value, 1, nil, nil) == KERN_SUCCESS
    }
}
