package dev.questmac.core

import kotlin.math.abs
import kotlin.math.hypot

/** One hand or controller this frame. Stick values are -1 to 1, up and right positive. */
data class Hand(
    val kind: Int, val ray: Pose, val select: Boolean, val scroll: Boolean, val secondary: Boolean,
    val stickX: Float = 0f, val stickY: Float = 0f,
) {
    companion object { const val NONE = 0; const val HAND = 1; const val CONTROLLER = 2; val absent = Hand(NONE, Pose(Vec3(0f, 0f, 0f)), false, false, false) }
}

/** Something hands can point at. Where [solid] says no, rays pass through to whatever is behind. */
class Target(val shape: Shape, val solid: (u: Float, v: Float) -> Boolean = { _, _ -> true })

interface PointerSink {
    /** The dot to draw. Null when nothing is pointed at. */
    fun hover(target: Int?, u: Float, v: Float)
    fun move(target: Int, u: Float, v: Float)
    fun down(target: Int, button: Int, u: Float, v: Float)
    fun up(target: Int, button: Int, u: Float, v: Float)
    /** In meters on the target; the content follows the movement. */
    fun scroll(target: Int, dx: Float, dy: Float)
}

/**
 * Turns hand and controller rays into mouse actions.
 * Hands: index pinch clicks and drags, middle pinch scrolls, ring pinch right-clicks.
 * An idle hand only moves the dot, never the Mac cursor, so resting your hands near
 * the keyboard doesn't fight the trackpad. A controller moves the cursor all the time.
 */
class PointerLogic(private val sink: PointerSink) {
    private enum class Mode { IDLE, PRESS, SCROLL }

    private var mode = Mode.IDLE
    private var active = 1
    private var target = 0
    private var button = 0
    private var startU = 0f
    private var startV = 0f
    private var lastU = 0f
    private var lastV = 0f
    private var dragging = false
    private var sentU = -1f
    private var sentV = -1f
    private var was = arrayOf(Hand.absent, Hand.absent)
    /** The hand doing the pointing, as of the last update. Drags of monitors follow its ray. */
    var hand = Hand.absent; private set
    /** What is being pressed right now, or null. */
    val pressed get() = target.takeIf { mode == Mode.PRESS }
    private val smoothU = OneEuro()
    private val smoothV = OneEuro()

    /** hands: left, right. targets: pointable rectangles by id. dt in seconds. */
    fun update(hands: List<Hand>, targets: Map<Int, Target>, dt: Float) {
        if (mode == Mode.IDLE) {
            val pressed = hands.indices.firstOrNull { fresh(it, hands[it]) && nearest(hands[it], targets) != null }
            val pick = pressed ?: when {
                hands[active].kind != Hand.NONE && nearest(hands[active], targets) != null -> active
                nearest(hands[1 - active], targets) != null -> 1 - active
                else -> active
            }
            if (pick != active) { active = pick; smoothU.reset(); smoothV.reset() }
        }
        val h = hands[active]
        hand = h
        val quad = targets[target]?.shape
        if (mode != Mode.IDLE && (h.kind == Hand.NONE || quad == null)) release()
        when (mode) {
            Mode.IDLE -> idle(h, targets, dt)
            Mode.PRESS -> {
                aim(h, quad!!, dt)
                // Pinching nudges the hand. Hold still until it clearly moves, so clicks land.
                val moved = hypot((lastU - startU) * quad.width, (lastV - startV) * quad.height)
                val far = (quad.pose.position - h.ray.position).length
                if (!dragging && moved > far * (if (h.kind == Hand.HAND) 0.018f else 0.006f)) dragging = true
                if (dragging) { sink.move(target, lastU, lastV); sink.hover(target, lastU, lastV) }
                if (!held(h)) release()
            }
            Mode.SCROLL -> {
                val u = lastU
                val v = lastV
                aim(h, quad!!, dt, clamp = false)
                if (lastU != u || lastV != v) sink.scroll(target, (lastU - u) * quad.width, (lastV - v) * quad.height)
                if (!h.scroll) mode = Mode.IDLE
            }
        }
        was = arrayOf(hands[0], hands[1])
    }

    private fun idle(h: Hand, targets: Map<Int, Target>, dt: Float) {
        val found = nearest(h, targets)
        if (found == null) { sink.hover(null, 0f, 0f); smoothU.reset(); smoothV.reset(); return }
        if (found.first != target) { target = found.first; smoothU.reset(); smoothV.reset() }
        aim(h, found.second, dt)
        sink.hover(target, lastU, lastV)
        if (h.kind == Hand.CONTROLLER) {
            if (abs(lastU - sentU) + abs(lastV - sentV) > 0.0003f) { sentU = lastU; sentV = lastV; sink.move(target, lastU, lastV) }
            if (abs(h.stickX) > 0.15f || abs(h.stickY) > 0.15f) sink.scroll(target, -h.stickX * dt * 1.5f, h.stickY * dt * 1.5f)
        }
        val before = was[active]
        when {
            h.select && !before.select -> press(0)
            h.secondary && !before.secondary -> press(1)
            h.scroll && !before.scroll -> mode = Mode.SCROLL
        }
    }

    private fun press(b: Int) {
        button = b; mode = Mode.PRESS; dragging = false
        startU = lastU; startV = lastV
        sink.down(target, b, lastU, lastV)
    }

    /** Lets go of anything held, for example when the hand is lost. */
    fun release() {
        if (mode == Mode.PRESS) sink.up(target, button, if (dragging) lastU else startU, if (dragging) lastV else startV)
        mode = Mode.IDLE
    }

    private fun held(h: Hand) = if (button == 0) h.select else h.secondary
    private fun fresh(i: Int, h: Hand) = h.kind != Hand.NONE && ((h.select && !was[i].select) || (h.scroll && !was[i].scroll) || (h.secondary && !was[i].secondary))

    private fun aim(h: Hand, q: Shape, dt: Float, clamp: Boolean = true) {
        val hit = q.hit(h.ray) ?: return
        val u = if (h.kind == Hand.HAND) smoothU.filter(hit.u, dt) else hit.u
        val v = if (h.kind == Hand.HAND) smoothV.filter(hit.v, dt) else hit.v
        lastU = if (clamp) u.coerceIn(0f, 1f) else u
        lastV = if (clamp) v.coerceIn(0f, 1f) else v
    }

    private fun nearest(h: Hand, targets: Map<Int, Target>): Pair<Int, Shape>? =
        if (h.kind == Hand.NONE) null
        else targets.mapNotNull { (id, t) -> t.shape.hit(h.ray)?.takeIf { it.inside && t.solid(it.u, it.v) }?.let { Triple(it.distance, id, t.shape) } }.minByOrNull { it.first }?.let { it.second to it.third }
}

/** Steady when slow, quick when fast (Casiez et al., 2012). */
class OneEuro(private val minCutoff: Float = 1.5f, private val beta: Float = 12f) {
    private var x = Float.NaN
    private var dx = 0f

    fun reset() { x = Float.NaN; dx = 0f }

    fun filter(value: Float, dt: Float): Float {
        if (x.isNaN() || dt <= 0) { x = value; return value }
        dx += alpha(1f, dt) * ((value - x) / dt - dx)
        x += alpha(minCutoff + beta * abs(dx), dt) * (value - x)
        return x
    }

    private fun alpha(cutoff: Float, dt: Float): Float { val r = 2 * Math.PI.toFloat() * cutoff * dt; return r / (r + 1) }
}
