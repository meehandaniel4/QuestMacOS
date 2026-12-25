package dev.questmac.core

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
    fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    val length get() = sqrt(x * x + y * y + z * z)
    val normalized get() = length.let { if (it < 1e-6f) Vec3(0f, 0f, -1f) else this * (1 / it) }
}

data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    operator fun times(o: Quat) = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y, w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w, w * o.w - x * o.x - y * o.y - z * o.z,
    )
    val inverse get() = Quat(-x, -y, -z, w)
    val normalized get() = sqrt(x * x + y * y + z * z + w * w).let { Quat(x / it, y / it, z / it, w / it) }
    fun rotate(v: Vec3): Vec3 {
        val q = Vec3(x, y, z)
        val t = q.cross(v) * 2f
        return v + t * w + q.cross(t)
    }

    companion object {
        val identity = Quat(0f, 0f, 0f, 1f)
        fun yaw(a: Float) = Quat(0f, sin(a / 2), 0f, cos(a / 2))
        fun pitch(a: Float) = Quat(sin(a / 2), 0f, 0f, cos(a / 2))
        fun roll(a: Float) = Quat(0f, 0f, sin(a / 2), cos(a / 2))
        /** Turns +Z toward [direction] without any roll. This is how a monitor faces someone. */
        fun facing(direction: Vec3): Quat {
            val d = direction.normalized
            return yaw(atan2(d.x, d.z)) * pitch(-asin(d.y.coerceIn(-1f, 1f)))
        }
    }
}

data class Pose(val position: Vec3, val rotation: Quat = Quat.identity) {
    /** Turns a position in this pose's own axes into a room position. */
    fun point(local: Vec3) = position + rotation.rotate(local)
    fun localPoint(p: Vec3) = rotation.inverse.rotate(p - position)
    val forward get() = rotation.rotate(Vec3(0f, 0f, -1f))
    /** A pose given in this pose's axes, turned into room axes. */
    operator fun times(local: Pose) = Pose(point(local.position), (rotation * local.rotation).normalized)
    val inverse get() = rotation.inverse.let { Pose(it.rotate(position * -1f), it) }
    /** Same place and direction, but upright: no looking up or down and no head tilt. */
    val level get() = forward.let { Pose(position, if (it.x * it.x + it.z * it.z < 1e-4f) rotation else Quat.yaw(atan2(-it.x, -it.z))) }
}

/** Where a ray meets a shape. u and v run 0 to 1 from the top left, and beyond the edges outside. */
data class Hit(val u: Float, val v: Float, val distance: Float) { val inside get() = u in 0f..1f && v in 0f..1f }

/** Something in the room that can be pointed at. */
interface Shape {
    /** Middle of the surface, facing +Z. */
    val pose: Pose
    val width: Float
    val height: Float
    fun hit(ray: Pose): Hit?
    /** The surface point at u, v with the direction it faces, raised by [lift] meters. */
    fun poseAt(u: Float, v: Float, lift: Float = 0f): Pose
    fun at(u: Float, v: Float, lift: Float = 0f): Vec3 = poseAt(u, v, lift).position
}

/** A flat rectangle, facing its own +Z. u and v run 0 to 1 from the top left. */
data class Quad(override val pose: Pose, override val width: Float, override val height: Float) : Shape {
    /** Where a ray crosses this rectangle's plane from the front, possibly outside the edges. */
    override fun hit(ray: Pose): Hit? {
        val o = pose.localPoint(ray.position)
        val d = pose.rotation.inverse.rotate(ray.forward)
        if (o.z <= 0 || d.z >= -1e-4f) return null
        val t = -o.z / d.z
        return Hit((o.x + d.x * t) / width + 0.5f, 0.5f - (o.y + d.y * t) / height, t)
    }

    override fun poseAt(u: Float, v: Float, lift: Float) = Pose(pose.point(Vec3((u - 0.5f) * width, (0.5f - v) * height, lift)), pose.rotation)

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

/** Part of a cylinder wall, curving toward whoever it faces. Width is measured along the curve. */
data class Curved(override val pose: Pose, override val width: Float, override val height: Float, val angle: Float) : Shape {
    val radius get() = width / angle

    override fun hit(ray: Pose): Hit? {
        val r = radius
        val o = pose.localPoint(ray.position)
        val d = pose.rotation.inverse.rotate(ray.forward)
        // The cylinder's axis stands at (0, r). The wall we show is the far one.
        val oz = o.z - r
        val a = d.x * d.x + d.z * d.z
        if (a < 1e-8f) return null
        val b = o.x * d.x + oz * d.z
        val disc = b * b - a * (o.x * o.x + oz * oz - r * r)
        if (disc < 0) return null
        val t = (-b + sqrt(disc)) / a
        if (t <= 0) return null
        val theta = atan2(o.x + d.x * t, -(oz + d.z * t))
        return Hit(theta / angle + 0.5f, 0.5f - (o.y + d.y * t) / height, t)
    }

    override fun poseAt(u: Float, v: Float, lift: Float): Pose {
        val theta = (u - 0.5f) * angle
        val r = radius - lift
        return Pose(pose.point(Vec3(r * sin(theta), (0.5f - v) * height, radius - r * cos(theta))), pose.rotation * Quat.yaw(-theta))
    }
}

/** curve runs from 0 (flat) to 1 (wrapped 115 degrees around you). */
fun shape(pose: Pose, width: Float, height: Float, curve: Float): Shape =
    if (curve < 0.02f) Quad(pose, width, height) else Curved(pose, width, height, curve.coerceAtMost(1f) * 2f)
