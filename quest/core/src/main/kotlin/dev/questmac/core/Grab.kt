package dev.questmac.core

import kotlin.math.exp

/** One drag of a monitor or panel by its bar. FACE keeps it turned toward the person; FREE follows the hand's own tilt. */
class Grab(private val start: Pose, startRay: Pose, private val head: Pose, private val free: Boolean) {
    private val inRay = startRay.inverse * start
    private val distance0 = (start.position - startRay.position).length.coerceAtLeast(0.01f)
    private val local = startRay.localPoint(start.position) * (1 / distance0)
    // Keeps a tilt the person chose instead of snapping to face them on the first frame.
    private val tilt = Quat.facing(head.position - start.position).inverse * start.rotation
    private val reach0 = reach(startRay)
    private var push = 0f

    private fun reach(ray: Pose) = (ray.position - head.position).dot(head.forward)

    /** stickY pushes away or pulls closer. Hands do the same by reaching out or in. */
    fun update(ray: Pose, isHand: Boolean, stickY: Float, dt: Float): Pose {
        if (kotlin.math.abs(stickY) > 0.15f) push += stickY * dt * 1.6f
        val hand = if (isHand) (reach(ray) - reach0) * 3f else 0f
        val k = exp(push + hand).coerceIn(MIN / distance0, MAX / distance0)
        if (free) return (ray * inRay).let { Pose(ray.position + (it.position - ray.position) * k, it.rotation) }
        val p = ray.point(local * (distance0 * k))
        return Pose(p, (Quat.facing(head.position - p) * tilt).normalized)
    }

    companion object { const val MIN = 0.25f; const val MAX = 8f }
}
