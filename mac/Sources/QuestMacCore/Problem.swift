/// Every problem the Mac can report, with a code that is easy to search for in the logs and the README.
/// Codes never change meaning. The headset's own codes start with H.
public enum Problem: String, CaseIterable {
    case screenRecording = "M201"
    case accessibility = "M202"
    case cannotListen = "M203"
    case pairingDeclined = "M204"
    case monitorFailed = "M205"
    case monitorLimit = "M206"
    case sizeRefused = "M207"
    case captureStopped = "M208"
    case lidClosed = "M209"
    case maySleep = "M210"
    case noVideoLink = "M211"
    case headsetSilent = "M212"
    case displayLayout = "M213"

    /// The sentence a person reads, with the code at the end.
    public func says(_ text: String) -> String { "\(text) (\(rawValue))" }
}
