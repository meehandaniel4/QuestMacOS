/// A virtual monitor that exists now, as the Mac knows it.
public struct HaveMonitor: Equatable {
    public var id, width, height: Int
    public var name: String
    public init(id: Int, width: Int, height: Int, name: String) {
        self.id = id; self.width = width; self.height = height; self.name = name
    }
}

/// The changes that bring the existing monitors to the wanted ones. Pure, so it can be tested without displays.
public struct Reconcile: Equatable {
    public var remove: [Int]
    public var resize: [WantedMonitor]
    public var create: [WantedMonitor]
    public var refused: [WantedMonitor]

    /// Removes first so there is room, then resizes, then creates in the wanted order.
    /// Only new monitors are refused. One that exists and is still wanted always stays, even over
    /// `max`, because closing it would scatter the windows on it.
    public init(have: [HaveMonitor], want: WantedMonitors, max: Int) {
        // Id 0 is the MacBook's own screen. It is never listed here, but it takes one of the `max` slots when on.
        let room = Swift.max(0, max - (want.main ? 1 : 0))
        var haveByID: [Int: HaveMonitor] = [:]
        for h in have where h.id != 0 && haveByID[h.id] == nil { haveByID[h.id] = h }
        let wanted = want.monitors.filter { $0.id != 0 }
        let kept = wanted.filter { haveByID[$0.id] != nil }
        let keptIDs = Set(kept.map(\.id))
        let fresh = wanted.filter { haveByID[$0.id] == nil }
        let slots = Swift.max(0, room - kept.count)
        create = Array(fresh.prefix(slots))
        refused = Array(fresh.dropFirst(slots))
        remove = have.filter { $0.id != 0 && !keptIDs.contains($0.id) }.map(\.id)
        resize = kept.filter { w in haveByID[w.id].map { $0.width != w.w || $0.height != w.h } ?? false }
    }
}

/// The sentence beside a disabled Add Monitor button: the cause when there is one, otherwise the limit.
public func limitReason(max: Int, cause: String?) -> String {
    if let cause, !cause.isEmpty { return cause }
    return "This Mac can show \(max) monitor\(max == 1 ? "" : "s") at once."
}
