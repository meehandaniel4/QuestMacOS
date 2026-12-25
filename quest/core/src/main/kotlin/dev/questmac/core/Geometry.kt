package dev.questmac.core

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    val length get() = sqrt(x * x + y * y + z * z)
}

data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    operator fun times(o: Quat) = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y, w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w, w * o.w - x * o.x - y * o.y - z * o.z,
    )
    val inverse get() = Quat(-x, -y, -z, w)
    fun rotate(v: Vec3): Vec3 {
        val q = Vec3(x, y, z)
        val t = q.cross(v) * 2f
        return v + t * w + q.cross(t)
    }

    companion object {
        val identity = Quat(0f, 0f, 0f, 1f)
        fun yaw(a: Float) = Quat(0f, sin(a / 2), 0f, cos(a / 2))
        fun pitch(a: Float) = Quat(sin(a / 2), 0f, 0f, cos(a / 2))
    }
}

data class Pose(val position: Vec3, val rotation: Quat = Quat.identity) {
    /** Turns a position in this pose's own axes into a room position. */
    fun point(local: Vec3) = position + rotation.rotate(local)
    fun localPoint(p: Vec3) = rotation.inverse.rotate(p - position)
    val forward get() = rotation.rotate(Vec3(0f, 0f, -1f))
}

/** A flat rectangle, facing its own +Z. u and v run 0 to 1 from the top left. */
data class Quad(val pose: Pose, val width: Float, val height: Float) {
    data class Hit(val u: Float, val v: Float, val distance: Float) { val inside get() = u in 0f..1f && v in 0f..1f }

    /** Where a ray crosses this rectangle's plane from the front, possibly outside the edges. */
    fun hit(ray: Pose): Hit? {
        val o = pose.localPoint(ray.position)
        val d = pose.rotation.inverse.rotate(ray.forward)
        if (o.z <= 0 || d.z >= -1e-4f) return null
        val t = -o.z / d.z
        return Hit((o.x + d.x * t) / width + 0.5f, 0.5f - (o.y + d.y * t) / height, t)
    }

    fun at(u: Float, v: Float, lift: Float = 0f) = pose.point(Vec3((u - 0.5f) * width, (0.5f - v) * height, lift))

    companion object {
        /** Upright and centered where the head points, ignoring head tilt. */
        fun inFront(head: Pose, width: Float, height: Float, distance: Float, drop: Float = 0f): Quad {
            val f = head.forward
            val yaw = atan2(-f.x, -f.z)
            val r = Quat.yaw(yaw)
            return Quad(Pose(head.position + r.rotate(Vec3(0f, -drop, -distance)), r), width, height)
        }
    }
}
