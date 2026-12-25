import Foundation
import os

private let logger = Logger(subsystem: "dev.questmac.mac", category: "app")

/// Shows up in Console.app. Never log keys, codes, typed keys or screen content.
func log(_ s: String) {
    logger.notice("\(s, privacy: .public)")
    #if DEBUG
    FileHandle.standardError.write(Data((s + "\n").utf8))
    #endif
}
