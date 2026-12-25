package dev.questmac.core

import java.util.UUID
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.json.JSONArray
import org.json.JSONObject

/** Everything remembered about one monitor. Poses are relative to the layout's base, see Room. */
data class MonitorSpec(
    val id: Int, val name: String, val points: Points, val pose: Pose, val width: Float, val height: Float,
    val curve: Float = 0f, val opacity: Float = 1f, val brightness: Float = 1f,
    val locked: Boolean = false, val follow: Boolean = false, val hidden: Boolean = false,
    val lockRatio: Boolean = false, val mode: ResizeMode = ResizeMode.SCALE,
    /** True once the person moved or resized it. Helpers never touch such a monitor. */
    val placed: Boolean = false,
) {
    val shape get() = shape(pose, width, height, curve)

    companion object {
        /** The MacBook's own screen. Virtual monitors use 1 to 31. */
        const val MAIN = 0
        const val MAX_ID = 31
    }
}

data class Layout(
    val id: String, val name: String, val monitors: List<MonitorSpec>, val mainScreen: Boolean = false,
    /** Spatial anchor this layout's poses hang from, or null if none could be saved. */
    val anchor: String? = null,
    /** Where the head was, relative to the base, so the layout can open in another room. */
    val home: Pose = Pose(Vec3(0f, 0f, 0f)),
) {
    /** Where the base must stand in the room so this layout is in front of someone at [head]. */
    fun baseFor(head: Pose) = head.level * home.inverse

    fun json(): JSONObject = JSONObject().put("v", 1).put("id", id).put("name", name).put("mainScreen", mainScreen)
        .put("anchor", anchor ?: JSONObject.NULL).put("home", pose(home))
        .put("monitors", JSONArray(monitors.map { m ->
            JSONObject().put("id", m.id).put("name", m.name).put("w", m.points.width).put("h", m.points.height).put("pose", pose(m.pose))
                .put("width", m.width.toDouble()).put("height", m.height.toDouble()).put("curve", m.curve.toDouble())
                .put("opacity", m.opacity.toDouble()).put("brightness", m.brightness.toDouble()).put("locked", m.locked).put("follow", m.follow)
                .put("hidden", m.hidden).put("lockRatio", m.lockRatio).put("mode", m.mode.name.lowercase()).put("placed", m.placed)
        }))

    companion object {
        private fun pose(p: Pose) = JSONArray(listOf(p.position.x, p.position.y, p.position.z, p.rotation.x, p.rotation.y, p.rotation.z, p.rotation.w).map { it.toDouble() })
        private fun pose(a: JSONArray?): Pose {
            if (a == null || a.length() != 7) throw ProtocolException("Bad pose")
            val f = FloatArray(7) { i -> a.getDouble(i).toFloat().also { if (!it.isFinite()) throw ProtocolException("Bad pose") } }
            val q = Quat(f[3], f[4], f[5], f[6])
            if (abs(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w - 1) > 0.1f) throw ProtocolException("Bad pose")
            return Pose(Vec3(f[0], f[1], f[2]), q.normalized)
        }

        /** Throws on damaged data. Unknown fields are ignored and missing ones get defaults. */
        fun parse(j: JSONObject): Layout {
            val list = j.getJSONArray("monitors")
            return Layout(
                j.getString("id"), j.optString("name", "Layout").take(40),
                (0 until list.length()).map { list.getJSONObject(it) }.map { m ->
                    fun f(k: String, d: Double, lo: Float, hi: Float) = m.optDouble(k, d).toFloat().let { if (it.isFinite()) it.coerceIn(lo, hi) else d.toFloat() }
                    MonitorSpec(
                        m.getInt("id").also { if (it !in 0..MonitorSpec.MAX_ID) throw ProtocolException("Bad monitor") },
                        m.optString("name", "Monitor").take(40), Points.fit(m.getInt("w").toFloat(), m.getInt("h").toFloat()), pose(m.optJSONArray("pose")),
                        f("width", 1.2, Resize.MIN_W, Resize.MAX_W), f("height", 0.675, Resize.MIN_H, Resize.MAX_H), f("curve", 0.0, 0f, 1f),
                        f("opacity", 1.0, 0.2f, 1f), f("brightness", 1.0, 0.2f, 1f), m.optBoolean("locked"), m.optBoolean("follow"), m.optBoolean("hidden"),
                        m.optBoolean("lockRatio"), if (m.optString("mode") == "resolution") ResizeMode.RESOLUTION else ResizeMode.SCALE, m.optBoolean("placed"),
                    )
                }.distinctBy { it.id }, j.optBoolean("mainScreen"), if (j.isNull("anchor")) null else j.optString("anchor").ifEmpty { null },
                j.optJSONArray("home")?.let(::pose) ?: Pose(Vec3(0f, 0f, 0f)),
            )
        }

        fun newId() = UUID.randomUUID().toString()
    }
}

/** The shallow arc from the reference picture, and a sensible spot for each added monitor. */
object Arc {
    const val DISTANCE = 1.3f
    const val GAP = 0.03f
    private const val DEPTH = 0.55f // the arc is centered this far behind the head
    private const val CENTER = 1.1f

    // Every monitor's side edges stand on this circle, so neighbors meet cleanly whatever their widths.
    private fun rim(distance: Float) = hypot(distance + DEPTH, CENTER / 2)
    private fun half(width: Float, distance: Float) = asin(((width + GAP) / 2 / rim(distance)).coerceAtMost(0.95f))

    /** Poses are relative to the head's place, turned only sideways, with -Z straight ahead. */
    private fun on(yaw: Float, width: Float, distance: Float, y: Float = 0f): Pose {
        val r = rim(distance) * cos(half(width - GAP, distance))
        return Pose(Vec3(-r * sin(yaw), y, DEPTH - r * cos(yaw)), Quat.yaw(yaw))
    }

    fun standard(distance: Float = DISTANCE): List<MonitorSpec> {
        val center = MonitorSpec(1, "Center", Points(1920, 1080), on(0f, CENTER, distance), CENTER, 0.62f)
        fun wide(id: Int, name: String) = MonitorSpec(id, name, Points(2560, 1080), center.pose, CENTER / 1920 * 2560, 0.62f) // same text size as the center
        return arrange(listOf(wide(2, "Left"), center, wide(3, "Right")), 1, distance).sortedBy { it.id }
    }

    /** Side by side in the given order, left to right, with [middle] straight ahead. Sizes are kept. */
    fun arrange(order: List<MonitorSpec>, middle: Int, distance: Float = DISTANCE): List<MonitorSpec> {
        val at = order.indexOfFirst { it.id == middle }.coerceAtLeast(0)
        val yaw = FloatArray(order.size)
        for (i in at - 1 downTo 0) yaw[i] = yaw[i + 1] + half(order[i + 1].width, distance) + half(order[i].width, distance)
        for (i in at + 1 until order.size) yaw[i] = yaw[i - 1] - half(order[i - 1].width, distance) - half(order[i].width, distance)
        return order.mapIndexed { i, m -> m.copy(pose = on(yaw[i], m.width, distance)) }
    }

    /** Next to the current monitors on the side with more room, or above when both sides are full. Null when all ids are used. */
    fun added(existing: List<MonitorSpec>, distance: Float = DISTANCE, points: Points = Points(1920, 1080)): MonitorSpec? {
        val id = (1..MonitorSpec.MAX_ID).firstOrNull { i -> existing.none { it.id == i } } ?: return null
        val width = CENTER / 1920 * points.width
        val height = width / points.aspect
        fun make(p: Pose) = MonitorSpec(id, "Monitor $id", points, p, width, height)
        fun yawOf(p: Vec3) = atan2(-p.x, DEPTH - p.z) // left is positive
        val seen = existing.filter { !it.hidden }
        val front = seen.filter { abs(it.pose.position.y) < 0.5f }
        if (front.isEmpty()) return make(on(0f, width, distance))
        val left = front.maxOf { yawOf(it.pose.position) + half(it.width, distance) } + half(width, distance)
        val right = front.minOf { yawOf(it.pose.position) - half(it.width, distance) } - half(width, distance)
        val side = if (left <= -right) left else right
        if (abs(side) < 1.6f) return make(on(side, width, distance))
        // Rows above the middle, each tilted down toward the person.
        val top = seen.filter { abs(it.pose.position.x) < width && it.pose.position.z < 0 }.maxOfOrNull { it.pose.position.y + it.height / 2 } ?: 0f
        return make(Vec3(0f, top + height / 2 + 0.06f, -distance).let { Pose(it, Quat.facing(it * -1f)) })
    }
}

/** Lines up the Mac's desktops the way the monitors stand in the room, so the cursor crosses where you expect. */
object Arrange {
    data class Spot(val id: Int, val x: Int, val y: Int)

    /** [primary] ends up at 0, 0 and gets the menu bar. */
    fun desktops(monitors: List<MonitorSpec>, home: Pose, primary: Int): List<Spot> {
        if (monitors.isEmpty()) return emptyList()
        fun dir(m: MonitorSpec) = home.localPoint(m.pose.position).normalized
        fun up(m: MonitorSpec) = asin(dir(m).y.coerceIn(-1f, 1f))
        fun left(m: MonitorSpec) = dir(m).let { atan2(-it.x, -it.z) }
        val middle = monitors.firstOrNull { it.id == primary } ?: monitors.first()
        // Rows: anything clearly above or below the primary monitor gets its own.
        val rows = monitors.groupBy { m -> (up(m) - up(middle)).let { if (it > 0.4f) -1 else if (it < -0.4f) 1 else 0 } }
        val out = ArrayList<Spot>()
        fun row(list: List<MonitorSpec>, top: (MonitorSpec) -> Int, anchor: MonitorSpec) {
            val sorted = list.sortedByDescending(::left)
            val at = sorted.indexOf(anchor)
            var x = 0
            for (i in at until sorted.size) { out += Spot(sorted[i].id, x, top(sorted[i])); x += sorted[i].points.width }
            x = 0
            for (i in at - 1 downTo 0) { x -= sorted[i].points.width; out += Spot(sorted[i].id, x, top(sorted[i])) }
        }
        row(rows.getValue(0), { m -> (middle.points.height - m.points.height) / 2 }, middle)
        fun nearest(l: List<MonitorSpec>) = l.minBy { abs(left(it) - left(middle)) }
        // Bottoms of the upper row touch the primary's top; tops of the lower row touch its bottom.
        rows[-1]?.let { r -> row(r, { m -> -m.points.height }, nearest(r)) }
        rows[1]?.let { r -> row(r, { middle.points.height }, nearest(r)) }
        return out
    }
}
