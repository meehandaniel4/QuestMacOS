import AppKit
import CoreGraphics
import DisplayHostKit
import QuestMacCore

/// Turns headset input into Mac events. Used from one queue.
final class InputInjector {
    /// Where each monitor is on the Mac's desktop, or nil for one that doesn't exist.
    var frame: (Int) -> CGRect? = { _ in nil }
    private let source = CGEventSource(stateID: .combinedSessionState)
    private var buttons: Set<Int> = []
    private var keys: Set<UInt16> = []
    private var clicks = 0, lastDown = Date.distantPast, lastPoint = CGPoint.zero, lastButton = -1
    private var scrollX: Float = 0, scrollY: Float = 0

    static var allowed: Bool { AXIsProcessTrusted() }

    func handle(_ m: Incoming) {
        guard Self.allowed else { return }
        switch m {
        case let .pointer(stream, kind, button, u, v):
            guard let b = frame(stream), b.width > 1 else {
                // The monitor went away in the middle of a click. Don't leave the button down.
                if kind == .up { release(button, at: cursor) }
                return
            }
            let p = CGPoint(x: b.minX + CGFloat(u) * (b.width - 1), y: b.minY + CGFloat(v) * (b.height - 1))
            switch kind {
            case .move: move(to: p)
            case .down: move(to: p); press(button, at: p)
            case .up: release(button, at: p)
            }
        case let .scroll(dx, dy):
            // Keep fractions so slow scrolling still moves.
            scrollX += dx.clamped(2000); scrollY += dy.clamped(2000)
            let x = scrollX.rounded(.towardZero), y = scrollY.rounded(.towardZero)
            guard x != 0 || y != 0 else { return }
            scrollX -= x; scrollY -= y
            CGEvent(scrollWheelEvent2Source: source, units: .pixel, wheelCount: 2, wheel1: Int32(y), wheel2: Int32(x), wheel3: 0)?.post(tap: .cghidEventTap)
        case let .key(code, down, isRepeat):
            if down { keys.insert(code) } else { keys.remove(code) }
            post(key: code, down: down, isRepeat: isRepeat)
        case let .mouseMove(dx, dy):
            let now = cursor
            let p = CGPoint(x: now.x + CGFloat(dx.clamped(4000)), y: now.y + CGFloat(dy.clamped(4000)))
            move(to: onScreen(p, from: now), delta: (dx, dy))
        case let .mouseButton(b, down): down ? press(b, at: cursor) : release(b, at: cursor)
        default: break
        }
    }

    /// Lets go of everything, so a lost connection can't leave a key or button stuck.
    func releaseAll() {
        for b in buttons { release(b, at: cursor) }
        for k in keys { post(key: k, down: false, isRepeat: false) }
        keys.removeAll()
    }

    private var cursor: CGPoint { CGEvent(source: nil)?.location ?? .zero }

    /// Keeps the cursor on a display, sliding along edges between displays of different sizes.
    private func onScreen(_ p: CGPoint, from old: CGPoint) -> CGPoint {
        let all = activeDisplays().map(CGDisplayBounds)
        if all.contains(where: { $0.contains(p) }) { return p }
        guard let b = all.first(where: { $0.contains(old) }) ?? all.first else { return old }
        return CGPoint(x: min(max(p.x, b.minX), b.maxX - 1), y: min(max(p.y, b.minY), b.maxY - 1))
    }

    private static let types: [(down: CGEventType, up: CGEventType, drag: CGEventType, button: CGMouseButton)] = [
        (.leftMouseDown, .leftMouseUp, .leftMouseDragged, .left),
        (.rightMouseDown, .rightMouseUp, .rightMouseDragged, .right),
        (.otherMouseDown, .otherMouseUp, .otherMouseDragged, .center),
    ]

    private func move(to p: CGPoint, delta: (Float, Float)? = nil) {
        let held = buttons.min()
        let type = held.map { Self.types[$0].drag } ?? .mouseMoved
        let e = CGEvent(mouseEventSource: source, mouseType: type, mouseCursorPosition: p, mouseButton: held.map { Self.types[$0].button } ?? .left)
        let old = cursor
        e?.setIntegerValueField(.mouseEventDeltaX, value: Int64(delta.map { CGFloat($0.0) } ?? p.x - old.x))
        e?.setIntegerValueField(.mouseEventDeltaY, value: Int64(delta.map { CGFloat($0.1) } ?? p.y - old.y))
        send(e)
    }

    private func press(_ b: Int, at p: CGPoint) {
        guard !buttons.contains(b) else { return }
        buttons.insert(b)
        // Hands are less precise than a mouse, so allow double clicks to land farther apart.
        let near = hypot(p.x - lastPoint.x, p.y - lastPoint.y) < 14
        clicks = b == lastButton && near && Date().timeIntervalSince(lastDown) < NSEvent.doubleClickInterval ? clicks + 1 : 1
        lastDown = Date(); lastPoint = p; lastButton = b
        click(b, Self.types[b].down, p)
    }

    private func release(_ b: Int, at p: CGPoint) {
        guard buttons.remove(b) != nil else { return }
        click(b, Self.types[b].up, p)
    }

    private func click(_ b: Int, _ type: CGEventType, _ p: CGPoint) {
        let e = CGEvent(mouseEventSource: source, mouseType: type, mouseCursorPosition: p, mouseButton: Self.types[b].button)
        e?.setIntegerValueField(.mouseEventClickState, value: Int64(clicks))
        send(e)
    }

    private static let modifiers: [UInt16: CGEventFlags] = [
        54: .maskCommand, 55: .maskCommand, 56: .maskShift, 60: .maskShift,
        58: .maskAlternate, 61: .maskAlternate, 59: .maskControl, 62: .maskControl,
    ]
    /// Modifiers held on the Mac's own keyboard plus those held through the headset.
    private var flags: CGEventFlags {
        keys.reduce(CGEventSource.flagsState(.hidSystemState)) { f, k in Self.modifiers[k].map { f.union($0) } ?? f }
    }

    private func post(key: UInt16, down: Bool, isRepeat: Bool) {
        let e = CGEvent(keyboardEventSource: source, virtualKey: key, keyDown: down)
        if isRepeat { e?.setIntegerValueField(.keyboardEventAutorepeat, value: 1) }
        if Self.modifiers[key] != nil { e?.type = .flagsChanged; e?.flags = flags } else if let e { e.flags = e.flags.subtracting(Self.allModifiers).union(flags) }
        e?.post(tap: .cghidEventTap)
    }
    private static let allModifiers: CGEventFlags = [.maskCommand, .maskShift, .maskAlternate, .maskControl]

    private func send(_ e: CGEvent?) { e?.flags = flags; e?.post(tap: .cghidEventTap) }
}

private extension Float {
    func clamped(_ limit: Float) -> Float { Swift.min(limit, Swift.max(-limit, self)) }
}
