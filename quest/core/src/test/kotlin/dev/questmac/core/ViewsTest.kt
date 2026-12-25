package dev.questmac.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ViewsTest {
    private val arc = Arc.standard().associate { it.id to it.shape }
    private fun looking(yaw: Float) = Pose(Vec3(0f, 0f, 0f), Quat.yaw(yaw))

    @Test fun theMonitorInFrontOfTheHeadWins() {
        for ((id, s) in arc) {
            val at = s.pose.position
            val head = Pose(Vec3(0f, 0f, 0f), Quat.facing(at * -1f))
            val l = Views().levels(head, arc, null, 0)
            assertEquals(3, l[id])
            assertEquals(1, l.values.count { it == 3 })
        }
    }

    @Test fun neighborsStayInView() = assertEquals(mapOf(1 to 3, 2 to 2, 3 to 2), Views().levels(looking(0f), arc, null, 0))

    @Test fun nothingBehindIsStreamed() {
        val behind = Views().levels(looking(Math.PI.toFloat()), arc, null, 0)
        assertEquals(0, behind[1])
        assertEquals("the cursor's monitor keeps going", 2, Views().levels(looking(Math.PI.toFloat()), arc, 1, 0)[1])
    }

    @Test fun glancingAwayChangesNothing() {
        val v = Views()
        v.levels(looking(0f), arc, null, 0)
        val away = looking(Math.PI.toFloat())
        assertEquals(3, v.levels(away, arc, null, 600)[1])
        assertEquals(0, v.levels(away, arc, null, 800)[1])
        assertEquals("looking back counts at once", 3, v.levels(looking(0f), arc, null, 810)[1])
    }

    @Test fun removedMonitorsAreForgotten() {
        val v = Views()
        v.levels(looking(0f), arc, null, 0)
        assertEquals(setOf(1), v.levels(looking(0f), arc.filterKeys { it == 1 }, null, 10).keys)
    }
}
