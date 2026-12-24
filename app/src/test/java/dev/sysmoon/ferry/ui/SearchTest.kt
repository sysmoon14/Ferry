package dev.sysmoon.ferry.ui

import dev.sysmoon.ferry.data.ProgrammeEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTest {
    private val hour = 3_600_000L
    private val now = 1_800_000_000_000L
    private fun programme(title: String, inHours: Double, hours: Double = 1.0) = ProgrammeEntity(
        channelKey = title, start = now + (inHours * hour).toLong(), stop = now + ((inHours + hours) * hour).toLong(), title = title, description = null, sourceId = 1,
    )

    @Test fun onNowThenComingUpThenTheMostRecentPast() {
        val ranked = rankProgrammes(
            listOf(
                programme("last week", -150.0), programme("tomorrow", 24.0), programme("on for ages", -3.0, hours = 5.0),
                programme("an hour ago", -2.0), programme("tonight", 3.0), programme("just started", -0.1),
            ),
            now,
        )
        assertEquals(listOf("just started", "on for ages", "tonight", "tomorrow", "an hour ago", "last week"), ranked.map { it.second.title })
        assertEquals(listOf(Kind.NOW, Kind.NOW, Kind.LATER, Kind.LATER, Kind.PAST, Kind.PAST), ranked.map { it.first })
    }

    // Old listings used to fill the list by themselves, so what's on never made it.
    @Test fun noneOfThemCrowdsOutTheOthers() {
        val many = (1..200).flatMap { listOf(programme("n$it", -0.5), programme("l$it", it.toDouble()), programme("p$it", -it - 1.0)) }
        val count = rankProgrammes(many, now).groupingBy { it.first }.eachCount()
        assertEquals(mapOf(Kind.NOW to Kind.NOW.most, Kind.LATER to Kind.LATER.most, Kind.PAST to Kind.PAST.most), count)
    }

    @Test fun resultsArriveInTheOrderTheyAreListed() {
        // Channels, then the guide ahead, then the past, then the provider lists: each joins at the end.
        assertEquals(Kind.entries, Kind.entries.sortedBy { listOf(Kind.CHANNEL, Kind.NOW, Kind.LATER, Kind.PAST, Kind.RAW).indexOf(it) })
    }

    @Test fun wildcardsAreJustCharacters() {
        assertEquals("100\\%", likeText("100%"))
        assertEquals("a\\_b", likeText("a_b"))
        assertEquals("back\\\\slash", likeText("back\\slash"))
        assertTrue(likeText("Match of the Day") == "Match of the Day")
    }
}
