package dev.questmac.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerTest {
    private val log = ArrayList<String>()
    private val logic = PointerLogic(object : PointerSink {
        override fun hover(target: Int?, u: Float, v: Float) {}
        override fun move(target: Int, u: Float, v: Float) { log += "move" }
        override fun down(target: Int, button: Int, u: Float, v: Float) { log += "down $target/$button %.2f %.2f".format(u, v) }
        override fun up(target: Int, button: Int, u: Float, v: Float) { log += "up $target/$button %.2f %.2f".format(u, v) }
        override fun scroll(target: Int, dx: Float, dy: Float) { log += if (dy < 0) "scroll-up-hand" else "scroll-down-hand" }
    })
    private val monitor = Quad(Pose(Vec3(0f, 0f, -1f)), 1f, 0.5f)
    private val targets = mapOf(3 to Target(monitor))
    private fun aim(x: Float, y: Float) = Pose(Vec3(x, y, 0f))
    private fun hand(x: Float, y: Float, select: Boolean = false, scroll: Boolean = false, kind: Int = Hand.HAND) = Hand(kind, aim(x, y), select, scroll, false)
    private fun step(h: Hand, n: Int = 1, t: Map<Int, Target> = targets) = repeat(n) { logic.update(listOf(Hand.absent, h), t, 1f / 72) }

    @Test fun rayHitsExpectedSpot() {
        val h = monitor.hit(aim(0.25f, 0.125f))!!
        assertEquals(0.75f, h.u, 1e-5f); assertEquals(0.25f, h.v, 1e-5f)
        assertEquals(null, monitor.hit(Pose(Vec3(0f, 0f, -2f), Quat.yaw(Math.PI.toFloat())))) // from behind
        val p = monitor.at(0.75f, 0.25f)
        assertEquals(0.25f, p.x, 1e-5f); assertEquals(0.125f, p.y, 1e-5f)
    }

    @Test fun inFrontFacesTheHeadAtAnyAngle() {
        for (a in listOf(0f, 1f, -2.5f)) {
            val head = Pose(Vec3(1f, 1.6f, 2f), Quat.yaw(a) * Quat.pitch(-0.3f))
            val q = Quad.inFront(head, 1f, 0.5f, 1.3f)
            val hit = q.hit(Pose(head.position, Quat.yaw(a)))!!
            assertEquals(0.5f, hit.u, 1e-4f); assertEquals(0.5f, hit.v, 1e-4f); assertEquals(1.3f, hit.distance, 1e-4f)
        }
    }

    @Test fun idleHandNeverMovesTheCursor() { step(hand(0f, 0f), 5); step(hand(0.1f, 0f), 5); assertTrue(log.isEmpty()) }

    @Test fun shakyPinchIsACleanClick() {
        step(hand(0f, 0f), 5); step(hand(0f, 0f, select = true)); step(hand(0.008f, -0.006f, select = true), 5); step(hand(0.008f, -0.006f))
        assertEquals(listOf("down 3/0 0.50 0.50", "up 3/0 0.50 0.50"), log)
    }

    @Test fun dragFollowsAndClampsAtTheEdge() {
        step(hand(0f, 0f), 3); step(hand(0f, 0f, select = true)); step(hand(0.9f, 0f, select = true), 200); step(hand(0.9f, 0f))
        assertEquals("up 3/0 1.00 0.50", log.last()); assertTrue("move" in log)
    }

    @Test fun losingTheHandLetsGo() { step(hand(0f, 0f)); step(hand(0f, 0f, select = true)); step(Hand.absent); assertTrue(log.last().startsWith("up")) }

    @Test fun removingTheMonitorLetsGo() { step(hand(0f, 0f)); step(hand(0f, 0f, select = true)); step(hand(0f, 0f, select = true), t = emptyMap()); assertTrue(log.last().startsWith("up")) }

    @Test fun middlePinchScrollsWithTheHand() {
        step(hand(0f, 0f)); step(hand(0f, 0f, scroll = true)); step(hand(0f, 0.1f, scroll = true), 3); step(hand(0f, 0.1f))
        assertTrue(log.isNotEmpty() && log.all { it == "scroll-up-hand" })
    }

    @Test fun controllerMovesTheCursor() { step(hand(0f, 0f, kind = Hand.CONTROLLER)); step(hand(0.1f, 0f, kind = Hand.CONTROLLER)); assertEquals(listOf("move", "move"), log) }

    @Test fun pinchThatStartsOffTheMonitorDoesNothing() { step(hand(2f, 0f, select = true)); step(hand(0f, 0f, select = true), 3); step(hand(0f, 0f)); assertTrue(log.none { it.startsWith("down") }) }
}
