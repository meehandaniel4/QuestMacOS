import CoreGraphics
import Foundation

/// Places displays and mirrors one onto another. Every change runs in a fresh process,
/// because a process's view of displays goes stale (the same reason ModeTool does this).
public enum Arrangement {
    public static let argument = "--display-arrange"

    public struct Place: Equatable {
        public var id: UInt32
        public var x, y: Int32
        public init(id: UInt32, x: Int32, y: Int32) { self.id = id; self.x = x; self.y = y }
    }

    enum Request: Equatable {
        case place([Place])
        /// `id` shows what `master` shows. Master 0 stops mirroring.
        case mirror(UInt32, UInt32)
        /// Prints the active displays, so the caller reads positions the change left behind.
        case read
    }

    /// Arguments after `--display-arrange`: `place id x y [id x y ...]`, `mirror id master`, or `read`.
    /// Exit codes: 0 done, 2 bad arguments, 4 macOS refused.
    public static func run(_ args: [String]) -> Never {
        guard let request = parse(args) else { exit(2) }
        switch request {
        case let .place(list):
            exit(applyPlace(list) ? 0 : 4)
        case let .mirror(id, master):
            let done = configure { CGConfigureDisplayMirrorOfDisplay($0, id, master) }
            exit(done ? 0 : 4)
        case .read:
            for id in activeDisplays() {
                let b = CGDisplayBounds(id)
                print("\(id) \(Int(b.minX)) \(Int(b.minY)) \(Int(b.width)) \(Int(b.height))")
            }
            exit(0)
        }
    }

    static func parse(_ args: [String]) -> Request? {
        guard let verb = args.first else { return nil }
        switch verb {
        case "place":
            let n = Array(args.dropFirst())
            guard n.count >= 3, n.count % 3 == 0 else { return nil }
            var list: [Place] = []
            for i in stride(from: 0, to: n.count, by: 3) {
                guard let id = UInt32(n[i]), id != 0, let x = Int32(n[i + 1]), let y = Int32(n[i + 2]),
                      !list.contains(where: { $0.id == id }) else { return nil }
                list.append(Place(id: id, x: x, y: y))
            }
            return .place(list)
        case "mirror":
            guard args.count == 3, let id = UInt32(args[1]), id != 0, let master = UInt32(args[2]), master != id else { return nil }
            return .mirror(id, master)
        case "read":
            return args.count == 1 ? .read : nil
        default:
            return nil
        }
    }

    /// Places the listed displays that are active, then moves the active ones nobody listed
    /// to the right, in the same change. The display at 0,0 becomes the main one with the menu bar.
    static func applyPlace(_ list: [Place]) -> Bool {
        let active = activeDisplays()
        let shown = list.filter { active.contains($0.id) }
        let listed = Set(list.map(\.id))
        let rest = active.filter { !listed.contains($0) }
        let placed = shown.map { p in
            CGRect(origin: CGPoint(x: CGFloat(p.x), y: CGFloat(p.y)), size: CGDisplayBounds(p.id).size)
        }
        let spots = spill(placed: placed, unlisted: rest.map { CGDisplayBounds($0).size })
        return configure { config in
            for p in shown {
                guard CGConfigureDisplayOrigin(config, p.id, p.x, p.y) == .success else { return .failure }
            }
            for (id, spot) in zip(rest, spots) {
                guard CGConfigureDisplayOrigin(config, id, Int32(spot.x), Int32(spot.y)) == .success else { return .failure }
            }
            return .success
        }
    }

    /// Where the displays nobody listed go: left to right after the rightmost placed one, tops
    /// aligned, so nothing overlaps. Empty when nothing was placed, so the rest stay where they are.
    static func spill(placed: [CGRect], unlisted: [CGSize]) -> [CGPoint] {
        guard let right = placed.map(\.maxX).max(), let top = placed.map(\.minY).min() else { return [] }
        var x = right
        var spots: [CGPoint] = []
        for size in unlisted {
            spots.append(CGPoint(x: x, y: top))
            x += size.width
        }
        return spots
    }

    /// One change to the display setup, kept for the session. The child exits right after, so the
    /// change outlives it and nothing here undoes it. Mirroring is undone by the caller; a placement
    /// is not undone by a crash.
    private static func configure(_ change: (CGDisplayConfigRef) -> CGError) -> Bool {
        var pending: CGDisplayConfigRef?
        guard CGBeginDisplayConfiguration(&pending) == .success, let transaction = pending else { return false }
        guard change(transaction) == .success else { CGCancelDisplayConfiguration(transaction); return false }
        return CGCompleteDisplayConfiguration(transaction, .forSession) == .success
    }

    /// Places displays in a child process. Blocks, so never call it on the main thread.
    @discardableResult
    public static func place(_ p: [Place], executable: URL = Bundle.main.executableURL!) -> Bool {
        launch(["place"] + p.flatMap { [String($0.id), String($0.x), String($0.y)] }, executable).status == 0
    }

    /// Mirrors `id` onto `master`, or stops mirroring `id` when `master` is nil.
    @discardableResult
    public static func mirror(_ id: UInt32, onto master: UInt32?, executable: URL = Bundle.main.executableURL!) -> Bool {
        launch(["mirror", "\(id)", "\(master ?? 0)"], executable).status == 0
    }

    /// The built-in screen, including while it is mirrored (a mirrored screen is not active).
    /// Nil on a Mac without one.
    public static func builtin() -> UInt32? {
        var ids = [CGDirectDisplayID](repeating: 0, count: 32), n: UInt32 = 0
        guard CGGetOnlineDisplayList(32, &ids, &n) == .success else { return nil }
        return ids.prefix(Int(n)).first(where: { CGDisplayIsBuiltin($0) != 0 })
    }

    /// Frames of the active displays, read by a fresh process so they are current. Nil if it failed.
    public static func bounds(executable: URL = Bundle.main.executableURL!) -> [CGDirectDisplayID: CGRect]? {
        let result = launch(["read"], executable)
        guard result.status == 0 else { return nil }
        var frames: [CGDirectDisplayID: CGRect] = [:]
        for line in result.output.split(separator: "\n") {
            let f = line.split(separator: " ").compactMap { Int($0) }
            guard f.count == 5, f[0] > 0 else { continue }
            frames[UInt32(f[0])] = CGRect(x: CGFloat(f[1]), y: CGFloat(f[2]), width: CGFloat(f[3]), height: CGFloat(f[4]))
        }
        return frames
    }

    private static func launch(_ args: [String], _ executable: URL) -> (status: Int32, output: String) {
        let p = Process(), pipe = Pipe()
        p.executableURL = executable
        p.arguments = [argument] + args
        p.standardOutput = pipe
        do { try p.run() } catch { return (-1, "") }
        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        p.waitUntilExit()
        return (p.terminationStatus, String(decoding: data, as: UTF8.self))
    }
}
