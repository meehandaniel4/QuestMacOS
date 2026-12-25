import Foundation

/// Reads big-endian values and fails instead of crashing on short input.
struct Reader {
    private var d: Data
    init(_ d: Data) { self.d = d }
    var remaining: Int { d.count }
    mutating func int<T: FixedWidthInteger>() throws -> T {
        let n = MemoryLayout<T>.size
        guard d.count >= n else { throw ProtocolError("Short message") }
        defer { d = d.dropFirst(n) }
        return d.prefix(n).reduce(T(0)) { ($0 << 8) | T(truncatingIfNeeded: $1) }
    }
    mutating func byte() throws -> UInt8 {
        guard let b = d.first else { throw ProtocolError("Short message") }
        d = d.dropFirst()
        return b
    }
    mutating func float() throws -> Float {
        let f = Float(bitPattern: try int())
        guard f.isFinite else { throw ProtocolError("Bad number") }
        return f
    }
    var rest: Data { Data(d) }
}

/// What the headset shows for one video. The port is not here any more; it comes in `media`.
public struct StreamInfo: Codable, Equatable {
    public var stream, width, height, fps: Int
    public var name: String
    /// The first frame number of this video. Frame numbers keep rising across restarts.
    public var firstFrame: Int
    public var codec: String

    private enum CodingKeys: String, CodingKey { case stream, width, height, fps, name, firstFrame, codec }

    public init(stream: Int, width: Int, height: Int, fps: Int, name: String, firstFrame: Int = 1, codec: String = "hevc") {
        self.stream = stream; self.width = width; self.height = height; self.fps = fps; self.name = name; self.firstFrame = firstFrame; self.codec = codec
    }
    // removed in phase2-09
    public init(stream: Int, width: Int, height: Int, fps: Int, name: String, udpPort: Int) {
        self.init(stream: stream, width: width, height: height, fps: fps, name: name)
    }
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(stream: try c.decode(Int.self, forKey: .stream), width: try c.decode(Int.self, forKey: .width),
                  height: try c.decode(Int.self, forKey: .height), fps: try c.decode(Int.self, forKey: .fps),
                  name: try c.decode(String.self, forKey: .name),
                  firstFrame: try c.decodeIfPresent(Int.self, forKey: .firstFrame) ?? 1,
                  codec: try c.decodeIfPresent(String.self, forKey: .codec) ?? "hevc")
    }
}

/// One monitor the headset wants. Sizes and names are cleaned here, so nothing downstream sees bad ones.
public struct WantedMonitor: Codable, Equatable {
    public var id: Int
    public var name: String
    public var w, h, x, y: Int
    public var hidden: Bool

    private enum CodingKeys: String, CodingKey { case id, name, w, h, x, y, hidden }

    public init(id: Int, name: String = "Monitor", w: Int, h: Int, x: Int = 0, y: Int = 0, hidden: Bool = false) {
        self.id = id; self.name = String(name.prefix(40))
        self.w = Self.round8(w, 480...5120); self.h = Self.round8(h, 320...2880)
        self.x = x; self.y = y; self.hidden = hidden
    }
    /// Clamps to the limits, then rounds to a multiple of 8. Both limits are multiples of 8, so this stays inside them.
    private static func round8(_ v: Int, _ limits: ClosedRange<Int>) -> Int { (min(max(v, limits.lowerBound), limits.upperBound) + 4) / 8 * 8 }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(id: try c.decode(Int.self, forKey: .id),
                  name: try c.decodeIfPresent(String.self, forKey: .name) ?? "Monitor",
                  w: try c.decode(Int.self, forKey: .w), h: try c.decode(Int.self, forKey: .h),
                  x: try c.decodeIfPresent(Int.self, forKey: .x) ?? 0, y: try c.decodeIfPresent(Int.self, forKey: .y) ?? 0,
                  hidden: try c.decodeIfPresent(Bool.self, forKey: .hidden) ?? false)
    }
}

/// The whole wanted state from the headset (message 50). The headset always sends all of it.
public struct WantedMonitors: Codable, Equatable {
    public var rev, primary: Int
    public var main: Bool
    public var monitors: [WantedMonitor]

    private enum CodingKeys: String, CodingKey { case rev, primary, main, monitors }

    /// Drops ids outside 0...31 and repeats, keeping the first. Ids 0...31 are at most 32 entries.
    public init(rev: Int, primary: Int, main: Bool, monitors: [WantedMonitor]) {
        self.rev = rev; self.primary = primary; self.main = main
        var seen = Set<Int>()
        self.monitors = monitors.filter { (0...31).contains($0.id) && seen.insert($0.id).inserted }
    }
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.init(rev: try c.decodeIfPresent(Int.self, forKey: .rev) ?? 0,
                  primary: try c.decodeIfPresent(Int.self, forKey: .primary) ?? 0,
                  main: try c.decodeIfPresent(Bool.self, forKey: .main) ?? false,
                  monitors: try c.decodeIfPresent([WantedMonitor].self, forKey: .monitors) ?? [])
    }
}

/// One monitor as the Mac sees it (message 51).
public struct MonitorState: Codable, Equatable {
    public var id: Int
    public var state: String
    public var w, h: Int
    public var text: String
    public init(id: Int, state: String, w: Int, h: Int, text: String = "") {
        self.id = id; self.state = state; self.w = w; self.h = h; self.text = text
    }
}

/// The built-in screen, when "Main Screen" is on or could be.
public struct MainState: Codable, Equatable {
    public var available, on: Bool
    public var w, h: Int
    public var text: String
    public init(available: Bool, on: Bool, w: Int, h: Int, text: String = "") {
        self.available = available; self.on = on; self.w = w; self.h = h; self.text = text
    }
}

/// What the Mac has actually made (message 51).
public struct MonitorsReport: Codable, Equatable {
    public var rev, max: Int
    public var why: String
    public var monitors: [MonitorState]
    public var main: MainState
    public init(rev: Int, max: Int, why: String = "", monitors: [MonitorState], main: MainState) {
        self.rev = rev; self.max = max; self.why = why; self.monitors = monitors; self.main = main
    }
}

/// Mac state the headset shows (message 65).
public struct MacStatus: Codable, Equatable {
    public var battery: Double?
    public var charging, power, lidClosed: Bool
    public var thermal: Int
    public var canSee, canControl, locked: Bool

    private enum CodingKeys: String, CodingKey { case battery, charging, power, lidClosed, thermal, canSee, canControl, locked }

    public init(battery: Double?, charging: Bool, power: Bool, lidClosed: Bool, thermal: Int, canSee: Bool, canControl: Bool, locked: Bool) {
        self.battery = battery; self.charging = charging; self.power = power; self.lidClosed = lidClosed
        self.thermal = thermal; self.canSee = canSee; self.canControl = canControl; self.locked = locked
    }
    /// Battery is written as null, not left out, when the Mac has none; the headset reads null as "no battery".
    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(battery, forKey: .battery)
        try c.encode(charging, forKey: .charging); try c.encode(power, forKey: .power); try c.encode(lidClosed, forKey: .lidClosed)
        try c.encode(thermal, forKey: .thermal)
        try c.encode(canSee, forKey: .canSee); try c.encode(canControl, forKey: .canControl); try c.encode(locked, forKey: .locked)
    }
}

/// Messages the headset sends over TCP.
public enum Incoming: Equatable {
    public enum PointerKind: UInt8 { case move, down, up }
    case ping(UInt64)
    case pairConfirmed
    case pointer(stream: Int, kind: PointerKind, button: Int, u: Float, v: Float)
    case scroll(dx: Float, dy: Float)
    case key(code: UInt16, down: Bool, isRepeat: Bool)
    case mouseMove(dx: Float, dy: Float)
    case mouseButton(Int, down: Bool)
    case stats(Data)
    case monitors(WantedMonitors)
    /// Level per monitor id: 0 not visible, 1 far out of view, 2 in view, 3 looked at.
    case view([Int: Int])
    /// The headset is closing on purpose; the reason is "user", "replaced", "forgotten" or "paused".
    case bye(String)
    /// A named command with the whole JSON body. Unknown names are ignored by the caller.
    case command(String, Data)
    /// A type this version doesn't handle. Ignored, so newer headsets don't break older Macs.
    case other(UInt8, Data)

    public init(_ data: Data) throws {
        var r = Reader(data)
        let type = try r.byte()
        func button(_ b: UInt8) throws -> Int { guard b < 3 else { throw ProtocolError("Bad button") }; return Int(b) }
        switch type {
        case 1: self = .ping(try r.int())
        case 10: self = .pairConfirmed
        case 30:
            let s = try r.byte()
            guard let k = PointerKind(rawValue: try r.byte()) else { throw ProtocolError("Bad pointer message") }
            self = .pointer(stream: Int(s), kind: k, button: try button(r.byte()), u: min(1, max(0, try r.float())), v: min(1, max(0, try r.float())))
        case 31: self = .scroll(dx: try r.float(), dy: try r.float())
        case 32: let c: UInt16 = try r.int(); let s = try r.byte(); self = .key(code: c, down: s != 0, isRepeat: s == 2)
        case 33: self = .mouseMove(dx: try r.float(), dy: try r.float())
        case 34: self = .mouseButton(try button(r.byte()), down: try r.byte() != 0)
        case 40: self = .stats(r.rest)
        case 42: self = .bye((Incoming.object(r.rest)?["reason"] as? String) ?? "")
        case 50: self = .monitors(try JSONDecoder().decode(WantedMonitors.self, from: r.rest))
        case 52:
            // A count bigger than the data throws on the first missing pair.
            let count = Int(try r.byte())
            var levels: [Int: Int] = [:]
            for _ in 0..<count {
                let id = Int(try r.byte()), level = Int(try r.byte())
                if (0...31).contains(id) { levels[id] = min(level, 3) }
            }
            self = .view(levels)
        case 54:
            if let name = Incoming.object(r.rest)?["cmd"] as? String { self = .command(name, r.rest) } else { self = .other(type, r.rest) }
        default: self = .other(type, r.rest)
        }
    }

    private static func object(_ d: Data) -> [String: Any]? { try? JSONSerialization.jsonObject(with: d) as? [String: Any] }
}

/// Messages the Mac sends over TCP.
public enum Outgoing {
    public static func pong(_ echo: UInt64, clock: UInt64) -> Data { var d = Data([2]); d.appendBE(echo); d.appendBE(clock); return d }
    public static let pairConfirmed = Data([10])
    public static func streamStart(_ info: StreamInfo) -> Data { Data([20]) + encode(info) }
    public static func streamStop(_ stream: Int) -> Data { Data([21, UInt8(stream)]) }
    /// The UDP port and token for this connection. Sent once, before any video.
    public static func media(port: Int, token: String) -> Data { Data([22]) + encode(Media(udpPort: port, token: token)) }
    public static func monitors(_ report: MonitorsReport) -> Data { Data([51]) + encode(report) }
    /// The monitor under the Mac cursor, or nil (sent as 255). Sent when it changes.
    public static func active(_ monitor: Int?) -> Data { Data([53, UInt8(clamping: monitor ?? 255)]) }
    public static func status(_ s: MacStatus) -> Data { Data([65]) + encode(s) }
    /// Sent before closing on purpose, so the headset doesn't reconnect.
    public static func bye(reason: String, text: String) -> Data { Data([42]) + encode(["reason": reason, "text": text]) }
    public static func notice(_ text: String) -> Data { Data([41]) + encode(["text": text]) }
    /// A JSON message with a type this file has no helper for yet.
    public static func json(type: UInt8, _ body: Data) -> Data { Data([type]) + body }

    private struct Media: Codable { let udpPort: Int; let token: String }
    private static func encode<T: Encodable>(_ value: T) -> Data { try! JSONEncoder().encode(value) }
}

/// Requests the headset sends over UDP.
public enum VideoRequest: Equatable {
    case hello
    case resend(stream: Int, frame: UInt32, indexes: [Int])
    case keyframe(stream: Int)

    public init(_ data: Data) throws {
        var r = Reader(data)
        switch try r.byte() {
        case 3: self = .hello
        case 4:
            let s = try r.byte(); let f: UInt32 = try r.int()
            var i: [Int] = []
            while r.remaining >= 2 { let x: UInt16 = try r.int(); i.append(Int(x)) }
            self = .resend(stream: Int(s), frame: f, indexes: i)
        case 5: self = .keyframe(stream: Int(try r.byte()))
        default: throw ProtocolError("Unknown request")
        }
    }
}

/// Splits frames into packets and remembers recent ones for resending.
public struct Packetizer {
    public static let payload = 1150 // fits a 1280-byte MTU with all headers
    public let stream: Int
    public private(set) var frame: UInt32 = 0
    private var history: [UInt32: [Data]] = [:]
    private let keep: UInt32 = 40

    /// `frame` is the last number already used; the next frame gets `frame + 1`.
    public init(stream: Int, frame: UInt32 = 0) { self.stream = stream; self.frame = frame }

    public mutating func split(_ data: Data, key: Bool, isRepeat: Bool = false, shownUs: UInt64) -> [Data] {
        frame += 1
        let count = max(1, (data.count + Self.payload - 1) / Self.payload)
        guard count <= Int(UInt16.max) else { frame -= 1; return [] }
        let base = data.startIndex
        let packets = (0..<count).map { i -> Data in
            var p = Data(capacity: 19 + Self.payload)
            p.append(contentsOf: [1, UInt8(stream)])
            p.appendBE(frame); p.appendBE(UInt16(i)); p.appendBE(UInt16(count))
            p.append((key ? 1 : 0) | (isRepeat ? 2 : 0)); p.appendBE(shownUs)
            p.append(data[(base + i * Self.payload)..<min(data.endIndex, base + (i + 1) * Self.payload)])
            return p
        }
        history[frame] = packets
        if frame > keep { history[frame - keep] = nil }
        return packets
    }

    public func packets(frame: UInt32, indexes: [Int]) -> [Data] {
        guard let all = history[frame] else { return [] }
        return indexes.isEmpty ? all : indexes.filter(all.indices.contains).map { all[$0] }
    }

    /// Tells the headset about frames it may have missed entirely.
    public var latest: Data { var d = Data([2, UInt8(stream)]); d.appendBE(frame); return d }
}
