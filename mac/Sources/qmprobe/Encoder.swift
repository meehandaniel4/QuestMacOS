import CoreMedia
import Foundation
import QuartzCore
import VideoToolbox

/// Hardware HEVC encoder tuned for latency. Counts output for the probe.
final class Encoder {
    private(set) var session: VTCompressionSession!
    let lowLatency: Bool
    private let lock = NSLock()
    private var _encodeMs = Samples(), _frames = 0, _bytes = 0, _errors = 0, _inFlight = 0, _dropped = 0, _totalMs = Samples()
    private var pending: (image: CVImageBuffer, pts: CMTime, shown: Double)?
    private let queue = DispatchQueue(label: "questmac.encode", qos: .userInteractive)

    static func make(width: Int32, height: Int32, lowLatency: Bool, out: inout VTCompressionSession?) -> OSStatus {
        var spec: [CFString: Any] = [kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder: true]
        if lowLatency { spec[kVTVideoEncoderSpecification_EnableLowLatencyRateControl] = true }
        return VTCompressionSessionCreate(allocator: nil, width: width, height: height, codecType: kCMVideoCodecType_HEVC,
                                          encoderSpecification: spec as CFDictionary, imageBufferAttributes: nil,
                                          compressedDataAllocator: nil, outputCallback: nil, refcon: nil,
                                          compressionSessionOut: &out)
    }

    init(width: Int, height: Int, fps: Int, bitrate: Int) throws {
        var s: VTCompressionSession?
        var status = Self.make(width: Int32(width), height: Int32(height), lowLatency: true, out: &s)
        lowLatency = status == noErr
        if status != noErr { status = Self.make(width: Int32(width), height: Int32(height), lowLatency: false, out: &s) }
        guard status == noErr, let s else {
            throw NSError(domain: "Encoder", code: Int(status), userInfo: [NSLocalizedDescriptionKey: "Hardware HEVC encoder refused \(width)x\(height) (\(status))"])
        }
        session = s
        let props: [CFString: Any] = [
            kVTCompressionPropertyKey_RealTime: true,
            kVTCompressionPropertyKey_AllowFrameReordering: false,
            kVTCompressionPropertyKey_PrioritizeEncodingSpeedOverQuality: true,
            kVTCompressionPropertyKey_ExpectedFrameRate: fps,
            kVTCompressionPropertyKey_AverageBitRate: bitrate,
            kVTCompressionPropertyKey_ProfileLevel: kVTProfileLevel_HEVC_Main_AutoLevel,
        ]
        // Set one by one: an encoder that lacks one property still takes the others.
        for (k, v) in props { VTSessionSetProperty(s, key: k, value: v as CFTypeRef) }
        VTCompressionSessionPrepareToEncodeFrames(s)
    }

    /// Never blocks and never queues: a newer frame replaces one still waiting, so
    /// a slow encoder costs frame rate instead of building up delay.
    /// `shown` is when the Mac displayed the frame, on the CACurrentMediaTime clock.
    func submit(_ image: CVImageBuffer, pts: CMTime, shown: Double) {
        lock.lock()
        if pending != nil { _dropped += 1 }
        pending = (image, pts, shown)
        lock.unlock()
        queue.async { self.encodePending() }
    }

    private func encodePending() {
        lock.lock()
        guard _inFlight < 2, let frame = pending else { lock.unlock(); return }
        pending = nil
        _inFlight += 1
        lock.unlock()
        let start = CACurrentMediaTime()
        let status = VTCompressionSessionEncodeFrame(session, imageBuffer: frame.image, presentationTimeStamp: frame.pts, duration: .invalid,
                                                     frameProperties: nil, infoFlagsOut: nil) { [weak self] status, _, sample in
            guard let self else { return }
            let now = CACurrentMediaTime()
            self.lock.lock()
            self._inFlight -= 1
            if status == noErr, let sample {
                self._frames += 1
                self._bytes += CMSampleBufferGetTotalSampleSize(sample)
                self._encodeMs.add((now - start) * 1000)
                self._totalMs.add((now - frame.shown) * 1000)
            } else { self._errors += 1 }
            self.lock.unlock()
            self.queue.async { self.encodePending() }
        }
        if status != noErr { lock.lock(); _inFlight -= 1; _errors += 1; lock.unlock() }
    }

    struct Stats { var latency, total: Samples; var frames, bytes, errors, dropped: Int }
    /// Returns the counters and starts new ones.
    func take() -> Stats {
        lock.lock(); defer { lock.unlock() }
        let s = Stats(latency: _encodeMs, total: _totalMs, frames: _frames, bytes: _bytes, errors: _errors, dropped: _dropped)
        _encodeMs = Samples(); _totalMs = Samples(); _frames = 0; _bytes = 0; _errors = 0; _dropped = 0
        return s
    }

    func stop() {
        lock.lock(); pending = nil; lock.unlock()
        queue.sync {}
        VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid)
        VTCompressionSessionInvalidate(session)
    }
}
