package dev.sysmoon.ferry.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    private val list = listOf("a", "b", "c", "d")
    private val min = 60_000L

    @Test fun `three quick presses are three channels`() {
        val run = ZapRun(list, "a")
        assertEquals(listOf("b", "c", "d"), List(3) { run.move(1) })
        assertEquals("round the end", "a", run.move(1))
        assertEquals("d", run.move(-1))
    }

    @Test fun `presses that arrive together count together`() {
        assertEquals("d", ZapRun(list, "a").move(3))
        assertEquals("c", ZapRun(list, "a").move(-2))
        assertEquals("up and back down again", "b", ZapRun(list, "b").move(0))
    }

    @Test fun `a channel that isn't in the list starts it from the top`() {
        assertEquals("a", ZapRun(list, "z").move(1))
        assertEquals("a", ZapRun(list, null).move(-1))
        assertNull(ZapRun(emptyList(), "a").move(1))
    }

    @Test fun `a finished recording goes on to what was next`() {
        assertEquals(AfterRecording.NEXT, afterRecording(60 * min, 60 * min, 60 * min, stillOn = false))
        assertEquals("they stop a bit early", AfterRecording.NEXT, afterRecording(58 * min, 60 * min, 2_000, stillOn = false))
    }

    @Test fun `one that breaks off carries on from there, once`() {
        assertEquals(AfterRecording.RESUME, afterRecording(20 * min, 60 * min, 20 * min, stillOn = false))
        assertEquals("nothing more of it", AfterRecording.NEXT, afterRecording(20 * min, 60 * min, 1_000, stillOn = false))
        assertEquals("nothing at all: not the next, and the next", AfterRecording.LIVE, afterRecording(0, 60 * min, 1_000, stillOn = false))
    }

    @Test fun `catching up with a programme still on goes live`() {
        assertEquals(AfterRecording.LIVE, afterRecording(25 * min, 60 * min, 25 * min, stillOn = true))
    }

    @Test fun `a short pause plays on, a long one carries on from the archive`() {
        assertFalse(carryOnFromArchive(10_000, loading = false))
        assertFalse("still filling up", carryOnFromArchive(45_000, loading = true))
        assertTrue(carryOnFromArchive(10 * min, loading = false))
    }
}
