package dev.questmac.core

/**
 * Every problem the headset can report, with a code that is easy to search for in the logs and the
 * README. Codes never change meaning. The Mac's own codes start with M.
 */
enum class Problem(val code: String) {
    MAC_UNREACHABLE("H101"),
    APP_NOT_RUNNING("H102"),
    MAC_SILENT("H103"),
    MAC_HUNG_UP("H104"),
    PAIRING_LOST("H105"),
    VERSION("H106"),
    TOO_MANY_PICTURES("H107"),
    CONNECTION("H108"),
    HEADSET_DISPLAY("H109"),
    CRASHED("H110"),
    ANCHOR("H111"),
    LAYOUT_FILE("H112");

    /** The sentence a person reads, with the code at the end. */
    fun says(text: String) = "$text ($code)"
}
