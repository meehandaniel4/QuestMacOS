package dev.questmac.core

import kotlin.math.abs
import kotlin.math.hypot

/** What part of a monitor's surroundings is pointed at. */
sealed interface Region {
    data object Dot : Region
    data object Bar : Region
    data class Edge(val handle: Handle) : Region
}

/**
 * Sizes, in meters, of the glass around a monitor. The frame picture is larger than the monitor:
 * it reaches [reach] past the left, right and top, and [reach] + [FOOT] past the bottom.
 */
data class Chrome(val width: Float, val height: Float, val border: Float = 0.014f, val reach: Float = 0.05f) {
    val outerWidth get() = width + 2 * reach
    val outerHeight get() = height + 2 * reach + FOOT
    /** How far the frame's middle sits below the monitor's. */
    val drop get() = FOOT / 2
    val barWidth get() = (width * 0.16f).coerceIn(0.08f, 0.22f).coerceAtMost(maxOf(0.05f, width - 0.06f))
    val barX get() = 0.012f
    val dotX get() = barX - barWidth / 2 - 0.026f
    val barY get() = -height / 2 - border - 0.032f

    /** u and v on the frame picture. Null inside the monitor or in empty space. */
    fun region(u: Float, v: Float): Region? {
        val x = (u - 0.5f) * outerWidth
        val y = (0.5f - v) * outerHeight - drop
        if (hypot(x - dotX, y - barY) < 0.018f) return Region.Dot
        if (abs(x - barX) < barWidth / 2 + 0.02f && abs(y - barY) < 0.02f) return Region.Bar
        val ox = abs(x) - width / 2
        val oy = abs(y) - height / 2
        val bottomLimit = if (y < 0) border + 0.01f else reach
        if (ox <= 0 && oy <= 0 || ox > reach || oy > (if (ox > -CORNER) reach else bottomLimit)) return null
        val sx = if (x < 0) -1 else 1
        val sy = if (y > 0) -1 else 1
        return Region.Edge(when {
            ox > -CORNER && oy > -CORNER -> Handle(sx, sy)
            ox > 0 -> Handle(sx, 0)
            else -> Handle(0, sy)
        })
    }

    companion object {
        const val FOOT = 0.03f
        const val CORNER = 0.05f
        /** Handles grow with distance so they stay easy to hit. */
        fun reachAt(distance: Float) = (distance * 0.038f).coerceIn(0.05f, 0.14f)
    }
}
