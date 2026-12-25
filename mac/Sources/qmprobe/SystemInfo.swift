import Foundation
import IOKit
import IOKit.ps
import IOKit.pwr_mgt

enum SystemInfo {
    static func sysctl(_ name: String) -> String {
        var size = 0
        guard sysctlbyname(name, nil, &size, nil, 0) == 0, size > 0 else { return "unknown" }
        var buf = [CChar](repeating: 0, count: size)
        guard sysctlbyname(name, &buf, &size, nil, 0) == 0 else { return "unknown" }
        return String(cString: buf)
    }

    static var onPower: Bool {
        guard let info = IOPSCopyPowerSourcesInfo()?.takeRetainedValue(),
              let type = IOPSGetProvidingPowerSourceType(info)?.takeUnretainedValue() else { return true }
        return (type as String) == kIOPSACPowerValue
    }

    /// Nil on a Mac without a lid.
    static var lidClosed: Bool? { rootDomain("AppleClamshellState") }
    /// What `pmset disablesleep 1` sets.
    static var sleepDisabled: Bool { rootDomain("SleepDisabled") ?? false }

    private static func rootDomain(_ key: String) -> Bool? {
        let service = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
        guard service != 0 else { return nil }
        defer { IOObjectRelease(service) }
        return IORegistryEntryCreateCFProperty(service, key as CFString, kCFAllocatorDefault, 0)?
            .takeRetainedValue() as? Bool
    }

    static var thermal: String {
        switch ProcessInfo.processInfo.thermalState {
        case .nominal: return "nominal"
        case .fair: return "fair"
        case .serious: return "serious"
        case .critical: return "critical"
        @unknown default: return "unknown"
        }
    }

    /// Prevents idle sleep. It does not, by itself, override lid-close sleep.
    static func holdAwake() -> [IOPMAssertionID] {
        [kIOPMAssertPreventUserIdleSystemSleep, kIOPMAssertPreventUserIdleDisplaySleep, kIOPMAssertionTypePreventSystemSleep]
            .compactMap { type in
                var id: IOPMAssertionID = 0
                let r = IOPMAssertionCreateWithName(type as CFString, IOPMAssertionLevel(kIOPMAssertionLevelOn),
                                                    "QuestMac is streaming" as CFString, &id)
                return r == kIOReturnSuccess ? id : nil
            }
    }
}
