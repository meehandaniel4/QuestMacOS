import CoreGraphics
import DisplayHostKit
import Foundation
import MacStream
import ScreenCaptureKit

/// The virtual monitor and its capture. The display outlives a short disconnect,
/// so windows stay where they are while the headset reconnects.
/// Calls must not overlap; Server runs them one after another.
final class Monitor: @unchecked Sendable {
    static let fps = 60
    private let lock = NSLock()
    private var _display: HostedDisplay?
    private var _capture: Capture?
    // Other threads ask for keyframes and stats while these change.
    private var display: HostedDisplay? { get { lock.withLock { _display } } set { lock.withLock { _display = newValue } } }
    private var capture: Capture? { get { lock.withLock { _capture } } set { lock.withLock { _capture = newValue } } }
    private(set) var streamWidth = 0, streamHeight = 0
    var displayID: CGDirectDisplayID { display?.id ?? 0 }

    func start(onFrame: @escaping (EncodedFrame) -> Void, onStop: @escaping (String) -> Void) async throws {
        await pause()
        if display.map({ !$0.isRunning }) ?? true { display = try await offMain { try Self.create() } }
        guard let display else { return }
        // Retina rendering is captured at 1440p: sharper than 1x, a third of the pixels of 4K.
        let retina = await offMain { display.currentMode()?.isRetina ?? false }
        (streamWidth, streamHeight) = retina ? (2560, 1440) : (1920, 1080)
        let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: false)
        guard let target = content.displays.first(where: { $0.displayID == display.id }) else { throw HostError(message: "macOS isn't offering the new monitor for capture yet") }
        let encoder = try Encoder(width: streamWidth, height: streamHeight, fps: Self.fps, bitrate: 30_000_000, onFrame: onFrame)
        let c = try Capture(display: target, encoder: encoder, width: streamWidth, height: streamHeight, fps: Self.fps)
        c.onStop = onStop
        do { try await c.start() } catch { encoder.stop(); throw error }
        capture = c
    }

    func requestKeyframe() { capture?.encoder.requestKeyframe() }
    func stats() -> Encoder.Stats? { capture?.encoder.take() }

    func pause() async { await capture?.stop(); capture = nil }

    /// Removes the virtual monitor. macOS moves its windows back to a normal display.
    func remove() async {
        await pause()
        guard let d = display else { return }
        display = nil
        _ = await offMain { d.close() }
    }

    private static func create() throws -> HostedDisplay {
        let d = try HostedDisplay(name: "Quest Monitor", serial: 1, maxWidth: 3840, maxHeight: 2160)
        do {
            do { try d.resize(width: 3840, height: 2160, hiDPI: true) } catch {
                log("Retina mode unavailable, using 1920x1080: \(error.localizedDescription)")
                try d.resize(width: 1920, height: 1080, hiDPI: false)
            }
        } catch { d.close(); throw error }
        return d
    }
}

/// Runs blocking display work away from the main thread, which macOS needs to add displays.
func offMain<T>(_ work: @escaping () throws -> T) async throws -> T {
    try await withCheckedThrowingContinuation { c in DispatchQueue.global(qos: .userInitiated).async { c.resume(with: Result(catching: work)) } }
}
func offMain<T>(_ work: @escaping () -> T) async -> T {
    await withCheckedContinuation { c in DispatchQueue.global(qos: .userInitiated).async { c.resume(returning: work()) } }
}
