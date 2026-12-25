package dev.questmac.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorsModelTest {
    private fun model() = MonitorsModel(Layout("current", "Current", Arc.standard()))
    private fun json(m: ByteArray) = JSONObject(String(m, 1, m.size - 1))
    private fun report(max: Int, why: String = "") = MacMonitors(1, max, why, emptyList(), true, false, Points(1472, 952), "")

    @Test fun tellsTheMacAfterThingsSettle() {
        val m = model()
        assertNull("nobody is connected", m.poll(1000))
        m.connected(1000)
        val first = json(m.poll(1000)!!)
        assertEquals(1, first.getInt("rev"))
        assertEquals(3, first.getJSONArray("monitors").length())
        assertNull(m.poll(5000))
        m.remove(3, 6000)
        m.add(6100)
        assertNull("still settling", m.poll(6200))
        val second = json(m.poll(6250)!!)
        assertEquals("two changes, one message", 2, second.getInt("rev"))
        assertEquals(3, second.getJSONArray("monitors").length())
    }

    @Test fun aNewConnectionCountsFromTheStart() {
        val m = model()
        m.connected(0); m.poll(0)
        m.remove(2, 10); m.disconnected()
        assertNull(m.poll(9999))
        m.connected(10_000)
        assertEquals(1, json(m.poll(10_000)!!).getInt("rev"))
    }

    @Test fun primaryIsAtTheOrigin() {
        val m = model()
        m.connected(0)
        val j = json(m.poll(0)!!)
        assertEquals(1, j.getInt("primary"))
        val list = j.getJSONArray("monitors")
        val one = (0 until list.length()).map { list.getJSONObject(it) }.first { it.getInt("id") == 1 }
        assertEquals(0, one.getInt("x")); assertEquals(0, one.getInt("y"))
        m.remove(1, 0)
        assertEquals(2, m.primary)
    }

    @Test fun addStopsAtTheMacsLimit() {
        val m = model()
        m.mac = report(4, "Full (M206)")
        assertNotNull(m.add(0))
        assertFalse(m.canAdd)
        assertEquals("Full (M206)", m.whyFull)
        assertNull(m.add(0))
        assertEquals(4, m.layout.monitors.size)
    }

    @Test fun mainScreenComesAndGoesAndRemembersItsPlace() {
        val m = model()
        m.mac = report(6)
        assertTrue(m.toggleMain(0))
        val main = m.spec(MonitorSpec.MAIN)!!
        assertEquals(Points(1472, 952), main.points)
        assertEquals(main.points.aspect, main.width / main.height, 0.01f)
        val moved = main.copy(pose = Pose(Vec3(0f, 1f, -1f)))
        m.put(moved, 0)
        m.connected(10)
        val j = json(m.poll(10)!!)
        assertTrue(j.getBoolean("main"))
        val list = j.getJSONArray("monitors")
        assertEquals("listed once", 1, (0 until list.length()).count { list.getJSONObject(it).getInt("id") == 0 })
        m.remove(MonitorSpec.MAIN, 20)
        assertFalse(m.layout.mainScreen)
        assertNull(m.spec(MonitorSpec.MAIN))
        m.toggleMain(30)
        assertEquals(moved, m.spec(MonitorSpec.MAIN))
    }

    @Test fun mainScreenNeedsRoom() {
        val m = model()
        m.mac = report(3)
        assertFalse(m.toggleMain(0))
        assertFalse(m.layout.mainScreen)
    }

    @Test fun removingTheLastOneIsFine() {
        val m = model()
        listOf(1, 2, 3).forEach { m.remove(it, 0) }
        m.connected(0)
        assertEquals(0, json(m.poll(0)!!).getJSONArray("monitors").length())
        assertNotNull(m.add(0))
    }
}
