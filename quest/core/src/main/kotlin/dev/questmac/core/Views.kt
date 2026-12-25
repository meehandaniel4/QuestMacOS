package dev.questmac.core

import kotlin.math.acos

/** How closely each monitor is being looked at, so the Mac can spend its effort there. */
class Views {
    private class Held(var level: Int, var since: Long)
    private val held = HashMap<Int, Held>()

    /**
     * 3 for the monitor nearest to where the head points, 2 in view, 1 far out of view, 0 behind.
     * [active] has the Mac's cursor and counts as in view. A level drops only after a moment, so
     * glancing away changes nothing. [now] is in milliseconds.
     */
    fun levels(head: Pose, shapes: Map<Int, Shape>, active: Int?, now: Long): Map<Int, Int> {
        val away = shapes.mapValues { angle(head, it.value) }
        val nearest = away.minByOrNull { it.value }?.key
        held.keys.retainAll(shapes.keys)
        for ((id, a) in away) {
            val seen = when { a > BEHIND -> 0; id == nearest -> 3; a < IN_VIEW -> 2; else -> 1 }
            val level = if (id == active) maxOf(seen, 2) else seen
            val h = held.getOrPut(id) { Held(level, now) }
            if (level >= h.level || now - h.since > HOLD) { h.level = level; h.since = now }
        }
        return shapes.keys.associateWith { held.getValue(it).level }
    }

    /** To the middle or a side edge, whichever is closer: the end of a wide monitor counts as looking at it. */
    private fun angle(head: Pose, s: Shape): Float {
        if (s.hit(head)?.inside == true) return 0f
        return listOf(0f, 0.5f, 1f).minOf { u -> acos((s.at(u, 0.5f) - head.position).normalized.dot(head.forward).coerceIn(-1f, 1f)) }
    }

    private companion object {
        const val IN_VIEW = 0.96f // 55 degrees
        const val BEHIND = 1.745f // 100 degrees
        const val HOLD = 700L
    }
}
