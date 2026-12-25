package dev.questmac.core

import kotlin.math.acos
import kotlin.math.abs

/** Optional help while a monitor is being moved: it clicks into line with a neighbor. Only ever changes the monitor being held. */
object Snap {
    const val GAP = Arc.GAP
    private const val PULL = 0.055f // meters
    private const val TURN = 0.45f // radians

    private fun angle(a: Quat, b: Quat) = (a.inverse * b).let { 2 * acos(abs(it.w).coerceAtMost(1f)) }

    fun apply(m: MonitorSpec, others: List<MonitorSpec>): MonitorSpec {
        val best = others.filter { it.id != m.id && !it.hidden }.flatMap { spots(m, it) }
            .filter { angle(it.rotation, m.pose.rotation) < TURN }
            .minByOrNull { (it.position - m.pose.position).length } ?: return m
        return if ((best.position - m.pose.position).length < PULL) m.copy(pose = best) else m
    }

    /** Beside a neighbor (in its plane, or hinged at the shared edge) and above or below it. */
    private fun spots(m: MonitorSpec, o: MonitorSpec): List<Pose> {
        val out = ArrayList<Pose>()
        val s = o.shape
        for (side in listOf(-1, 1)) {
            // Tops, middles or bottoms line up.
            for (dy in setOf(0f, (o.height - m.height) / 2, (m.height - o.height) / 2)) {
                val edge = s.poseAt(0.5f + side * 0.5f, 0.5f - dy / o.height)
                for (turn in listOf(edge.rotation, m.pose.rotation)) {
                    val x = turn.rotate(Vec3(side.toFloat(), 0f, 0f))
                    out += Pose(edge.position + x * (GAP + shapeHalf(m)), turn)
                }
            }
            for (dx in setOf(0f, (o.width - m.width) / 2, (m.width - o.width) / 2)) {
                val edge = s.poseAt(0.5f + dx / o.width, 0.5f - side * 0.5f)
                out += Pose(edge.position + edge.rotation.rotate(Vec3(0f, side * (GAP * 3 + m.height / 2), 0f)), edge.rotation)
            }
        }
        return out
    }

    /** Straight distance from the middle to a side edge. */
    private fun shapeHalf(m: MonitorSpec) = shape(Pose(Vec3(0f, 0f, 0f)), m.width, m.height, m.curve).at(1f, 0.5f).x
}
