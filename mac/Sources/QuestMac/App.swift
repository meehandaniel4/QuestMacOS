import AppKit
import SwiftUI

final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate {
    private let server = Server(store: PairStore())
    private var item: NSStatusItem!
    private var status = Server.Status.starting
    private var pairingPanel: NSPanel?
    private var setup: NSWindow?

    func applicationDidFinishLaunching(_ n: Notification) {
        item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        item.button?.image = NSImage(systemSymbolName: "visionpro", accessibilityDescription: "QuestMac") ?? NSImage(systemSymbolName: "display", accessibilityDescription: "QuestMac")
        let menu = NSMenu()
        menu.delegate = self
        item.menu = menu
        server.onStatus = { [weak self] in self?.status = $0 }
        server.onPairing = { [weak self] in self?.showPairing($0) }
        server.start()
        PanicKey.register { [weak self] in log("Restore shortcut pressed"); self?.server.restore() }
        #if DEBUG
        if ProcessInfo.processInfo.environment["QUESTMAC_TEST_AUTOPAIR"] == "1" { return }
        #endif
        if !Permissions.shared.allGranted || server.store.headsets.isEmpty { showSetup() }
    }

    func applicationShouldHandleReopen(_ a: NSApplication, hasVisibleWindows: Bool) -> Bool { showSetup(); return true }

    func menuNeedsUpdate(_ menu: NSMenu) {
        menu.removeAllItems()
        func add(_ title: String, _ action: Selector? = nil, key: String = "") -> NSMenuItem {
            let i = NSMenuItem(title: title, action: action, keyEquivalent: key)
            i.target = self
            menu.addItem(i)
            return i
        }
        switch status {
        case .starting: _ = add("Starting…")
        case .waiting: _ = add("Waiting for a headset")
        case let .pairing(n): _ = add("Pairing with \(n)…")
        case let .streaming(n): _ = add("Connected to \(n)")
        case .keeping: _ = add("The connection dropped. Waiting a few seconds for the headset.")
        case let .failed(why): _ = add(why)
        }
        _ = add("Restore Displays Now (⌃⌥⌘R)", #selector(restore))
        menu.addItem(.separator())
        if !Permissions.shared.allGranted { _ = add("Permissions Needed…", #selector(showSetup)) }
        let headsets = server.store.headsets
        if !headsets.isEmpty {
            let sub = NSMenu()
            for h in headsets {
                let i = NSMenuItem(title: "Forget \(h.name)", action: #selector(forget), keyEquivalent: "")
                i.target = self; i.representedObject = h.id
                sub.addItem(i)
            }
            add("Paired Headsets").submenu = sub
        }
        _ = add("Setup…", #selector(showSetup))
        _ = add("Save Logs…", #selector(saveLogs))
        menu.addItem(.separator())
        _ = add("Quit QuestMac", #selector(quit), key: "q")
    }

    /// Ends any session, removes every virtual monitor and ends mirroring.
    @objc private func restore() { server.restore() }

    /// One file with both devices' logs, shown in Finder so it can be sent.
    @objc private func saveLogs() {
        DispatchQueue.global(qos: .userInitiated).async {
            let result = Result { try LogExport.save() }
            DispatchQueue.main.async {
                switch result {
                case let .success(url): NSWorkspace.shared.activateFileViewerSelecting([url])
                case let .failure(e): NSApp.activate(ignoringOtherApps: true); NSAlert(error: e).runModal()
                }
            }
        }
    }
    @objc private func forget(_ i: NSMenuItem) { if let id = i.representedObject as? String { server.forget(id) } }
    @objc private func quit() { NSApp.terminate(nil) }

    /// Put the displays back before leaving. If that hangs, leave anyway: the virtual displays
    /// belong to helper processes that end with this one.
    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        var answered = false
        let finish = { if !answered { answered = true; sender.reply(toApplicationShouldTerminate: true) } }
        server.shutdown { DispatchQueue.main.async(execute: finish) }
        DispatchQueue.main.asyncAfter(deadline: .now() + 5, execute: finish)
        return .terminateLater
    }

    @objc private func showSetup() {
        if setup == nil {
            let w = NSWindow(contentRect: .zero, styleMask: [.titled, .closable], backing: .buffered, defer: false)
            w.title = "QuestMac Setup"
            w.isReleasedWhenClosed = false
            w.contentView = NSHostingView(rootView: SetupView())
            w.setContentSize(w.contentView!.fittingSize)
            w.center()
            setup = w
        }
        NSApp.activate(ignoringOtherApps: true)
        setup?.makeKeyAndOrderFront(nil)
    }

    private func showPairing(_ p: Server.Pairing?) {
        pairingPanel?.close()
        pairingPanel = nil
        guard let p else { return }
        let w = NSPanel(contentRect: .zero, styleMask: [.titled, .nonactivatingPanel], backing: .buffered, defer: false)
        w.title = "Pair a Headset"
        w.isReleasedWhenClosed = false
        w.level = .floating
        w.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        w.contentView = NSHostingView(rootView: PairingView(pairing: p))
        w.setContentSize(w.contentView!.fittingSize)
        w.center()
        w.makeKeyAndOrderFront(nil)
        w.orderFrontRegardless()
        pairingPanel = w
    }
}

final class Permissions: ObservableObject {
    static let shared = Permissions()
    @Published private(set) var screen = CGPreflightScreenCaptureAccess()
    @Published private(set) var accessibility = AXIsProcessTrusted()
    var allGranted: Bool { refresh(); return screen && accessibility }

    func refresh() {
        let s = CGPreflightScreenCaptureAccess(), a = AXIsProcessTrusted()
        if s != screen { screen = s }
        if a != accessibility { accessibility = a }
    }
    func askScreen() { if !CGRequestScreenCaptureAccess() { open("Privacy_ScreenCapture") } }
    func askAccessibility() {
        if !AXIsProcessTrustedWithOptions(["AXTrustedCheckOptionPrompt": true] as CFDictionary) { open("Privacy_Accessibility") }
    }
    private func open(_ pane: String) { NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?\(pane)")!) }
}

struct SetupView: View {
    @ObservedObject private var permissions = Permissions.shared
    private let tick = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text("Set up QuestMac").font(.title2.bold())
            row(permissions.screen, "Screen recording", "Lets the headset show your monitors. macOS asks you to reopen QuestMac after you allow it.") { permissions.askScreen() }
            row(permissions.accessibility, "Accessibility", "Lets your hands and controllers move the cursor, click and type.") { permissions.askAccessibility() }
            Divider()
            Text("Then open QuestMac on your Quest and pick this Mac. Both must be on the same Wi-Fi. If macOS asks about finding devices on your local network, allow it.")
                .fixedSize(horizontal: false, vertical: true)
            Text("With the lid closed it works on power. On battery that depends on your version of macOS.")
                .foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            Text("QuestMac lives in the menu bar. Choose Restore Displays Now there, or press Control-Option-Command-R, to get your normal displays back.")
                .foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }
        .padding(24).frame(width: 460)
        .onReceive(tick) { _ in permissions.refresh() }
    }

    private func row(_ done: Bool, _ title: String, _ detail: String, _ action: @escaping () -> Void) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: done ? "checkmark.circle.fill" : "circle").foregroundStyle(done ? .green : .secondary).font(.title3)
                .accessibilityLabel(done ? "Allowed" : "Not allowed yet")
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.headline)
                Text(detail).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
            Spacer()
            if !done { Button("Allow…", action: action) }
        }
    }
}

struct PairingView: View {
    let pairing: Server.Pairing
    // Not @State: with recent SDKs that needs full Xcode, not just the Command Line Tools.
    private final class Model: ObservableObject { @Published var answered = false }
    @ObservedObject private var model = Model()
    private var answered: Bool { model.answered }

    init(pairing: Server.Pairing) { self.pairing = pairing }

    var body: some View {
        VStack(spacing: 14) {
            Text("“\(pairing.name)” wants to use this Mac").font(.headline)
            Text(pairing.code.prefix(3) + " " + pairing.code.suffix(3)).font(.system(size: 44, weight: .semibold, design: .rounded)).monospacedDigit()
            Text(answered ? "Now confirm the code in the headset." : "Pair only if the headset shows this same code.\nIt will be able to see and control this Mac.")
                .multilineTextAlignment(.center).foregroundStyle(.secondary)
            HStack {
                Button(answered ? "Cancel" : "Don’t Pair") { pairing.answer(false) }.keyboardShortcut(.cancelAction)
                if !answered { Button("Codes Match") { model.answered = true; pairing.answer(true) }.buttonStyle(.borderedProminent) }
            }
        }
        .padding(24).frame(width: 360)
    }
}
