package dev.sysmoon.ferry.ui

import dev.sysmoon.ferry.data.ProgrammeEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class GuideCellsTest {
    private val min = 60_000L
    private val zone = ZoneId.of("Europe/London")
    private fun row(vararg minutes: Int): List<ProgrammeEntity> {
        var t = 0L
        return minutes.mapIndexed { i, m -> ProgrammeEntity(channelKey = "c", start = t, stop = t + m * min, title = "p$i", description = null, sourceId = 1).also { t += m * min } }
    }
    private fun blocks(vararg minutes: Int) = guideBlocks(row(*minutes), readable = 13 * min, enough = 30 * min).map { it.programmes.size }
    private fun at(d: Int, h: Int, m: Int = 0) = ZonedDateTime.of(2026, 12, d, h, m, 0, 0, zone).toInstant().toEpochMilli()

    @Test fun `ordinary programmes stay as they are`() = assertEquals(listOf(1, 1, 1), blocks(30, 60, 15))

    @Test fun `very short ones share a block, about half an hour of them at a time`() {
        assertEquals(listOf(3, 3), blocks(10, 10, 10, 10, 10, 10))
        assertEquals("not joined to a longer neighbour", listOf(1, 2, 1), blocks(30, 5, 10, 30))
        assertEquals("a gap in the listings", 2, guideBlocks(row(10) + row(10).map { it.copy(start = 60 * min, stop = 70 * min) }, 13 * min, 30 * min).size)
        assertEquals(emptyList<Int>(), blocks())
    }

    @Test fun `repeats are counted`() {
        assertEquals("Boats ×3  ·  Trains", blockLabel(listOf("Boats", "Boats", "Boats", "Trains")))
        assertEquals("Boats  ·  Trains  ·  Boats", blockLabel(listOf("Boats", "Trains", "Boats")))
    }

    @Test fun `the highlight keeps its time from row to row`() {
        val r = row(30, 30, 60)
        assertEquals("p1", programmeAt(r, 45 * min, 0, 120 * min)?.title)
        assertEquals("the next one starts as the last ends", "p1", programmeAt(r, 30 * min, 0, 120 * min)?.title)
        assertEquals("past the end, the nearest", "p2", programmeAt(r, 500 * min, 0, 120 * min)?.title)
        assertEquals("only what's showing", "p2", programmeAt(r, 0, 70 * min, 190 * min)?.title)
        assertNull(programmeAt(r, 0, 300 * min, 420 * min))
        assertNull(programmeAt(emptyList(), 0, 0, 120 * min))
    }

    /** What used to close Ferry: the guide left hours ago, then sent back to now. */
    @Test fun `a time outside the window is nobody's problem`() {
        val r = row(30, 30, 60)
        for (from in listOf(-600L, -120L, 0L, 60L, 600L)) for (time in listOf(-1_000L, 0L, 90L, 5_000L)) programmeAt(r, time * min, from * min, (from + 120) * min)
    }

    @Test fun `jumping through the day`() {
        val now = at(24, 14)
        val first = now - 7 * 24 * 60 * min
        val last = now + 7 * 24 * 60 * min
        fun jump(from: Long, by: Int) = guideJump(from, by, now, first, last, zone)
        assertEquals("tonight", at(24, 20), jump(now, 1))
        assertEquals("tomorrow morning", at(25, 6), jump(at(24, 20), 1))
        assertEquals("back again", at(24, 20), jump(at(25, 6), -1))
        assertEquals("past now, stopping at it", now, jump(at(24, 20), -1))
        assertEquals("then this midday", at(24, 12), jump(now, -1))
        assertEquals("no further than the listings", last, jump(last, 1))
        assertEquals("nor than the archive", now - 60 * min, guideJump(now, -1, now, now - 60 * min, last, zone))
    }

    @Test fun `the evenings there are listings for`() {
        assertEquals(listOf("Tonight", "Tomorrow evening"), guideEvenings(at(24, 14), at(26, 2), zone).map { it.first })
        assertEquals("already evening", listOf("Tomorrow evening"), guideEvenings(at(24, 21), at(26, 2), zone).map { it.first })
        assertEquals(emptyList<String>(), guideEvenings(at(24, 14), at(24, 18), zone).map { it.first })
    }

    @Test fun `one press sideways is one programme`() {
        val r = row(30, 30, 60, 180, 30)
        fun press(by: Int, time: Int, start: Int) = guideSideways(r, by, time * min, start * min, 120 * min, 30 * min).let { (it.windowStart / min).toInt() to (it.time / min).toInt() }
        assertEquals("next to it", 30 to 60, press(1, 45, 30))
        assertEquals("off the left edge: the window moves, and so does the highlight", 0 to 0, press(-1, 45, 30))
        assertEquals("off the right edge", 30 to 120, press(1, 70, 0))
        assertEquals("through a film, half an hour at a time", 150 to 150, press(1, 130, 120))
        assertEquals("until its end", 210 to 300, press(1, 200, 180))
        assertEquals("no listings: the window just moves", 30 to 30, guideSideways(emptyList(), 1, 0, 0, 120 * min, 30 * min).let { (it.windowStart / min).toInt() to (it.time / min).toInt() })
    }
}
