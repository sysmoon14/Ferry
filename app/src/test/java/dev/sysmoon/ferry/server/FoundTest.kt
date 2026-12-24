package dev.sysmoon.ferry.server

import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.ProgrammeEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FoundTest {
    private val hour = 3_600_000L
    private val now = 1_000 * hour
    private fun channel(id: String, sky: Int? = null, key: String = id) = ChannelEntity(id = id, sourceId = 1, name = id, tvgId = key, logo = null, groupTitle = null, streamUrl = "", position = sky ?: 0, number = null, skyNumber = sky)
    private fun on(channel: String, title: String, from: Int, hours: Int = 1) = ProgrammeEntity(channelKey = channel, start = now + from * hour, stop = now + (from + hours) * hour, title = title, description = null, sourceId = 1)
    private val channels = listOf(channel("bbc1 hd", 101), channel("bbc1 wales", 912), channel("dave", 111), channel("mystery"))
    private fun find(q: String, vararg p: ProgrammeEntity, reminded: Set<Pair<String, Long>> = emptySet(), most: Int = 12) =
        found(q, p.toList(), channels, reminded, now, most).map { "${it.title} ${it.channel.id} ${(it.start - now) / hour}" + if (it.reminder) " set" else "" }

    @Test fun onNowThenTheSoonest() = assertEquals(
        listOf("Top Gear dave 0", "Top Gear mystery 2", "Top Gear bbc1 hd 5"),
        find("top g", on("bbc1 hd", "Top Gear", 5), on("mystery", "Top Gear", 2), on("dave", "Top Gear", 0), on("dave", "Top Gear", -3)),
    )

    @Test fun theChannelsPeopleKnowComeFirst() {
        assertEquals(listOf("The News bbc1 hd 0", "News Now dave 0", "News Bulletin mystery 0"), find("news", on("mystery", "News Bulletin", 0), on("dave", "News Now", 0), on("bbc1 hd", "The News", 0)))
        assertEquals("but not before the very thing", listOf("Friends mystery 0", "Fake Friends bbc1 hd 0"), find("friends", on("bbc1 hd", "Fake Friends", 0), on("mystery", "Friends", 0)))
    }

    @Test fun theSameShowingIsOneResultOnTheUsualChannel() = assertEquals(
        listOf("EastEnders bbc1 hd 3"), find("east", on("bbc1 wales", "EastEnders", 3), on("mystery", "EastEnders", 3), on("bbc1 hd", "EastEnders", 3)),
    )

    @Test fun theSameShowingWithMoreToItsNameIsStillOne() {
        assertEquals(listOf("EastEnders bbc1 hd 3"), find("eastenders", on("mystery", "EastEnders: 25/12/2026", 3), on("bbc1 hd", "EastEnders", 3)))
        assertEquals(listOf("EastEnders: Christmas bbc1 hd 0"), find("east", on("mystery", "EastEnders", 0), on("bbc1 hd", "EastEnders: Christmas", 0)))
        assertEquals("another time", 2, find("eastenders", on("mystery", "EastEnders: 25/12/2026", 4), on("bbc1 hd", "EastEnders", 3)).size)
        assertEquals("another programme", 2, find("news", on("mystery", "News", 3), on("bbc1 hd", "News at Six", 3)).size)
        assertEquals("two of a kind", 2, find("star wars", on("mystery", "Star Wars: Andor", 3), on("bbc1 hd", "Star Wars: Rebels", 3)).size)
    }

    @Test fun aFilmWithItsYearIsStillThatFilm() {
        assertEquals(listOf("Nativity! (2009) bbc1 hd 0", "Nativity Songs dave 0"), find("nativity", on("bbc1 wales", "Nativity!", 0), on("dave", "Nativity Songs", 0), on("bbc1 hd", "Nativity! (2009)", 0)))
        assertEquals("on now, though one began late", listOf("Nativity! (2009) bbc1 hd -1"), find("nativity", on("bbc1 wales", "Nativity!", 0), on("bbc1 hd", "Nativity! (2009)", -1, 3)))
        assertEquals(listOf("2012 dave 1", "Blade Runner 2049 dave 3"), find("20", on("dave", "Blade Runner 2049", 3), on("dave", "2012", 1)))
    }

    @Test fun aDailyShowLeavesRoomForOthers() = assertEquals(
        listOf("The One Show bbc1 hd 1", "The One Show bbc1 hd 25", "The One Show bbc1 hd 49", "The One That Got Away dave 80"),
        find("the one", *(0..6).map { on("bbc1 hd", "The One Show", 1 + it * 24) }.toTypedArray(), on("dave", "The One That Got Away", 80)),
    )

    @Test fun theVeryShowAskedForHasMoreOfItsShowings() = assertEquals(
        (0..5).map { "The One Show bbc1 hd ${1 + it * 24}" } + "The One Show Extra dave 200",
        find("the one show", *(0..8).map { on("bbc1 hd", "The One Show", 1 + it * 24) }.toTypedArray(), on("dave", "The One Show Extra", 200)),
    )

    @Test fun onlyTheStartOfAWord() = assertEquals(
        listOf("The Art of Noise dave 1"), find("art", on("dave", "Party Time", 1), on("dave", "The Art of Noise", 1), on("dave", "Smart TV", 2)),
    )

    @Test fun punctuationDoesNotMatter() {
        assertEquals(1, find("hells kit", on("dave", "Hell\u2019s Kitchen", 1)).size)
        assertEquals(1, find("hell's kitchen", on("dave", "Hells Kitchen", 1)).size)
        assertEquals(1, find("ant and dec", on("dave", "Ant & Dec's Saturday Night", 1)).size)
        assertEquals(1, find("beyonce", on("dave", "Beyonc\u00e9 Live", 1)).size)
        assertEquals(1, find("a team", on("dave", "The A-Team", 1)).size)
    }

    @Test fun remindersAndChannelsThatAreNotShown() = assertEquals(
        listOf("News dave 1 set"), find("news", on("dave", "News", 1), on("hidden one", "News", 1), reminded = setOf("dave" to now + hour)),
    )

    /** SQLite's LIKE, near enough. */
    private fun like(title: String, q: String) = Regex(".*" + titlePattern(q).map { when (it) { '%' -> ".*"; '_' -> "."; else -> it.toString() } }.joinToString("") + ".*", RegexOption.IGNORE_CASE).matches(title)

    @Test fun theDatabaseIsAskedForEnough() {
        for ((q, title) in listOf("hells kitchen" to "Hell's Kitchen", "hell\u2019s kitchen" to "Hells Kitchen", "ant and dec" to "Ant & Dec's Takeaway", "a team" to "The A-Team", "\u00c9lite" to "\u00c9lite", "masters" to "Masters of Darts", "best" to "Best Bits", "100%" to "The 100"))
            assertTrue("$q: $title", like(title, q))
        assertEquals("", titlePattern("%_ '"))
    }
}
