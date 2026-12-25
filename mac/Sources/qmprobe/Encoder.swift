import CoreMedia
import Foundation
import QuartzCore
import VideoToolbox

/// Hardware HEVC encoder tuned for latency. Counts output for the probe.
final class Encoder {
    private(set) var session: VTCompressionSession!
    let lowLatency: Bool
    private let lock = NSLock()
    private var _encodeMs = Samples(), _frames = 0, _bytes = 0, _errors = 0, _inFlight = 0, _dropped = 0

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

    /// Drops the frame when two are already in the encoder, so latency can't build up.
    func encode(_ image: CVImageBuffer, pts: CMTime) {
        lock.lock()
        if _inFlight >= 2 { _dropped += 1; lock.unlock(); return }
        _inFlight += 1
        lock.unlock()
        let start = CACurrentMediaTime()
        let status = VTCompressionSessionEncodeFrame(session, imageBuffer: image, presentationTimeStamp: pts, duration: .invalid,
                                                     frameProperties: nil, infoFlagsOut: nil) { [weak self] status, _, sample in
            guard let self else { return }
            let ms = (CACurrentMediaTime() - start) * 1000
            self.lock.lock(); defer { self.lock.unlock() }
            self._inFlight -= 1
            guard status == noErr, let sample else { self._errors += 1; return }
            self._frames += 1
            self._bytes += CMSampleBufferGetTotalSampleSize(sample)
            self._encodeMs.add(ms)
        }
        if status != noErr { lock.lock(); _inFlight -= 1; _errors += 1; lock.unlock() }
    }

    struct Stats { var latency: Samples; var frames, bytes, errors, dropped: Int }
    /// Returns the counters and starts new ones.
    func take() -> Stats {
        lock.lock(); defer { lock.unlock() }
        let s = Stats(latency: _encodeMs, frames: _frames, bytes: _bytes, errors: _errors, dropped: _dropped)
        _encodeMs = Samples(); _frames = 0; _bytes = 0; _errors = 0; _dropped = 0
        return s
    }

    func stop() {
        VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid)
        VTCompressionSessionInvalidate(session)
    }
}
