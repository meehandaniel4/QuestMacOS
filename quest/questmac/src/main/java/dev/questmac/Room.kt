package dev.questmac

import dev.questmac.core.MonitorsModel
import dev.questmac.core.Pose
import dev.questmac.core.Problem

/**
 * Where the layout stands in the room. Everything hangs from one saved spatial anchor, which stays
 * put when the system recenters and is found again in the same room after a restart.
 * Anchors are most accurate within about 3 m; monitors farther away may shift slightly.
 */
class Room(private val xr: () -> XrHost, private val model: MonitorsModel) {
    /** Null until the room is known. The last one is kept while the anchor can't be seen. */
    var base: Pose? = null; private set
    private var request = 0
    private var finding = false
    private var following = false
    private var placeAt: Long? = null

    fun frame(frame: XrFrame, now: Long) {
        val due = placeAt ?: (model.layout.anchor?.let { uuid ->
            finding = true
            xr().findAnchor(++request, uuid)
            now + SEARCH
        } ?: now).also { placeAt = it }
        if (following) frame.anchor?.let { base = it }
        if (base == null && now >= due) frame.head?.let(::place)
    }

    /** Puts the whole layout in front of the person. */
    fun recenter(head: Pose) = place(head)

    /** The system's recenter moves the origin. An anchor doesn't care. */
    fun onRecenter(head: Pose?) { if (!following) head?.let { base = model.layout.baseFor(it) } }

    /** Remembers from where the layout looks right, for opening it in another room. */
    fun homeIs(head: Pose) { base?.let { model.anchored(model.layout.anchor, it.inverse * head.level) } }

    private fun place(head: Pose) {
        val b = model.layout.baseFor(head)
        base = b
        finding = false
        following = false
        xr().createAnchor(++request, b)
    }

    /** Must not ask for another anchor right away: this can run inside the request. */
    fun onAnchor(answered: Int, uuid: String?) {
        if (answered != request) return
        following = uuid != null
        if (finding) {
            finding = false
            QuestLog.write(if (uuid != null) "Found the room again" else "This room isn't the saved one")
            if (uuid == null) placeAt = 0
            return
        }
        if (uuid == null) { QuestLog.write(Problem.ANCHOR.says("The headset couldn't save this place. Monitors may move after a restart.")); return }
        val old = model.layout.anchor
        model.anchored(uuid)
        if (old != null && old != uuid) xr().eraseAnchor(old)
    }

    private companion object { const val SEARCH = 6000L }
}
