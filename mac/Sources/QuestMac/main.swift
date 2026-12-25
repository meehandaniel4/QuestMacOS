import AppKit
import DisplayHostKit

// The app starts copies of itself to own displays and read their modes.
let args = Array(CommandLine.arguments.dropFirst())
if args.first == HostChild.argument { HostChild.run(Array(args.dropFirst())) }
if args.first == ModeTool.argument { ModeTool.run(Array(args.dropFirst())) }
if args.first == Arrangement.argument { Arrangement.run(Array(args.dropFirst())) }
if args.first == LidGuard.argument { LidGuard.run(Array(args.dropFirst())) }

let app = NSApplication.shared
let delegate = AppDelegate()
app.delegate = delegate
app.setActivationPolicy(.accessory)
app.run()
