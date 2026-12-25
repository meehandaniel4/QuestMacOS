import CoreMedia
import Foundation
import ScreenCaptureKit

/// Captures one display into an encoder.
public final class Capture: NSObject, SCStreamOutput, SCStreamDelegate {
    public let encoder: Encoder
    public let width, height: Int
    /// Called once if macOS ends the capture by itself.
    public var onStop: ((String) -> Void)?
    private var stream: SCStream!
    private let configuration = SCStreamConfiguration()
    private let lock = NSLock()
    private var delay = Samples(), stopError: String?
    private let queue = DispatchQueue(label: "questmac.capture", qos: .userInteractive)

    public init(display: SCDisplay, encoder: Encoder, width: Int, height: Int, fps: Int) throws {
        self.width = width; self.height = height; self.encoder = encoder
        super.init()
        let c = configuration
        c.width = width; c.height = height
        c.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
        c.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        c.colorMatrix = kCVImageBufferYCbCrMatrix_ITU_R_709_2
        c.queueDepth = 6 // the encoder can hold four, counting the one kept for sharpening
        c.showsCursor = true
        // The picture may be rounded to a multiple of 8. Fill it instead of leaving a black edge.
        c.preservesAspectRatio = false
        stream = SCStream(filter: SCContentFilter(display: display, excludingWindows: []), configuration: c, delegate: self)
        try stream.addStreamOutput(self, type: .screen, sampleHandlerQueue: queue)
    }

    public func start() async throws { try await stream.startCapture() }
    /// Changes how often macOS sends pictures. The capture keeps running. Calls must not overlap.
    public func setRate(fps: Int) async {
        configuration.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(fps))
        try? await stream.updateConfiguration(configuration)
    }
    public func stop() async { onStop = nil; try? await stream.stopCapture(); encoder.stop() }

    public func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .screen, let image = sample.imageBuffer,
              let info = (CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]])?.first,
              let raw = info[.status] as? Int, SCFrameStatus(rawValue: raw) == .complete else { return }
        let now = CMClockGetTime(CMClockGetHostTimeClock()).seconds
        // When macOS put the frame on the Mac's display. It can be slightly in the future.
        let shown = (info[.displayTime] as? UInt64).map { CMClockMakeHostTimeFromSystemUnits($0).seconds } ?? now
        lock.lock(); delay.add((now - shown) * 1000); lock.unlock()
        encoder.submit(image, shown: shown)
    }

    public func stream(_ stream: SCStream, didStopWithError error: Error) {
        lock.lock(); stopError = error.localizedDescription; lock.unlock()
        onStop?(error.localizedDescription)
    }

    public func take() -> (delay: Samples, error: String?) {
        lock.lock(); defer { lock.unlock() }
        defer { delay = Samples() }
        return (delay, stopError)
    }
}
