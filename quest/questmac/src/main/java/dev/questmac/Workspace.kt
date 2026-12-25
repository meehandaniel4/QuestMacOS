package dev.questmac

import android.graphics.Color
import android.view.Surface
import dev.questmac.core.Frame
import dev.questmac.core.Hand
import dev.questmac.core.Identity
import dev.questmac.core.MacClient
import dev.questmac.core.MacMonitors
import dev.questmac.core.MacStatus
import dev.questmac.core.MonitorSpec
import dev.questmac.core.Msg
import dev.questmac.core.PointerLogic
import dev.questmac.core.PointerSink
import dev.questmac.core.Pose
import dev.questmac.core.Problem
import dev.questmac.core.Quad
import dev.questmac.core.ResizeMode
import dev.questmac.core.StreamInfo
import dev.questmac.core.Target
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.max
import org.json.JSONObject

/**
 * Everything the person sees and does. State belongs to the XR thread; other threads
 * hand over work with post(), which runs at the start of the next frame.
 */
class Workspace(
    private val store: MacStore, layouts: LayoutFile, private val firstHost: String?, private val health: () -> String, private val xr: () -> XrHost,
) : XrHost.Events {
    private companion object {
        const val PANEL = 1
        const val CURSOR = 3
        const val PANEL_WIDTH = 0.6f
        /** The menu that isn't about one monitor. */
        const val GENERAL = -1
        /** The headset itself, where adb puts the Mac when a cable is plugged in. See Cable.swift. */
        val USB = java.net.InetSocketAddress("127.0.0.1", 47820)
    }

    private enum class Phase { SEARCHING, CONNECTING, PAIRING, STREAMING, RECONNECTING, FAILED }

    private val inbox = ConcurrentLinkedQueue<() -> Unit>()
    fun post(work: () -> Unit) { inbox += work }

    private var phase = Phase.SEARCHING
    private var macs: List<FoundMac> = emptyList()
    private var target: FoundMac? = null
    private var failure = ""
    private var notice: String? = null
    private var code = ""
    private var confirmed = false
    private var retryAt = 0L
    /** The open panel: one monitor's, the general one, or none. */
    private var menu: Int? = null
    private var needsPairing = false
    private var statsLine = ""
    @Volatile private var client: MacClient? = null
    @Volatile private var paused = false

    private var head: Pose? = null
    private var panelAt: Quad? = null
    private val monitors = Monitors(xr, layouts, { client.takeIf { phase == Phase.STREAMING } }) { id -> menu = if (menu == id) null else id; panelAt = null }
    private var reports = 0
    private var statsAt = 0L
    private var hoverButton = -1
    private var pressedButton = -1
    private var menuWas = false
    private val panel = Panel()

    // MARK: headset events

    override fun onReady() {
        xr().upload(CURSOR, Panel.dot(64, Color.argb(255, 255, 255, 255), Color.argb(200, 0, 0, 0)))
        (firstHost?.let { store.at(it) } ?: store.last?.let(store::saved))?.let(::connect)
    }

    override fun onNote(text: String) = QuestLog.write(text)
    override fun onEnded(error: String?) {}
    override fun onFocus(focused: Boolean) { if (!focused) { pointer.release(); releaseKeys() } }
    override fun onAnchor(request: Int, uuid: String?) = monitors.room.onAnchor(request, uuid)
    override fun onRecenter() = monitors.onRecenter()
    override fun onSurface(id: Int, surface: Surface) = monitors.onSurface(id, surface)
    override fun onSurfaceFailed(id: Int, why: String) = monitors.onSurfaceFailed(id, why)
    override fun onSurfacesLost() { client?.close("The headset closed the app.", "paused"); monitors.closeAll(); monitors.saveNow() }

    override fun onFrame(frame: XrFrame) {
        while (true) (inbox.poll() ?: break)()
        val now = now()
        head = frame.head ?: head
        if (phase == Phase.RECONNECTING && now >= retryAt && client == null && !paused) target?.let(::connect)
        if (frame.menu && !menuWas && phase == Phase.STREAMING) { menu = if (menu == null) GENERAL else null; panelAt = null }
        menuWas = frame.menu
        if (now - statsAt >= 1000) updateStats(now)

        val targets = HashMap<Int, Target>()
        val working = phase == Phase.STREAMING || phase == Phase.RECONNECTING
        if (working) monitors.update(frame, now, targets, phase == Phase.STREAMING)
        // Its monitor may be gone.
        if (menu.let { it != null && it != GENERAL && monitors.model.spec(it) == null }) menu = null
        val showPanel = phase != Phase.STREAMING || menu != null || notice != null
        if (!showPanel) panelAt = null
        else if (panelAt == null) head?.let { panelAt = Quad.inFront(it, PANEL_WIDTH, PANEL_WIDTH * Panel.HEIGHT / Panel.WIDTH, 0.85f, drop = if (working) 0.2f else 0.05f) }
        panelAt?.let { targets[PANEL] = Target(it) }
        pointer.update(frame.hands, targets, frame.dt)

        if (working) monitors.place(pointer.hand, frame.dt) else monitors.hide()
        panelAt?.let { if (panel.draw(content(), hoverButton)) xr().upload(PANEL, panel.bitmap) }
        xr().place(PANEL, panelAt, 100)
        xr().place(CURSOR, cursor, 101)
    }

    // MARK: pointing

    private var cursor: Quad? = null
    private val pointer: PointerLogic = PointerLogic(object : PointerSink {
        /** The monitor whose picture this is, or null. */
        private fun content(target: Int) = (target - Monitors.CONTENT).takeIf { target in Monitors.CONTENT until Monitors.GLASS }
        override fun hover(target: Int?, u: Float, v: Float) {
            hoverButton = if (target == PANEL) panel.buttonAt(u, v) else -1
            monitors.hover(target, u, v)
            val quad = when (target) { null -> null; PANEL -> panelAt; else -> monitors.surface(target) }
            // Same apparent size at any distance.
            cursor = quad?.let { q -> val p = q.at(u, v, 0.004f); val s = 0.011f * max(0.3f, (p - (head?.position ?: p)).length); Quad(Pose(p, q.pose.rotation), s, s) }
        }
        override fun move(target: Int, u: Float, v: Float) { content(target)?.let { client?.send(Msg.pointer(it, 0, 0, u, v)) } }
        override fun down(target: Int, button: Int, u: Float, v: Float) {
            when {
                target == PANEL -> pressedButton = panel.buttonAt(u, v)
                target >= Monitors.GLASS -> if (button == 0) monitors.down(target - Monitors.GLASS, u, v, hand())
                else -> content(target)?.let { client?.send(Msg.pointer(it, 1, button, u, v)) }
            }
        }
        override fun up(target: Int, button: Int, u: Float, v: Float) {
            when {
                target == PANEL -> { val b = panel.buttonAt(u, v); if (b >= 0 && b == pressedButton) content().buttons.getOrNull(b)?.action?.invoke(); pressedButton = -1 }
                target >= Monitors.GLASS -> monitors.up()
                else -> content(target)?.let { client?.send(Msg.pointer(it, 2, button, u, v)) }
            }
        }
        override fun scroll(target: Int, dx: Float, dy: Float) {
            val m = content(target)?.let(monitors.model::spec) ?: return
            // Faster than the hand, or long pages take forever.
            val points = m.points.width / m.width * 2f
            client?.send(Msg.scroll(dx * points, dy * points))
        }
    })
    private fun hand(): Hand = pointer.hand

    // MARK: keyboard and mouse paired to the headset (called on the main thread)

    private val keysDown = HashSet<Int>()
    val takesKeys get() = client != null && phase == Phase.STREAMING
    fun key(code: Int, state: Int) {
        synchronized(keysDown) { if (state == 0) keysDown -= code else keysDown += code }
        client?.send(Msg.key(code, state))
    }
    fun mouseMove(dx: Float, dy: Float) { client?.send(Msg.mouseMove(dx, dy)) }
    fun mouseButton(button: Int, down: Boolean) { client?.send(Msg.mouseButton(button, down)) }
    fun mouseScroll(dx: Float, dy: Float) { client?.send(Msg.scroll(dx, dy)) }
    fun releaseKeys() = synchronized(keysDown) { keysDown.forEach { client?.send(Msg.key(it, 0)) }; keysDown.clear() }

    // MARK: connection

    fun found(list: List<FoundMac>) = post {
        macs = list
        val t = target ?: return@post
        // Follow the Mac if its address changed.
        list.firstOrNull { it.id == t.id }?.let { if (it.address != t.address) { target = it; retryAt = 0 } }
    }

    private fun connect(mac: FoundMac) {
        target = mac
        if (phase != Phase.RECONNECTING) QuestLog.write("Connecting")
        if (phase != Phase.RECONNECTING) phase = Phase.CONNECTING
        lateinit var c: MacClient
        c = MacClient(mac.address, store.me, mac.id.ifEmpty { null }, store, object : MacClient.Events {
            private fun mine(work: () -> Unit) = post { if (client === c) work() }
            override fun onPairing(mac: Identity, code: String) = mine { phase = Phase.PAIRING; this@Workspace.code = code; confirmed = false }
            override fun onConnected(mac: Identity) = mine {
                store.last = mac.id
                target?.let { t -> store.remember(mac.id, t.address); target = t.copy(id = mac.id, name = mac.name) }
                phase = Phase.STREAMING
                notice = null
                panelAt = null
                QuestLog.write("Connected over ${if (c.onCable) "USB" else "Wi-Fi"}, ${health()}")
                QuestLog.attach(c::send)
                monitors.connected()
            }
            override fun onStream(info: StreamInfo) = mine { monitors.onStream(info, c) }
            override fun onStreamStop(stream: Int) = mine { monitors.onStreamStop(stream) }
            override fun onFrame(stream: Int, frame: Frame) { if (client === c) monitors.submit(stream, frame) }
            override fun onNotice(text: String) = mine { QuestLog.write("The Mac says: $text"); notice = text; panelAt = null }
            override fun onMonitors(state: MacMonitors) = mine { monitors.onMonitors(state) }
            override fun onStatus(status: MacStatus) = mine { QuestLog.write("Mac: $status") }
            override fun onActive(monitor: Int?) = mine { monitors.onActive(monitor) }
            override fun onClosed(reason: String, bye: String?) = mine { closed(reason, bye, c.endedByMac) }
        }, cable = USB)
        client = c
        c.start()
    }

    private fun closed(reason: String, bye: String?, ended: Boolean) {
        if (phase != Phase.RECONNECTING || reason != failure) QuestLog.write("Closed: $reason")
        QuestLog.detach()
        client = null
        menu = null
        pointer.release()
        monitors.disconnected()
        failure = reason
        needsPairing = bye == "forgotten" || Problem.PAIRING_LOST.code in reason
        val known = target?.let { store.secret(it.id) != null } ?: false
        if (known && !ended && !needsPairing && Problem.VERSION.code !in reason) {
            // Keep the monitors where they are and come back by ourselves.
            phase = Phase.RECONNECTING
            retryAt = now() + 700
        } else { phase = Phase.FAILED; panelAt = null; monitors.closeVideo() }
    }

    private fun disconnect() {
        val c = client
        client = null
        c?.close()
        QuestLog.write("Disconnected by the person")
        QuestLog.detach()
        monitors.disconnected()
        monitors.closeVideo()
        target = null; notice = null; menu = null; panelAt = null
        phase = Phase.SEARCHING
    }

    /** The headset was taken off or another app opened. The Mac removes the monitors; macOS remembers their windows. */
    fun pause() { paused = true; QuestLog.write("Paused"); releaseKeys(); client?.close("Paused", "paused") }
    fun resume() { paused = false; QuestLog.write("Resumed") }

    // MARK: panel

    private fun content(): PanelContent {
        val name = target?.name ?: "your Mac"
        fun button(label: String, primary: Boolean = false, action: () -> Unit) = PanelContent.Button(label, primary, action)
        return when (phase) {
            Phase.SEARCHING ->
                if (macs.isEmpty()) PanelContent("Looking for your Mac…", "Open QuestMac on your Mac and keep both on the same Wi-Fi.\n\nIf it doesn't show up, look for QuestMac in the Mac's menu bar, and check that your Wi-Fi isn't a guest network.")
                else PanelContent("Choose a Mac", "", buttons = macs.take(4).map { m -> button(m.name, macs.size == 1) { connect(m) } })
            Phase.CONNECTING -> PanelContent("Connecting to $name…", "", buttons = listOf(button("Cancel") { disconnect() }))
            Phase.PAIRING -> PanelContent(
                "Does $name show this code?", if (confirmed) "Now click Codes Match on the Mac." else "Continue only if both codes are the same.",
                code.take(3) + " " + code.drop(3),
                listOfNotNull(if (confirmed) null else button("Codes match", true) { confirmed = true; client?.confirmPairing() }, button("Cancel") { disconnect() }),
            )
            Phase.RECONNECTING -> PanelContent("Reconnecting to $name…", failure, buttons = listOf(button("Choose another Mac") { disconnect() }))
            Phase.FAILED -> PanelContent(
                "Not connected", failure,
                buttons = listOfNotNull(
                    target?.let { t -> button("Try again", true) { if (needsPairing) store.forget(t.id); phase = Phase.CONNECTING; connect(t) } },
                    button("Choose a Mac") { disconnect() },
                ),
            )
            Phase.STREAMING -> {
                val id = menu
                val m = id?.let(monitors.model::spec)
                val n = notice
                val close = button("Close") { menu = null; notice = null }
                when {
                    n != null -> PanelContent("One thing to fix", n, buttons = listOf(close, button("Disconnect") { disconnect() }))
                    m != null -> PanelContent(m.name, "", buttons = listOfNotNull(
                        button("Turn it toward me") { monitors.straighten(m.id) },
                        // The MacBook's own screen has a fixed shape.
                        if (m.id == MonitorSpec.MAIN) null else button(if (m.mode == ResizeMode.SCALE) "Resizing: everything gets bigger" else "Resizing: more space, same text size") { monitors.toggleMode(m.id) },
                        if (m.id == MonitorSpec.MAIN) null else button(if (m.lockRatio) "Shape: locked" else "Shape: free") { monitors.toggleLock(m.id) },
                        button(if (m.id == MonitorSpec.MAIN) "Turn Main Screen off" else "Remove this monitor") { menu = null; monitors.remove(m.id) },
                        button("More…") { menu = GENERAL },
                        close,
                    ))
                    else -> PanelContent(name, statsLine, buttons = listOf(
                        button("Move everything in front of me", true) { menu = null; monitors.recenter() },
                        button("Disconnect and restore the Mac's displays") { disconnect() },
                        close,
                    ))
                }
            }
        }
    }

    private fun updateStats(now: Long) {
        val seconds = (now - statsAt) / 1000.0
        statsAt = now
        val c = client ?: return
        if (phase != Phase.STREAMING) return
        fun ms(v: Double?) = v?.let { String.format(Locale.US, "%.0f", it) } ?: "–"
        val streams = JSONObject()
        val lines = ArrayList<String>()
        for ((id, delays) in monitors.takeDelays().toSortedMap()) {
            val p50 = delays.getOrNull(delays.size / 2)
            val p95 = delays.getOrNull((delays.size * 0.95).toInt())
            val fps = delays.size / seconds
            streams.put("$id", JSONObject().put("fps", (fps * 10).toInt() / 10.0).put("delayP50", p50?.toInt() ?: JSONObject.NULL).put("delayP95", p95?.toInt() ?: JSONObject.NULL).put("lost", c.stats(id).first))
            lines += String.format(Locale.US, "%s: %.0f fps, delay %s ms, slowest %s ms", monitors.model.spec(id)?.name ?: "$id", fps, ms(p50), ms(p95))
        }
        // Drawing the panel every second is only worth it while it's open.
        if (menu == GENERAL) statsLine = (lines + String.format(Locale.US, "Over %s, round trip %.1f ms, frames lost %d", if (c.onCable) "USB" else "Wi-Fi", c.roundTripMs, c.lostFrames)).joinToString("\n")
        val json = JSONObject().put("rtt", (c.roundTripMs * 100).toInt() / 100.0).put("lost", c.lostFrames).put("resends", c.resends).put("streams", streams)
        c.send(Msg.stats(json.toString()))
        // Often enough to see a trend, seldom enough to keep the log short.
        if (reports++ % 10 == 0) QuestLog.write("$json, ${health()}")
    }

    private fun now() = System.nanoTime() / 1_000_000
}
