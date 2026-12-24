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

    @Test fun `every skip in a recording gets somewhere`() {
        fun skip(from: Long, to: Long, aired: Long = 600 * min, whole: Boolean = true) = skipTo(from, to, 60 * min, aired, whole)
        assertEquals("not back to the start of the same minute", Skip.To(min), skip(5_000, 35_000))
        assertEquals(Skip.To(9 * min), skip(9 * min + 40_000, 9 * min + 10_000))
        assertEquals("several presses at once", Skip.To(30 * min), skip(min, 29 * min + 30_000))
        assertEquals("one that can jump goes where it was told", Skip.To(35_000), skip(5_000, 35_000, whole = false))
        assertEquals(Skip.To(0), skip(20_000, -10_000))
        assertEquals("past the end", Skip.Next, skip(59 * min, 59 * min + 30_000))
        assertEquals("the end of one still on", Skip.Live, skip(20 * min, 20 * min + 30_000, aired = 21 * min))
        assertEquals("back is always possible", Skip.To(59 * min), skip(59 * min + 50_000, 59 * min + 20_000))
    }

    // ---- What the provider answered

    @Test fun aRefusalIsReadFromWhereverItIs() {
        val android = java.io.IOException("Source error", java.net.ProtocolException("Received HTTP_PROXY_AUTH (407) code while not using proxy"))
        assertEquals(407, PlayerController.httpCode(RuntimeException(android)))
        assertNull(PlayerController.httpCode(java.io.IOException("Unable to connect (110)")))
        assertNull(PlayerController.httpCode(java.net.ProtocolException("unexpected end of stream")))
    }

    @Test fun aRefusalIsOnlyAboutTheAccountWhenTheAccountIsFull() {
        fun full(code: Int?, inUse: Int? = null, allowed: Int = 0) =
            PlayerController.accountFull(code, inUse?.let { dev.sysmoon.ferry.data.XtreamClient.Usage(it, allowed) })
        for (code in listOf(407, 429, 458)) {
            assertEquals("$code, 2 of 2", true, full(code, 2, 2))
            assertEquals("$code, 1 of 2: it's the stream", false, full(code, 1, 2))
        }
        // The provider doesn't say: two of them can only mean one thing.
        assertEquals(listOf(false, true, true), listOf(407, 429, 458).map { full(it) })
        assertEquals(listOf(false, true, true), listOf(407, 429, 458).map { full(it, 3, 0) })
        assertEquals(listOf(false, false, false), listOf(404, 403, null).map { full(it, 2, 2) })
    }
}
