import AppKit
import CoreMedia
import DisplayHostKit
import ScreenCaptureKit

/// Captures one display into an encoder.
final class Capture: NSObject, SCStreamOutput, SCStreamDelegate {
    let encoder: Encoder
    let width, height: Int
    private var stream: SCStream!
    private let lock = NSLock()
    private var delay = Samples(), stopError: String?, total = 0
    private let queue = DispatchQueue(label: "questmac.capture", qos: .userInteractive)

    init(display: SCDisplay, width: Int, height: Int, fps: Int) throws {
        self.width = width; self.height = height
        // 0.1 bit per pixel keeps text clean without swamping Wi-Fi.
        encoder = try Encoder(width: width, height: height, fps: fps, bitrate: Int(Double(width * height * fps) * 0.1))
        super.init()
        let c = SCStreamConfiguration()
        c.width = width; c.height = height
        c.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
        c.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        c.queueDepth = 4
        c.showsCursor = true
        stream = SCStream(filter: SCContentFilter(display: display, excludingWindows: []), configuration: c, delegate: self)
        try stream.addStreamOutput(self, type: .screen, sampleHandlerQueue: queue)
    }

    func start() async throws { try await stream.startCapture() }
    func stop() async { try? await stream.stopCapture(); encoder.stop() }

    func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .screen, let image = sample.imageBuffer,
              let info = (CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]])?.first,
              let raw = info[.status] as? Int, SCFrameStatus(rawValue: raw) == .complete else { return }
        // Time from the frame being shown on the Mac display to it reaching us.
        if let shown = info[.displayTime] as? UInt64 {
            let ms = CMTimeSubtract(CMClockGetTime(CMClockGetHostTimeClock()), CMClockMakeHostTimeFromSystemUnits(shown)).seconds * 1000
            lock.lock(); delay.add(ms); total += 1; lock.unlock()
        }
        encoder.encode(image, pts: sample.presentationTimeStamp)
    }

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        lock.lock(); stopError = error.localizedDescription; lock.unlock()
    }

    func take() -> (delay: Samples, total: Int, error: String?) {
        lock.lock(); defer { lock.unlock() }
        defer { delay = Samples() }
        return (delay, total, stopError)
    }
}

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
