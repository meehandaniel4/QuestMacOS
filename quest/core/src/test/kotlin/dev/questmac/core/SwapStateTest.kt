package dev.questmac.core

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class SwapStateTest {
    private fun showing(layer: Int) = SwapState().apply { open(layer); firstFrame(layer); poll(); poll() }

    @Test fun oldPictureStaysUntilTheNewOneIsOnScreen() {
        val s = showing(1)
        assertNull(s.open(2))
        assertFalse(s.poll())
        assertEquals(1, s.shown)
        s.firstFrame(2)
        assertFalse(s.poll())
        assertEquals(1, s.shown)
        var old: Int? = null
        assertTrue(s.poll { old = it })
        assertEquals(1, old)
        assertEquals(2, s.shown)
        assertNull(s.coming)
        assertFalse(s.poll())
    }

    @Test fun firstVideoReplacesNothing() {
        val s = SwapState()
        s.open(5); s.firstFrame(5); s.poll()
        assertNull(s.shown)
        var old: Int? = 9
        assertTrue(s.poll { old = it })
        assertNull(old)
        assertEquals(5, s.shown)
    }

    @Test fun secondResizeDropsTheUnfinishedOne() {
        val s = showing(1)
        s.open(2); s.firstFrame(2); s.poll()
        assertEquals(2, s.open(3))
        // Late news about the dropped layer changes nothing.
        s.firstFrame(2)
        assertFalse(s.poll()); assertFalse(s.poll())
        assertEquals(1, s.shown)
        assertEquals(3, s.coming)
    }

    @Test fun closingReturnsBothLayers() {
        val s = showing(1)
        s.open(2)
        assertEquals(listOf(2, 1), s.close())
        assertNull(s.shown); assertNull(s.coming)
        assertEquals(emptyList<Int>(), s.close())
    }

    @Test fun failureKeepsAShownPicture() {
        val s = showing(1)
        s.open(2)
        assertTrue(s.failed(2))
        assertEquals(1, s.shown)
        assertFalse(s.failed(1))
        assertEquals(1, s.shown)
    }

    @Test fun failureWithNothingShownLeavesNothing() {
        val s = SwapState()
        s.open(1)
        assertTrue(s.failed(1))
        assertNull(s.shown); assertNull(s.coming)
    }

    @Test fun sameSizeKeepsTheLayer() {
        val s = showing(1)
        s.open(2)
        assertEquals(2, s.reuse())
        assertEquals(1, s.shown)
        assertNull(s.coming)
        assertNull(s.reuse())
    }
}
