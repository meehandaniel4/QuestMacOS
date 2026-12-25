import CoreMedia
import Foundation
import QuartzCore
import VideoToolbox

public struct EncodedFrame {
    /// HEVC Annex B. Keyframes start with VPS, SPS and PPS.
    public let data: Data
    public let isKey: Bool
    /// When the Mac displayed it, in seconds on the CACurrentMediaTime clock.
    public let shown: Double
    /// Sent again to sharpen a still image or restart decoding. Not a measure of delay.
    public let isRepeat: Bool
}

/// Hardware HEVC encoder tuned for latency.
public final class Encoder {
    private var session: VTCompressionSession!
    public let lowLatency: Bool
    private let lock = NSLock()
    private let queue = DispatchQueue(label: "questmac.encode", qos: .userInteractive)
    private let onFrame: ((EncodedFrame) -> Void)?
    private var pending: (image: CVImageBuffer, shown: Double, isRepeat: Bool)?
    private var last: CVImageBuffer?
    private var wantKey = true
    private var refinements = 0
    private var lastSubmit = 0.0
    private var timer: DispatchSourceTimer?
    private var inFlight = 0, frames = 0, bytes = 0, errors = 0, dropped = 0
    private var encodeMs = Samples(), totalMs = Samples()
    private var failedInRow = 0
    /// Called once if the encoder keeps failing. Set it before the first frame.
    public var onError: ((String) -> Void)?

    public static func make(width: Int32, height: Int32, lowLatency: Bool, out: inout VTCompressionSession?) -> OSStatus {
        var spec: [CFString: Any] = [kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder: true]
        if lowLatency { spec[kVTVideoEncoderSpecification_EnableLowLatencyRateControl] = true }
        return VTCompressionSessionCreate(allocator: nil, width: width, height: height, codecType: kCMVideoCodecType_HEVC,
                                          encoderSpecification: spec as CFDictionary, imageBufferAttributes: nil,
                                          compressedDataAllocator: nil, outputCallback: nil, refcon: nil,
                                          compressionSessionOut: &out)
    }

    /// Without onFrame it only gathers statistics.
    public init(width: Int, height: Int, fps: Int, bitrate: Int, onFrame: ((EncodedFrame) -> Void)? = nil) throws {
        self.onFrame = onFrame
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
            // Keyframes are big and cause a delay spike, so send them only when asked.
            kVTCompressionPropertyKey_MaxKeyFrameInterval: 1 << 30,
            kVTCompressionPropertyKey_ColorPrimaries: kCVImageBufferColorPrimaries_ITU_R_709_2,
            kVTCompressionPropertyKey_TransferFunction: kCVImageBufferTransferFunction_ITU_R_709_2,
            kVTCompressionPropertyKey_YCbCrMatrix: kCVImageBufferYCbCrMatrix_ITU_R_709_2,
        ]
        // Set one by one: an encoder that lacks one property still takes the others.
        for (k, v) in props { VTSessionSetProperty(s, key: k, value: v as CFTypeRef) }
        VTCompressionSessionPrepareToEncodeFrames(s)
        if onFrame != nil { startRefining() }
    }

    /// Never blocks and never queues: a newer frame replaces one still waiting, so
    /// a slow encoder costs frame rate instead of building up delay.
    public func submit(_ image: CVImageBuffer, shown: Double) {
        lock.lock()
        if pending != nil { dropped += 1 }
        pending = (image, shown, false)
        last = image
        lastSubmit = CACurrentMediaTime()
        refinements = 0
        lock.unlock()
        queue.async { self.encodePending() }
    }

    /// Changes the rates of the running session, without a keyframe.
    public func setRate(fps: Int, bitrate: Int) {
        queue.async { [self] in
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: fps as CFTypeRef)
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: bitrate as CFTypeRef)
        }
    }

    public func requestKeyframe() {
        lock.lock(); wantKey = true; repeatLast(); lock.unlock()
        queue.async { self.encodePending() }
    }

    /// Call with the lock held.
    private func repeatLast() {
        if pending == nil, let last { pending = (last, CACurrentMediaTime(), true) }
    }

    /// macOS sends nothing while the screen is still, and the last moving frame is often
    /// soft. Encode it a few more times so text settles to full sharpness.
    private func startRefining() {
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 0.05, repeating: 0.05)
        t.setEventHandler { [weak self] in
            guard let self else { return }
            self.lock.lock()
            let due = self.refinements < 5 && CACurrentMediaTime() - self.lastSubmit > 0.06
            if due { self.refinements += 1; self.repeatLast() }
            self.lock.unlock()
            if due { self.encodePending() }
        }
        t.resume()
        timer = t
    }

    private func encodePending() {
        lock.lock()
        guard inFlight < 2, let frame = pending else { lock.unlock(); return }
        pending = nil
        inFlight += 1
        let key = wantKey
        wantKey = false
        lock.unlock()
        let start = CACurrentMediaTime()
        let status = VTCompressionSessionEncodeFrame(session, imageBuffer: frame.image, presentationTimeStamp: CMTime(seconds: start, preferredTimescale: 1_000_000),
                                                     duration: .invalid, frameProperties: key ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil,
                                                     infoFlagsOut: nil) { [weak self] status, _, sample in
            guard let self else { return }
            let now = CACurrentMediaTime()
            let good = status == noErr ? sample : nil
            if let good, let onFrame = self.onFrame {
                if let f = Self.annexB(good, shown: frame.shown, isRepeat: frame.isRepeat) { onFrame(f) } else { self.lock.lock(); self.wantKey = true; self.lock.unlock() }
            }
            self.lock.lock()
            self.inFlight -= 1
            if let good {
                self.frames += 1
                self.failedInRow = 0
                self.bytes += CMSampleBufferGetTotalSampleSize(good)
                self.encodeMs.add((now - start) * 1000)
                if !frame.isRepeat { self.totalMs.add((now - frame.shown) * 1000) }
            } else { self.errors += 1; if key { self.wantKey = true } }
            let broken = good == nil && self.countFailure()
            self.lock.unlock()
            if broken { self.onError?("The video encoder keeps failing (\(status))") }
            self.queue.async { self.encodePending() }
        }
        if status != noErr {
            lock.lock()
            inFlight -= 1; errors += 1
            if key { wantKey = true }
            let broken = countFailure()
            lock.unlock()
            if broken { onError?("The video encoder keeps failing (\(status))") }
        }
    }

    /// Call with the lock held. True exactly once, at the 30th failure in a row.
    private func countFailure() -> Bool { failedInRow += 1; return failedInRow == 30 }

    /// VideoToolbox gives length-prefixed units; the headset's decoder wants start codes.
    static func annexB(_ sample: CMSampleBuffer, shown: Double, isRepeat: Bool) -> EncodedFrame? {
        guard let block = CMSampleBufferGetDataBuffer(sample) else { return nil }
        let start: [UInt8] = [0, 0, 0, 1]
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[CFString: Any]]
        let isKey = !(attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false)
        var out = Data(capacity: CMBlockBufferGetDataLength(block) + 256)
        if isKey {
            guard let format = CMSampleBufferGetFormatDescription(sample) else { return nil }
            var count = 0
            guard CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil,
                                                                     parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil) == noErr else { return nil }
            for i in 0..<count {
                var p: UnsafePointer<UInt8>?, n = 0
                guard CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format, parameterSetIndex: i, parameterSetPointerOut: &p, parameterSetSizeOut: &n,
                                                                         parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr, let p else { return nil }
                out.append(contentsOf: start); out.append(p, count: n)
            }
        }
        var raw = Data(count: CMBlockBufferGetDataLength(block))
        let size = raw.count
        guard raw.withUnsafeMutableBytes({ CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: size, destination: $0.baseAddress!) }) == noErr else { return nil }
        var i = 0
        while i + 4 <= size {
            let n = raw[i..<i + 4].reduce(0) { $0 << 8 | Int($1) }
            guard n > 0, i + 4 + n <= size else { return nil }
            out.append(contentsOf: start); out.append(raw[(i + 4)..<(i + 4 + n)])
            i += 4 + n
        }
        return EncodedFrame(data: out, isKey: isKey, shown: shown, isRepeat: isRepeat)
    }

    public struct Stats { public var latency, total: Samples; public var frames, bytes, errors, dropped: Int }
    /// Returns the counters and starts new ones.
    public func take() -> Stats {
        lock.lock(); defer { lock.unlock() }
        let s = Stats(latency: encodeMs, total: totalMs, frames: frames, bytes: bytes, errors: errors, dropped: dropped)
        encodeMs = Samples(); totalMs = Samples(); frames = 0; bytes = 0; errors = 0; dropped = 0
        return s
    }

    public func stop() {
        timer?.cancel()
        lock.lock(); pending = nil; last = nil; lock.unlock()
        queue.sync {}
        VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid)
        VTCompressionSessionInvalidate(session)
    }
}
