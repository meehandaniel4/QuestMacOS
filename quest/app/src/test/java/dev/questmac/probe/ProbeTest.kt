package dev.questmac.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.cos
import kotlin.math.sin

class ProbeTest {
    @Test fun splitsBundledClipsIntoFrames() {
        for (name in listOf("code_2560x1440.h265", "code_3440x1440.h265")) {
            val data = File("src/main/assets/$name").readBytes()
            val units = AnnexB.accessUnits(data)
            assertEquals(120, units.size)
            assertEquals(0, units.first().offset)
            assertEquals("no bytes lost", data.size, units.sumOf { it.size })
        }
    }

    @Test fun ignoresStreamWithoutFrames() = assertTrue(AnnexB.accessUnits(byteArrayOf(0, 0, 1)).isEmpty())

    @Test fun everyMonitorOnTheArcFacesTheViewer() {
        for (p in Layout.probe()) {
            // A panel's front points along +Z rotated by its yaw.
            assertEquals(-p.x / Layout.DISTANCE, sin(p.yaw), 1e-5f)
            assertEquals(-p.z / Layout.DISTANCE, cos(p.yaw), 1e-5f)
        }
    }

    @Test fun defaultArcDoesNotOverlap() {
        val (center, left, right) = Layout.probe()
        val gap = right.yaw.let { -it } - Layout.halfAngle(center.meters) - Layout.halfAngle(right.meters)
        assertTrue(gap > 0)
        assertEquals(-left.x, right.x, 1e-5f)
    }
}
