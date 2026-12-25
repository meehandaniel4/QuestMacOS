package dev.questmac

import android.view.Surface
import dev.questmac.core.Chrome
import dev.questmac.core.Edit
import dev.questmac.core.Frame
import dev.questmac.core.Hand
import dev.questmac.core.Layout
import dev.questmac.core.Arc
import dev.questmac.core.MacClient
import dev.questmac.core.MacMonitors
import dev.questmac.core.MonitorSpec
import dev.questmac.core.MonitorsModel
import dev.questmac.core.Msg
import dev.questmac.core.Points
import dev.questmac.core.Pose
import dev.questmac.core.Quad
import dev.questmac.core.Quat
import dev.questmac.core.Region
import dev.questmac.core.Resize
import dev.questmac.core.ResizeMode
import dev.questmac.core.StreamInfo
import dev.questmac.core.Target
import dev.questmac.core.Vec3
import dev.questmac.core.Views
import kotlin.math.roundToInt

/** Every monitor in the room: its place, its picture, its glass, and dragging. Belongs to the XR thread. */
class Monitors(private val xr: () -> XrHost, private val file: LayoutFile, private val client: () -> MacClient?, private val openMenu: (Int) -> Unit) {
    companion object {
        /** Pointer targets: a monitor's picture, and the glass around it. */
        const val CONTENT = 1000
        const val GLASS = 2000
        private const val PILLS_ONLY = 99
        // Layers. Pictures use 1000 and up, see VideoLayers.
        private const val FRAME_LAYER = 100
        private const val TOAST_LAYER = 250
        private const val TOAST_TIME = 4000L
    }

    val model = MonitorsModel(file.load() ?: Layout(LayoutFile.CURRENT, "Current", Arc.standard()))
    val room = Room(xr, model)
    private val video = VideoLayers(xr) { say(null, it) }
    private val views = Views()
    private val frames = HashMap<Int, FrameView>()
    /** Where each picture is right now, for pointing. */
    private val shown = HashMap<Int, Quad>()
    private val looks = HashMap<Int, Pair<FrameLook, Quad>>()
    private var edit: Edit? = null
    private var hands: List<Hand> = emptyList()
    private var hover: Pair<Int, Spot?> = -1 to null
    private var active: Int? = null
    private var sentViews: Map<Int, Int>? = null
    private var viewsAt = 0L
    private var savedChange = model.changes
    private var saveAt: Long? = null
    private var head: Pose? = null
    private var now = 0L

    private class Toast(val monitor: Int?, val until: Long)
    private var toast: Toast? = null
    private var toastAt: Quad? = null

    // MARK: connection

    fun connected() {
        model.connected(now)
        sentViews = null
        active = null
    }
    fun disconnected() { model.disconnected(); active = null }

    fun onMonitors(m: MacMonitors) {
        val old = model.mac
        model.mac = m
        for (s in m.monitors) {
            val before = old?.monitors?.firstOrNull { it.id == s.id }
            if (s.text.isNotEmpty() && s.text != before?.text) say(s.id, s.text)
            if (s.state != before?.state) QuestLog.write("Monitor ${s.id}: ${s.state} ${s.points.width}x${s.points.height} ${s.text}")
        }
        if (m.mainText.isNotEmpty() && m.mainText != old?.mainText && model.layout.mainScreen) say(MonitorSpec.MAIN, m.mainText)
        // Streams that ended while we were away.
        video.streams.filter { model.spec(it) == null }.forEach(video::close)
    }
    fun onStream(i: StreamInfo, c: MacClient) {
        QuestLog.write("Video ${i.stream}: ${i.width}x${i.height} at ${i.fps}, ${i.codec}")
        video.open(i, c)
    }
    fun onStreamStop(id: Int) = video.close(id)
    fun onActive(id: Int?) { active = id }
    /** Any thread. */
    fun submit(stream: Int, f: Frame) = video.submit(stream, f)
    fun onSurface(id: Int, s: Surface) = video.onSurface(id, s)
    fun onSurfaceFailed(id: Int, why: String) { QuestLog.write("Layer $id failed: $why"); video.onSurfaceFailed(id, why) }
    fun closeVideo() = video.streams.forEach(video::close)
    fun closeAll() = video.closeAll()
    fun takeDelays() = video.takeDelays()

    // MARK: each frame

    /** Finish swaps and drags, send what changed, and add everything that can be pointed at. */
    fun update(frame: XrFrame, time: Long, targets: MutableMap<Int, Target>, live: Boolean) {
        now = time
        head = frame.head ?: head
        hands = frame.hands
        video.poll()
        room.frame(frame, now)
        looks.clear()
        shown.clear()
        save()
        // The Mac can start before the headset knows the room.
        model.poll(now)?.let { client()?.send(it) }
        val base = room.base ?: return

        val primary = model.primary ?: model.layout.monitors.firstOrNull()?.id
        for (m in model.layout.monitors) if (!m.hidden) look(base, m, m.id == primary, live)
        if (model.layout.monitors.isEmpty()) {
            val l = FrameLook(null, pills(), null, spotOn(PILLS_ONLY))
            looks[PILLS_ONLY] = l to Quad(base * model.layout.home * Pose(Vec3(0f, 0f, -Arc.DISTANCE)), l.width, l.height)
        }
        for ((id, q) in shown) if (live && video.layer(id) != null) targets[CONTENT + id] = Target(q)
        for ((id, l) in looks) targets[GLASS + id] = Target(l.second) { u, v -> l.first.spot(u, v) != null }
        if (live) sendViews(base)
    }

    private fun look(base: Pose, saved: MonitorSpec, primary: Boolean, live: Boolean) {
        val drag = edit?.takeIf { it.id == saved.id }
        val m = drag?.spec ?: saved
        val shape = Quad(base * m.pose, m.width, m.height)
        val state = model.state(m.id)
        val info = video.shownInfo(m.id)
        // While the Mac is still changing the size, stretch the old picture instead of letting it jump back.
        val settled = drag == null && model.settled && state?.state != "starting"
        val (w, h) = if (info != null && settled) Resize.letterbox(m.width, m.height, Points(info.width, info.height)) else m.width to m.height
        shown[m.id] = shape.copy(width = w, height = h)

        val far = head?.let { (it.position - shape.pose.position).length } ?: 1f
        val chrome = Chrome(m.width, m.height, reach = (Chrome.reachAt(far) * 100).roundToInt() / 100f)
        val card = when {
            video.layer(m.id) != null -> if (w != m.width || h != m.height) Card("", "") else null
            !live -> Card(m.name, "Reconnecting…")
            video.failed(m.id) -> Card(m.name, VideoLayers.FULL)
            m.id == MonitorSpec.MAIN -> Card(m.name, model.mac?.mainText?.ifEmpty { null } ?: "Starting…")
            state?.state == "failed" -> Card(m.name, state.text)
            else -> Card(m.name, "Starting…")
        }
        val l = FrameLook(chrome, if (primary) pills() else null, card, spotOn(m.id))
        looks[m.id] = l to Quad(shape.pose * Pose(Vec3(0f, l.rise, 0f)), l.width, l.height)
    }

    private fun pills() = Pills(model.layout.mainScreen, model.canAdd)
    private fun spotOn(id: Int) = hover.second.takeIf { hover.first == id }

    /** After pointing: move what is being dragged and hand every layer to the headset. */
    fun place(hand: Hand, dt: Float) {
        val base = room.base
        val e = edit
        if (e != null && base != null) e.update(hand.copy(ray = base.inverse * hand.ray), dt)

        val eye = head?.position ?: Vec3(0f, 0f, 0f)
        // Nearer monitors cover the ones behind them.
        val order = looks.entries.sortedByDescending { (it.value.second.pose.position - eye).length }.map { it.key }
        order.forEachIndexed { i, id ->
            val (l, q) = looks.getValue(id)
            val view = frames.getOrPut(id) { FrameView() }
            if (view.draw(l, edit?.let { it.id == id && it.resizing } ?: false, now)) xr().upload(FRAME_LAYER + id, view.bitmap)
            xr().place(FRAME_LAYER + id, q, i * 2)
            video.layer(id)?.let { layer -> xr().place(layer, shown[id], i * 2 + 1) }
        }
        frames.keys.filter { it !in looks }.forEach { frames.remove(it); xr().destroy(FRAME_LAYER + it) }
        for (id in video.streams) if (id !in looks) video.layer(id)?.let { xr().place(it, null) }

        val t = toast
        if (t != null && now > t.until) { toast = null; toastAt = null }
        if (toast != null && toastAt == null) toastAt = placeToast(t?.monitor)
        xr().place(TOAST_LAYER, toastAt, 90)
    }

    /** Hides everything, for the panels before a connection. */
    fun hide() {
        frames.keys.forEach { xr().destroy(FRAME_LAYER + it) }
        frames.clear()
        looks.clear()
        shown.clear()
        xr().place(TOAST_LAYER, null)
        edit = null
    }

    private fun sendViews(base: Pose) {
        val h = head ?: return
        if (now - viewsAt < 200) return
        val l = views.levels(h, model.layout.monitors.filter { !it.hidden }.associate { it.id to Quad(base * it.pose, it.width, it.height) }, active, now)
        if (l == sentViews) return
        viewsAt = now
        sentViews = l
        client()?.send(Msg.view(l))
    }

    private fun save() {
        if (model.changes != savedChange) { savedChange = model.changes; saveAt = now + 1000 }
        if (now >= (saveAt ?: return)) saveNow()
    }
    fun saveNow() { if (saveAt != null || model.changes != savedChange) { saveAt = null; savedChange = model.changes; file.save(model.layout) } }

    // MARK: pointing

    fun surface(target: Int): Quad? = if (target >= GLASS) looks[target - GLASS]?.second else shown[target - CONTENT]
    fun hover(target: Int?, u: Float, v: Float) {
        // A drag keeps its handle lit even when the hand gets ahead of it.
        if (edit != null) return
        hover = if (target != null && target >= GLASS) (target - GLASS) to looks[target - GLASS]?.first?.spot(u, v) else -1 to null
    }

    fun down(id: Int, u: Float, v: Float, hand: Hand) {
        when (val spot = looks[id]?.first?.spot(u, v)) {
            Spot.MainScreen -> toggleMain()
            Spot.Add -> add()
            is Spot.Part -> if (spot.region == Region.Dot) openMenu(id) else drag(id, spot.region, hand)
            null -> {}
        }
    }

    private fun drag(id: Int, region: Region, hand: Hand) {
        val base = room.base ?: return
        val m = model.spec(id) ?: return
        val ray = base.inverse * hand.ray
        val eye = base.inverse * (head ?: return)
        val at = m.shape.hit(ray) ?: return
        // Holding the grip, or pinching with the other hand too, turns the monitor with the hand.
        val free = (hand.kind == Hand.CONTROLLER && hand.scroll) || hands.any { it != hand && it.select }
        edit = Edit.begin(m, region, ray, at.u, at.v, eye, free)
        hover = id to Spot.Part(region)
    }

    fun up() {
        val e = edit ?: return
        edit = null
        val m = e.finish()
        QuestLog.write("Monitor ${m.id} ${if (e.resizing) "resized to %.2f by %.2f m, %d by %d points".format(java.util.Locale.US, m.width, m.height, m.points.width, m.points.height) else "moved"}")
        model.put(m, now)
        head?.let(room::homeIs)
    }

    // MARK: actions

    fun add() {
        val m = model.add(now)
        if (m == null) say(model.primary, model.whyFull) else QuestLog.write("Added monitor ${m.id}")
    }
    fun toggleMain() {
        if (!model.toggleMain(now)) say(model.primary, model.whyFull)
        else {
            QuestLog.write("Main Screen ${model.layout.mainScreen}")
            model.mac?.let { if (model.layout.mainScreen && !it.mainAvailable && it.mainText.isNotEmpty()) say(MonitorSpec.MAIN, it.mainText) }
        }
    }
    fun remove(id: Int) {
        QuestLog.write("Removed monitor $id")
        model.remove(id, now)
        // The Mac ends the video. Without one there is nobody to do it.
        if (client() == null) video.close(id)
    }
    /** Turns it to face the person, without any tilt sideways. */
    fun straighten(id: Int) {
        val eye = (room.base ?: return).inverse * (head ?: return)
        model.spec(id)?.let { model.put(it.copy(pose = it.pose.copy(rotation = Quat.facing(eye.position - it.pose.position)), placed = true), now) }
    }
    fun toggleMode(id: Int) { model.spec(id)?.let { model.put(it.copy(mode = if (it.mode == ResizeMode.SCALE) ResizeMode.RESOLUTION else ResizeMode.SCALE), now) } }
    fun toggleLock(id: Int) { model.spec(id)?.let { model.put(it.copy(lockRatio = !it.lockRatio), now) } }
    fun recenter() { head?.let(room::recenter) }
    fun onRecenter() = room.onRecenter(head)

    /** One line near a monitor, or in front of the person, for a few seconds. */
    fun say(id: Int?, text: String) {
        QuestLog.write("Said: $text")
        xr().upload(TOAST_LAYER, FrameView.toast(text))
        toast = Toast(id, now + TOAST_TIME)
        toastAt = null
    }

    private fun placeToast(id: Int?): Quad? {
        val q = id?.let(shown::get)
        if (q != null) return Quad(q.pose * Pose(Vec3(0f, -q.height / 2 + FrameView.TOAST_HEIGHT, 0.03f)), FrameView.TOAST_WIDTH, FrameView.TOAST_HEIGHT)
        return head?.let { Quad.inFront(it, FrameView.TOAST_WIDTH, FrameView.TOAST_HEIGHT, 0.9f, drop = 0.18f) }
    }
}
