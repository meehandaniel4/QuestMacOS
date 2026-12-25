import Foundation

/// Packets waiting to be sent, shared fairly between monitors: a big picture of one never
/// holds up a small one of another. Pure, so the order can be tested.
public struct FairQueue {
    private struct Lane {
        /// Resent packets. The headset is waiting for these, so they go first.
        var repairs: [Data] = []
        var frames: [[Data]] = []
        /// How many packets of the first frame are already gone.
        var sent = 0
        var isEmpty: Bool { repairs.isEmpty && frames.isEmpty }
        /// Frames that have not begun to leave.
        var untouched: Int { frames.count - (sent > 0 ? 1 : 0) }
    }

    private let batch, maxFrames: Int
    private var lanes: [Int: Lane] = [:]
    /// Whose turn it is; the front one is next.
    private var turns: [Int] = []

    public init(batch: Int = 16, maxFrames: Int = 3) { self.batch = batch; self.maxFrames = maxFrames }

    public var isEmpty: Bool { turns.isEmpty }

    /// Adds one frame. Returns false when the monitor had fallen too far behind: its waiting frames are
    /// gone and it needs a keyframe. A keyframe takes their place by itself, so it always returns true.
    public mutating func add(_ packets: [Data], key: Bool, stream: Int) -> Bool {
        guard !packets.isEmpty else { return true }
        var lane = lanes[stream] ?? Lane()
        let full = lane.untouched >= maxFrames
        if full { lane.frames = []; lane.sent = 0 }
        if !full || key { lane.frames.append(packets) }
        store(lane, stream)
        return !full || key
    }

    /// Adds packets the headset asked for again.
    public mutating func addFirst(_ packets: [Data], stream: Int) {
        guard !packets.isEmpty else { return }
        var lane = lanes[stream] ?? Lane()
        lane.repairs += packets
        store(lane, stream)
    }

    public mutating func clear(_ stream: Int) { store(Lane(), stream) }

    /// The next packets to send, all from one monitor; the monitor then goes to the back of the line.
    public mutating func next() -> [Data] {
        guard let stream = turns.first, var lane = lanes[stream] else { return [] }
        turns.removeFirst()
        lanes[stream] = nil
        var out = Array(lane.repairs.prefix(batch))
        lane.repairs.removeFirst(out.count)
        while out.count < batch, let frame = lane.frames.first {
            let part = frame[lane.sent..<min(frame.count, lane.sent + batch - out.count)]
            out += part
            lane.sent += part.count
            if lane.sent == frame.count { lane.frames.removeFirst(); lane.sent = 0 }
        }
        store(lane, stream)
        return out
    }

    private mutating func store(_ lane: Lane, _ stream: Int) {
        if lane.isEmpty {
            lanes[stream] = nil
            turns.removeAll { $0 == stream }
        } else {
            if lanes[stream] == nil { turns.append(stream) }
            lanes[stream] = lane
        }
    }
}
