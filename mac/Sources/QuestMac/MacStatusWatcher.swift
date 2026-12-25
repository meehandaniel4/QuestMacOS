import AppKit
import CoreGraphics
import DisplayHostKit
import Foundation
import IOKit.ps
import QuestMacCore

/// Battery, heat, lid, permissions and lock state. Looks every 5 s and reports changes only.
final class MacStatusWatcher: @unchecked Sendable {
    /// Called on a private queue.
    var onChange: ((MacStatus) -> Void)?
    private let queue = DispatchQueue(label: "questmac.status")
    private var timer: DispatchSourceTimer?
    // Only touched on `queue`.
    private var last: MacStatus?
    private var locked = false

    func start() {
        let center = DistributedNotificationCenter.default()
        for (name, value) in [("com.apple.screenIsLocked", true), ("com.apple.screenIsUnlocked", false)] {
            center.addObserver(forName: Notification.Name(name), object: nil, queue: nil) { [weak self] _ in
                self?.queue.async { self?.locked = value; self?.check() }
            }
        }
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now(), repeating: 5)
        t.setEventHandler { [weak self] in self?.check() }
        t.resume()
        timer = t
    }

    var current: MacStatus { queue.sync { read() } }

    private func check() {
        let s = read()
        guard s != last else { return }
        last = s
        onChange?(s)
    }

    private func read() -> MacStatus {
        let (level, charging, power) = Self.battery()
        return MacStatus(battery: level, charging: charging, power: power, lidClosed: LidGuard.isClosed() ?? false,
                         thermal: ProcessInfo.processInfo.thermalState.rawValue, canSee: CGPreflightScreenCaptureAccess(),
                         canControl: InputInjector.allowed, locked: locked)
    }

    /// A Mac without a battery is always on power.
    private static func battery() -> (level: Double?, charging: Bool, power: Bool) {
        guard let info = IOPSCopyPowerSourcesInfo()?.takeRetainedValue(),
              let list = IOPSCopyPowerSourcesList(info)?.takeRetainedValue() as? [CFTypeRef] else { return (nil, false, true) }
        for source in list {
            guard let d = IOPSGetPowerSourceDescription(info, source)?.takeUnretainedValue() as? [String: Any],
                  d[kIOPSTypeKey] as? String == kIOPSInternalBatteryType else { continue }
            let now = d[kIOPSCurrentCapacityKey] as? Int ?? 0, full = d[kIOPSMaxCapacityKey] as? Int ?? 100
            // Two digits, so it doesn't change with every tiny step.
            let level = full > 0 ? (Double(now) / Double(full) * 100).rounded() / 100 : nil
            return (level, d[kIOPSIsChargingKey] as? Bool ?? false, d[kIOPSPowerSourceStateKey] as? String == kIOPSACPowerValue)
        }
        return (nil, false, true)
    }
}
