package dev.sysmoon.ferry.ui

import dev.sysmoon.ferry.data.Competition
import dev.sysmoon.ferry.data.Fixture
import dev.sysmoon.ferry.data.MatchState
import dev.sysmoon.ferry.data.Team
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class SportsListTest {
    private val hour = 3_600_000L
    private val now = java.time.Instant.parse("2026-12-20T16:00:00Z").toEpochMilli() // a Sunday afternoon

    private fun match(id: String, inHours: Int, state: MatchState) = Fixture(
        id, Competition.PREMIER_LEAGUE, now + inHours * hour, Team("1", "A", "A", "", null), Team("2", "B", "B", "", null), state, "", null, null, emptyList(),
    )
    private fun rows(vararg f: Fixture) = sportsRows(f.toList(), now, { "t" }, { "Day ${(it - now) / (24 * hour)}" }, ZoneOffset.UTC).map {
        when (it) { is SportsRow.Heading -> "# ${it.label}"; is SportsRow.Match -> it.f.id }
    }

    @Test fun whatCanBeWatchedComesFirst() {
        assertEquals(
            listOf("# Live now", "on", "# Today", "soon", "tonight", "# Results", "early", "# Day 1", "tomorrow"),
            rows(
                match("early", -4, MatchState.FINISHED), match("on", -1, MatchState.LIVE), match("tomorrow", 24, MatchState.UPCOMING),
                match("tonight", 4, MatchState.UPCOMING), match("soon", 1, MatchState.UPCOMING), match("yesterday", -30, MatchState.FINISHED),
            ),
        )
    }

    @Test fun aPostponedMatchStaysOnItsDayUntilItHasPassed() {
        assertEquals(listOf("# Today", "off", "on time"), rows(match("off", 1, MatchState.OFF), match("on time", 2, MatchState.UPCOMING)))
        assertEquals(listOf("# Results", "off"), rows(match("off", -2, MatchState.OFF)))
        assertEquals(emptyList<String>(), rows())
    }

    @Test fun nothingMovesUnderTheHighlight() {
        // The finder found two more and re-sorted them all: what was listed keeps its place.
        assertEquals(listOf("b2", "a2", "c", "d2", "x", "y"), keepPlaces(listOf("b", "a", "c", "d"), listOf("x", "a2", "b2", "y", "d2")) { it.take(1) })
        assertEquals(listOf("a"), keepPlaces(emptyList(), listOf("a")) { it })
    }

    @Test fun aMatchFurtherOffIsOneToBeRemindedOf() {
        val f = match("m", 1, MatchState.UPCOMING)
        assertTrue(remindFirst(f, now))
        assertFalse(remindFirst(f, now + 50 * 60_000L))
        assertFalse(remindFirst(f.copy(state = MatchState.LIVE), now))
    }

    @Test fun remindersSayWhenInPlainWords() {
        assertEquals("Starts in 2 min", startsIn(120, false))
        assertEquals("Kicks off in 40 s", startsIn(40, true))
        assertEquals("Starting now", startsIn(0, false))
        assertEquals("Kicking off now", startsIn(-60, true))
        assertEquals("Started 12 min ago", startsIn(-720, false))
        assertEquals("Kicked off 20 min ago", startsIn(-1200, true))
    }
}
