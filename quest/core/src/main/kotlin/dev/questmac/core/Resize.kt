package dev.questmac.core

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A monitor's desktop size in Mac points. */
data class Points(val width: Int, val height: Int) {
    val aspect get() = width.toFloat() / height

    companion object {
        const val STEP = 8
        const val MIN_W = 480
        const val MIN_H = 320
        const val MAX_W = 5120
        const val MAX_H = 2880

        /** Closest allowed size. Keeps the shape unless it is too extreme. */
        fun fit(w: Float, h: Float): Points {
            val up = maxOf(1f, MIN_W / w, MIN_H / h)
            val k = minOf(up, MAX_W / w, MAX_H / h)
            fun snap(v: Float, lo: Int, hi: Int) = ((v / STEP).roundToInt() * STEP).coerceIn(lo, hi)
            return Points(snap(w * k, MIN_W, MAX_W), snap(h * k, MIN_H, MAX_H))
        }
    }
}

enum class ResizeMode { SCALE, RESOLUTION }

/** Which sides a handle moves: x is -1 left, 1 right; y is -1 top, 1 bottom; 0 stays put. */
data class Handle(val x: Int, val y: Int) { val isCorner get() = x != 0 && y != 0 }

/** One drag of an edge or corner. The opposite side stays exactly where it was. */
class Resize(
    private val start: Shape, private val curve: Float, private val handle: Handle, private val lockRatio: Boolean,
    private val grabU: Float, private val grabV: Float,
) {
    var pose = start.pose; private set
    var width = start.width; private set
    var height = start.height; private set

    /** Returns false if the ray misses, which keeps the last size. */
    fun update(ray: Pose): Boolean {
        val hit = start.hit(ray) ?: return false
        var w = (start.width + handle.x * (hit.u - grabU) * start.width).coerceIn(MIN_W, MAX_W)
        var h = (start.height + handle.y * (hit.v - grabV) * start.height).coerceIn(MIN_H, MAX_H)
        if (lockRatio) {
            val byW = w / start.width
            val byH = h / start.height
            val k = (if (handle.y == 0 || (handle.x != 0 && abs(byW - 1) > abs(byH - 1))) byW else byH)
                .coerceIn(maxOf(MIN_W / start.width, MIN_H / start.height), minOf(MAX_W / start.width, MAX_H / start.height))
            w = start.width * k; h = start.height * k
        }
        width = w; height = h
        // Middle of the new rectangle, in the old one's u and v.
        pose = start.poseAt(0.5f + handle.x * (w / start.width - 1) / 2, 0.5f + handle.y * (h / start.height - 1) / 2)
        return true
    }

    /** Curving stays the same tightness, so a wider monitor wraps further, up to the limit. */
    val newCurve get() = if (curve < 0.02f) curve else (curve * width / start.width).coerceAtMost(1f)

    companion object {
        const val MIN_W = 0.12f
        const val MIN_H = 0.08f
        const val MAX_W = 6f
        const val MAX_H = 4f

        /** The Mac size to ask for once the drag ends. */
        fun points(mode: ResizeMode, was: Points, oldW: Float, oldH: Float, newW: Float, newH: Float): Points = when (mode) {
            ResizeMode.RESOLUTION -> Points.fit(was.width * newW / oldW, was.height * newH / oldH)
            ResizeMode.SCALE ->
                if (abs((newW / newH) / (oldW / oldH) - 1) < 0.015f) was
                // Same amount of content in the new shape, so text keeps its proportions.
                else sqrt(was.width.toFloat() * was.height / (newW * newH)).let { Points.fit(newW * it, newH * it) }
        }

        /** The largest picture of this shape inside a frame, for sizes the Mac couldn't match exactly. */
        fun letterbox(width: Float, height: Float, p: Points): Pair<Float, Float> =
            if (abs(width / height / p.aspect - 1) < 0.02f) width to height
            else if (width / height > p.aspect) height * p.aspect to height else width to width / p.aspect
    }
}
