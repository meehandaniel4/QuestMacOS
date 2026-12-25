package dev.questmac

import android.graphics.Color
import android.util.Log
import android.view.Surface
import dev.questmac.core.Frame
import dev.questmac.core.Identity
import dev.questmac.core.MacClient
import dev.questmac.core.Msg
import dev.questmac.core.PointerLogic
import dev.questmac.core.PointerSink
import dev.questmac.core.Pose
import dev.questmac.core.Quad
import dev.questmac.core.Target
import dev.questmac.core.StreamInfo
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.max

/**
 * Everything the person sees and does. State belongs to the XR thread; other threads
 * hand over work with post(), which runs at the start of the next frame.
 */
class Workspace(private val store: MacStore, private val firstHost: String?, private val xr: () -> XrHost) : XrHost.Events {
    private companion object {
        const val MONITOR = 0
        const val PANEL = 1
        const val OPTIONS = 2
        const val CURSOR = 3
        const val DISTANCE = 1.3f
        const val WIDTH = 1.25f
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
    private var optionsOpen = false
    private var statsLine = ""
    @Volatile private var client: MacClient? = null
    @Volatile private var paused = false

    private var head: Pose? = null
    private var monitor: Quad? = null
    private var panelAt: Quad? = null
    private var info: StreamInfo? = null
    private var surface: Surface? = null
    private var surfaceSize = 0 to 0
    @Volatile private var decoder: VideoDecoder? = null
    private var framesSeen = 0
    private var statsAt = 0L
    private var hoverButton = -1
    private var pressedButton = -1
    private var menuWas = false
    private val panel = Panel()

    // MARK: headset events

    override fun onReady() {
        xr().upload(OPTIONS, Panel.dot(64, Color.argb(230, 255, 255, 255), Color.argb(120, 0, 0, 0)))
        xr().upload(CURSOR, Panel.dot(64, Color.argb(255, 255, 255, 255), Color.argb(200, 0, 0, 0)))
        (firstHost?.let { store.at(it) } ?: store.last?.let(store::saved))?.let(::connect)
    }

    override fun onNote(text: String) { Log.i("QuestMac", text) }
    override fun onEnded(error: String?) {}
    override fun onFocus(focused: Boolean) { if (!focused) { pointer.release(); releaseKeys() } }

    override fun onFrame(frame: XrFrame) {
        while (true) (inbox.poll() ?: break)()
        val now = now()
        head = frame.head ?: head
        if (phase == Phase.RECONNECTING && now >= retryAt && client == null && !paused) target?.let(::connect)
        if (frame.menu && !menuWas && phase == Phase.STREAMING) toggleOptions()
        menuWas = frame.menu
        if (now - statsAt >= 1000) updateStats(now)

        if (monitor == null && info != null) head?.let { h -> monitor = placeMonitor(h, info!!) }
        val showPanel = phase != Phase.STREAMING || optionsOpen || notice != null
        if (!showPanel) panelAt = null
        else if (panelAt == null) head?.let { panelAt = Quad.inFront(it, 0.6f, 0.4f, 0.85f, drop = if (monitor != null) 0.22f else 0.05f) }

        val m = monitor
        val dot = m?.let { Quad(Pose(it.at(0.5f, 1f) + it.pose.rotation.rotate(dev.questmac.core.Vec3(0f, -0.05f, 0f)), it.pose.rotation), 0.05f, 0.05f) }
        val targets = HashMap<Int, Target>()
        if (phase == Phase.STREAMING) { m?.let { targets[MONITOR] = Target(it) }; dot?.let { targets[OPTIONS] = Target(it) } }
        panelAt?.let { targets[PANEL] = Target(it) }
        pointer.update(frame.hands, targets, frame.dt)

        panelAt?.let { if (panel.draw(content(), hoverButton)) xr().upload(PANEL, panel.bitmap) }
        xr().place(MONITOR, m.takeIf { info != null }, 0)
        xr().place(OPTIONS, dot?.let { it.copy(width = 0.022f, height = 0.022f) }.takeIf { phase == Phase.STREAMING }, 1)
        xr().place(PANEL, panelAt, 2)
        xr().place(CURSOR, cursor, 3)
    }

    private fun placeMonitor(h: Pose, i: StreamInfo) = Quad.inFront(h, WIDTH, WIDTH * i.height / i.width, DISTANCE)

    private fun toggleOptions() { optionsOpen = !optionsOpen; panelAt = null }

    // MARK: pointing

    private var cursor: Quad? = null
    private val pointer = PointerLogic(object : PointerSink {
        override fun hover(target: Int?, u: Float, v: Float) {
            val quad = when (target) { MONITOR -> monitor; PANEL -> panelAt; else -> null }
            hoverButton = if (target == PANEL) panel.buttonAt(u, v) else -1
            // Same apparent size at any distance.
            cursor = quad?.let { q -> val p = q.at(u, v, 0.004f); val s = 0.011f * max(0.3f, (p - (head?.position ?: p)).length); Quad(Pose(p, q.pose.rotation), s, s) }
        }
        override fun move(target: Int, u: Float, v: Float) { if (target == MONITOR) client?.send(Msg.pointer(0, 0, 0, u, v)) }
        override fun down(target: Int, button: Int, u: Float, v: Float) {
            when (target) {
                MONITOR -> client?.send(Msg.pointer(0, 1, button, u, v))
                PANEL -> pressedButton = panel.buttonAt(u, v)
                OPTIONS -> toggleOptions()
            }
        }
        override fun up(target: Int, button: Int, u: Float, v: Float) {
            when (target) {
                MONITOR -> client?.send(Msg.pointer(0, 2, button, u, v))
                PANEL -> { val b = panel.buttonAt(u, v); if (b >= 0 && b == pressedButton) content().buttons.getOrNull(b)?.action?.invoke(); pressedButton = -1 }
            }
        }
        override fun scroll(target: Int, dx: Float, dy: Float) {
            val q = monitor ?: return
            val i = info ?: return
            // Slightly faster than the hand, or long pages take forever.
            val points = i.width / q.width * 0.75f * 2f
            if (target == MONITOR) client?.send(Msg.scroll(dx * points, dy * points))
        }
    })

    // MARK: keyboard and mouse paired to the headset (called on the main thread)

    private val keysDown = HashSet<Int>()
    val takesKeys get() = client != null && info != null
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
        if (phase != Phase.RECONNECTING) phase = Phase.CONNECTING
        lateinit var c: MacClient
        c = MacClient(mac.address, store.me, mac.id.ifEmpty { null }, store, object : MacClient.Events {
            private fun mine(work: () -> Unit) = post { if (client === c) work() }
            override fun onPairing(mac: Identity, code: String) = mine { phase = Phase.PAIRING; this@Workspace.code = code; confirmed = false }
            override fun onConnected(mac: Identity) = mine {
                store.last = mac.id
                target?.let { t -> store.remember(mac.id, t.address); target = t.copy(id = mac.id, name = mac.name) }
                phase = Phase.STREAMING
                notice = "Waiting for the Mac's screen…"
            }
            override fun onStream(info: StreamInfo) = mine { openStream(info, c) }
            override fun onStreamStop(stream: Int) = mine { closeDecoder() }
            override fun onFrame(stream: Int, frame: Frame) { if (client === c) decoder?.submit(frame) }
            override fun onNotice(text: String) = mine { notice = text }
            override fun onClosed(reason: String) = mine { closed(reason, c.endedByMac) }
        })
        client = c
        c.start()
    }

    private fun openStream(i: StreamInfo, c: MacClient) {
        info = i
        notice = null
        monitor = monitor?.let { it.copy(height = it.width * i.height / i.width) }
        if (surface != null && surfaceSize == i.width to i.height) openDecoder(c)
        else { closeDecoder(); surface = null; surfaceSize = i.width to i.height; xr().createSurface(MONITOR, i.width, i.height) }
    }

    override fun onSurface(id: Int, surface: Surface) { this.surface = surface; client?.let(::openDecoder) }

    private fun openDecoder(c: MacClient) {
        closeDecoder()
        val i = info ?: return
        decoder = VideoDecoder(i.width, i.height, surface ?: return) { c.requestKeyframe() }.also { it.macTimeUs = c::macTimeUs }
    }

    private fun closeDecoder() { val d = decoder; decoder = null; d?.stop() }
    override fun onSurfacesLost() { client?.close(); closeDecoder() }

    private fun closed(reason: String, ended: Boolean) {
        client = null
        closeDecoder()
        val known = target?.let { store.secret(it.id) != null } ?: false
        if (known && !ended && "pair again" !in reason && "version" !in reason) {
            // Keep the monitor where it is and come back by ourselves.
            phase = Phase.RECONNECTING
            failure = reason
            retryAt = now() + 700
        } else { phase = Phase.FAILED; failure = reason; info = null }
    }

    private fun disconnect() {
        val c = client
        client = null
        c?.close()
        closeDecoder()
        info = null; monitor = null; target = null; notice = null; optionsOpen = false; panelAt = null
        phase = Phase.SEARCHING
    }

    /** The headset was taken off or another app opened. */
    fun pause() { paused = true; releaseKeys(); client?.close("Paused") }
    fun resume() { paused = false }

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
                    target?.let { t -> button("Try again", true) { if ("pair again" in failure) store.forget(t.id); phase = Phase.CONNECTING; connect(t) } },
                    button("Choose a Mac") { disconnect() },
                ),
            )
            Phase.STREAMING -> PanelContent(
                notice?.let { "One thing to fix" }?.takeIf { info != null || "…" !in notice!! } ?: name, notice ?: statsLine,
                buttons = listOfNotNull(
                    if (info != null) button("Move monitor in front of me", true) { monitor = null; optionsOpen = false; notice = null } else null,
                    if (info != null) button("Close") { optionsOpen = false; notice = null } else null,
                    button("Disconnect") { disconnect() },
                ),
            )
        }
    }

    private fun updateStats(now: Long) {
        val seconds = (now - statsAt) / 1000.0
        statsAt = now
        val c = client ?: return
        val delays = decoder?.takeDelays() ?: return
        val fps = delays.size / seconds
        val p50 = delays.getOrNull(delays.size / 2)
        val p95 = delays.getOrNull((delays.size * 0.95).toInt())
        fun ms(v: Double?) = v?.let { String.format(Locale.US, "%.0f", it) } ?: "–"
        // Drawing the panel every second is only worth it while it's open.
        if (optionsOpen) statsLine = String.format(Locale.US, "%.0f new frames a second\nDelay from Mac screen to headset decoder: %s ms typical, %s ms slowest 5%%\nWi-Fi round trip: %.1f ms, frames lost: %d", fps, ms(p50), ms(p95), c.roundTripMs, c.lostFrames)
        val json = String.format(Locale.US, "{\"fps\":%.1f,\"delayP50\":%s,\"delayP95\":%s,\"rtt\":%.2f,\"lost\":%d,\"resends\":%d}", fps, ms(p50).replace("–", "null"), ms(p95).replace("–", "null"), c.roundTripMs, c.lostFrames, c.resends)
        c.send(Msg.stats(json))
        Log.i("QuestMac", "stats $json")
    }

    private fun now() = System.nanoTime() / 1_000_000
}
