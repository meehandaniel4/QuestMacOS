import AppKit

/// A window of scrolling code, animated by WindowServer so the probe itself costs little CPU.
final class ScrollWindow: NSWindow {
    override func constrainFrameRect(_ r: NSRect, to screen: NSScreen?) -> NSRect { r }

    @MainActor static func open(on id: CGDirectDisplayID) -> ScrollWindow {
        let b = CGDisplayBounds(id), primary = CGDisplayBounds(CGMainDisplayID())
        // CoreGraphics counts down from the top, AppKit up from the bottom.
        let frame = NSRect(x: b.minX, y: primary.height - b.maxY, width: b.width, height: b.height)
        let w = ScrollWindow(contentRect: frame, styleMask: .borderless, backing: .buffered, defer: false)
        w.isReleasedWhenClosed = false
        w.level = .floating
        let view = NSView(frame: NSRect(origin: .zero, size: frame.size))
        view.wantsLayer = true
        view.layer!.backgroundColor = NSColor(white: 0.1, alpha: 1).cgColor
        let lines = (0..<400).map { "\($0)  func render(_ frame: Frame) { queue.async { encoder.submit(frame, id: \($0 &* 7919 % 1009)) } }   // il1| O0 {}[]" }
        let text = CATextLayer()
        text.string = lines.joined(separator: "\n")
        text.font = NSFont.monospacedSystemFont(ofSize: 13, weight: .regular)
        text.fontSize = 13
        text.foregroundColor = NSColor(calibratedRed: 0.7, green: 0.9, blue: 0.75, alpha: 1).cgColor
        text.contentsScale = 2
        text.frame = CGRect(x: 20, y: frame.height - 6400, width: frame.width - 40, height: 6400)
        view.layer!.addSublayer(text)
        let a = CABasicAnimation(keyPath: "position.y")
        a.byValue = 6400 - frame.height
        a.duration = 40; a.autoreverses = true; a.repeatCount = .infinity
        text.add(a, forKey: "scroll")
        w.contentView = view
        w.setFrame(frame, display: true)
        w.orderFrontRegardless()
        return w
    }
}
