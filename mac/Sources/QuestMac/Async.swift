import Foundation

/// Runs blocking display work away from the main thread, which macOS needs to add displays.
func offMain<T>(_ work: @escaping () throws -> T) async throws -> T {
    try await withCheckedThrowingContinuation { c in DispatchQueue.global(qos: .userInitiated).async { c.resume(with: Result(catching: work)) } }
}
func offMain<T>(_ work: @escaping () -> T) async -> T {
    await withCheckedContinuation { c in DispatchQueue.global(qos: .userInitiated).async { c.resume(returning: work()) } }
}
