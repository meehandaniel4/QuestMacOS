package dev.questmac.core

/**
 * The wanted monitors, and when the Mac must hear about them. Every change goes through here;
 * the Mac always gets the complete state, never single commands. Times are in milliseconds.
 */
class MonitorsModel(start: Layout) {
    var layout = start; private set
    /** The Mac's latest report. */
    var mac: MacMonitors? = null
    private var rev = 0
    private var due: Long? = null
    /** Rises with every change that is worth saving. */
    var changes = 0; private set
    /** Where Main Screen was before it was turned off. */
    private var oldMain: MonitorSpec? = null

    /** The Mac's report is about what we want now, not about something older. */
    val settled get() = due == null && mac?.rev == rev

    val primary: Int? get() = layout.monitors.filter { it.id != MonitorSpec.MAIN }.minOfOrNull { it.id }
    private val max get() = mac?.max ?: DEFAULT_MAX
    val canAdd get() = layout.monitors.size < max
    /** Why nothing can be added, or empty. */
    val whyFull get() = if (canAdd) "" else mac?.why?.ifEmpty { null } ?: "$max monitors is the most this Mac can show at once."

    fun spec(id: Int) = layout.monitors.firstOrNull { it.id == id }
    fun state(id: Int) = mac?.monitors?.firstOrNull { it.id == id }

    /** A new connection counts from the start and hears everything at once. */
    fun connected(now: Long) { rev = 0; mac = null; due = now }
    fun disconnected() { due = null }

    /** The next message, when it is time for one. */
    fun poll(now: Long): ByteArray? {
        if (now < (due ?: return null)) return null
        due = null
        val shown = layout.monitors.filter { !it.hidden }
        val main = layout.mainScreen
        val first = primary ?: MonitorSpec.MAIN
        val spots = Arrange.desktops(shown, layout.home, first)
        // Main Screen has its own switch in the message.
        val own = layout.copy(monitors = layout.monitors.filter { it.id != MonitorSpec.MAIN })
        return Msg.monitors(++rev, own, first, spots, main)
    }

    fun replace(l: Layout, now: Long) { layout = l; changed(now) }

    fun put(m: MonitorSpec, now: Long) {
        if (spec(m.id) == null) return
        replace(layout.copy(monitors = layout.monitors.map { if (it.id == m.id) m else it }), now)
    }

    /** Only the saved file cares about these, not the Mac. */
    fun anchored(uuid: String?, home: Pose = layout.home) { layout = layout.copy(anchor = uuid, home = home); changes++ }

    fun add(now: Long): MonitorSpec? {
        if (!canAdd) return null
        val m = Arc.added(layout.monitors) ?: return null
        replace(layout.copy(monitors = layout.monitors + m), now)
        return m
    }

    fun remove(id: Int, now: Long) {
        if (id == MonitorSpec.MAIN) { if (layout.mainScreen) toggleMain(now); return }
        replace(layout.copy(monitors = layout.monitors.filter { it.id != id }), now)
    }

    /** Shows or hides the MacBook's own screen. Returns false when there is no room for it. */
    fun toggleMain(now: Long): Boolean {
        if (layout.mainScreen) {
            oldMain = spec(MonitorSpec.MAIN)
            replace(layout.copy(mainScreen = false, monitors = layout.monitors.filter { it.id != MonitorSpec.MAIN }), now)
            return true
        }
        if (!canAdd) return false
        replace(layout.copy(mainScreen = true, monitors = layout.monitors + (oldMain ?: newMain() ?: return false)), now)
        return true
    }

    private fun newMain(): MonitorSpec? {
        val p = mac?.mainPoints ?: Points.fit(1470f, 956f)
        // Placed like a 1920 wide monitor, which makes it as wide as the center one.
        val spot = Arc.added(layout.monitors, points = Points.fit(1920f, 1920 / p.aspect)) ?: return null
        return spot.copy(id = MonitorSpec.MAIN, name = "Main Screen", points = p, height = spot.width / p.aspect)
    }

    private fun changed(now: Long) { changes++; due = now + SETTLE }

    companion object {
        const val DEFAULT_MAX = 6
        /** Several quick changes become one message. */
        const val SETTLE = 150L
    }
}
