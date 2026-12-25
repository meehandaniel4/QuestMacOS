import AppKit
import DisplayHostKit

let args = Array(CommandLine.arguments.dropFirst())
if args.first == HostChild.argument { HostChild.run(Array(args.dropFirst())) }
if args.first == ModeTool.argument { ModeTool.run(Array(args.dropFirst())) }

let usage = """
qmprobe: Phase 0 hardware tests
  qmprobe info              what this Mac supports
  qmprobe displays [max]    how many virtual displays it allows (default 6)
  qmprobe resize            change resolution live, then remove and crash-test
  qmprobe capture [secs]    capture and encode 1, 2 and 3 displays (default 8 s each)
  qmprobe lid [secs]        keep streaming while the lid is closed (use scripts/lid-test.sh)
  qmprobe all               everything except lid
"""

let command = args.first ?? "help"
let number = args.count > 1 ? Double(args[1]) : nil
guard ["info", "displays", "resize", "capture", "lid", "all"].contains(command), args.count < 2 || (number ?? 0) >= 1 else {
    print(usage)
    exit(command == "help" ? 0 : 2)
}

let app = NSApplication.shared
app.setActivationPolicy(.accessory)
Task { @MainActor in
    probeInfo()
    if command == "displays" || command == "all" { try? await offMain { probeDisplays(max: min(16, Int(number ?? 6))) } }
    if command == "resize" || command == "all" { try? await offMain { probeResize() } }
    if command == "capture" || command == "all" { await probeCapture(seconds: number ?? 8) }
    if command == "lid" { await probeLid(seconds: number ?? 60) }
    out.line("\n\(out.failures == 0 ? "All checks passed" : "\(out.failures) check(s) failed")")
    out.save()
    exit(out.failures == 0 ? 0 : 1)
}
app.run()
