import Carbon.HIToolbox

/// Control-Option-Command-R brings the normal displays back, even when the menu bar can't be reached.
enum PanicKey {
    private static var action: (() -> Void)?
    private static var key: EventHotKeyRef?

    static func register(_ run: @escaping () -> Void) {
        action = run
        var spec = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
        InstallEventHandler(GetApplicationEventTarget(), { _, _, _ in PanicKey.action?(); return noErr }, 1, &spec, nil, nil)
        let id = EventHotKeyID(signature: 0x514D_4143, id: 1)
        let status = RegisterEventHotKey(UInt32(kVK_ANSI_R), UInt32(controlKey | optionKey | cmdKey), id, GetApplicationEventTarget(), 0, &key)
        if status != noErr { log("The restore shortcut is taken by another app (\(status))") }
    }
}
