package dev.questmac.probe

import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin

/** Pixel size, width in meters, and pose relative to where the headset started. */
data class Placement(
    val pxW: Int, val pxH: Int, val meters: Float,
    val x: Float, val y: Float, val z: Float, val yaw: Float, val pitch: Float, val curved: Boolean = false,
) {
    fun pack() = floatArrayOf(pxW.toFloat(), pxH.toFloat(), meters, x, y, z, yaw, pitch, if (curved) 1f else 0f)
}

object Layout {
    const val DISTANCE = 1.3f
    private const val GAP = 0.03f // radians between monitors

    /** Angle a flat monitor covers on each side of its center. */
    fun halfAngle(meters: Float) = atan(meters / 2 / DISTANCE)

    /** Tangent to a circle around the viewer. Positive angle is to the right. */
    fun onArc(pxW: Int, pxH: Int, meters: Float, angle: Float, y: Float, pitch: Float = 0f, curved: Boolean = false) =
        Placement(pxW, pxH, meters, DISTANCE * sin(angle), y, -DISTANCE * cos(angle), -angle, pitch, curved)

    /** 0 to 2: the default arc. 3 to 5: an extra row above, the middle one curved. 6: results panel. */
    fun probe(): List<Placement> {
        val center = 1.1f
        val side = 1.45f
        val turn = halfAngle(center) + halfAngle(side) + GAP
        val upper = 2 * halfAngle(center) + GAP
        return listOf(
            onArc(2560, 1440, center, 0f, 0f),
            onArc(3440, 1440, side, -turn, 0f),
            onArc(3440, 1440, side, turn, 0f),
            onArc(2560, 1440, center, 0f, 0.68f, curved = true),
            onArc(2560, 1440, center, -upper, 0.68f),
            onArc(2560, 1440, center, upper, 0.68f),
            onArc(1200, 600, 0.7f, 0f, -0.54f, pitch = -0.35f),
        )
    }
}
