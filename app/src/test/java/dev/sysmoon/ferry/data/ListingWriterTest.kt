package dev.sysmoon.ferry.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ListingWriterTest {
    /** The programmes table, counting what is written to it. */
    private class Table(rows: List<ProgrammeEntity> = emptyList()) : ListingStore {
        val rows = rows.associateByTo(LinkedHashMap()) { it.channelKey to it.start }
        var writes = 0

        override suspend fun stored(keys: List<String>) = rows.values.filter { it.channelKey in keys }
            .map { StoredListing(it.channelKey, it.start, it.stop, it.title, it.description, it.sourceId) }
        override suspend fun insert(programmes: List<ProgrammeEntity>) = programmes.forEach { rows[it.channelKey to it.start] = it; writes++ }
        override suspend fun delete(key: String, starts: List<Long>) = starts.forEach { if (rows.remove(key to it) != null) writes++ }
        override suspend fun upcomingKeys(sourceId: Long, keys: List<String>, now: Long) =
            rows.values.filter { it.sourceId == sourceId && it.channelKey in keys && it.stop > now }.map { it.channelKey }.distinct()
        override suspend fun deleteUpcoming(sourceId: Long, keys: List<String>, now: Long) {
            writes += rows.values.count { it.sourceId == sourceId && it.channelKey in keys && it.stop > now }
            rows.values.removeAll { it.sourceId == sourceId && it.channelKey in keys && it.stop > now }
        }
        fun titles(key: String) = rows.values.filter { it.channelKey == key }.sortedBy { it.start }.map { it.title }
    }

    private fun show(key: String, hour: Int, title: String, source: Long = 1, about: String? = null, hours: Int = 1) =
        ProgrammeEntity(key, hour * 60L, (hour + hours) * 60L, title, about, source)

    private fun Table.refresh(listings: List<ProgrammeEntity>, source: Long = 1, incomplete: Set<String> = emptySet(), keys: Set<String>? = null, hour: Int = 0) = runBlocking {
        val writer = ListingWriter(this@refresh, source)
        listings.forEach { writer.add(it) }
        writer.finish(incomplete)
        keys?.let { writer.dropUnlisted(it, hour * 60L) }
        writer
    }

    @Test fun anUnchangedGuideWritesNothing() {
        val guide = List(24) { show("one", it, "Show $it", about = "About $it") } + List(24) { show("two", it, "Film $it") }
        val table = Table()
        assertEquals(48, table.refresh(guide).changes)
        table.writes = 0
        assertEquals(0, table.refresh(guide.sortedBy { it.start }).changes)
        assertEquals(0, table.writes)
    }

    @Test fun onlyWhatChangedIsWritten() {
        val table = Table((18..23).map { show("one", it, "Show $it") })
        val now = listOf(
            show("one", 18, "Show 18"), show("one", 19, "New title"), show("one", 20, "Show 20", about = "Now described"),
            show("one", 21, "Show 21", hours = 2), show("one", 23, "Show 23"),
        )
        table.refresh(now)
        assertEquals("three changed, one gone", 4, table.writes)
        assertEquals(now, table.rows.values.sortedBy { it.start })
    }

    @Test fun listingsTheGuideDropsGoButTheArchiveStays() {
        val table = Table((10..22).map { show("one", it, "Show $it") })
        // The guide now begins at 18:00 and has a longer film from 20:00.
        table.refresh(listOf(show("one", 18, "Show 18"), show("one", 19, "Show 19"), show("one", 20, "Film", hours = 3)))
        assertEquals((10..19).map { "Show $it" } + "Film", table.titles("one"))
    }

    @Test fun anOverlappingEarlierListingGoes() {
        val table = Table(listOf(show("one", 17, "Match", hours = 3)))
        table.refresh(listOf(show("one", 18, "Moved")))
        assertEquals(listOf("Moved"), table.titles("one"))
    }

    @Test fun anEmptyGuideRemovesNothing() {
        val table = Table(listOf(show("one", 18, "Show")))
        val writer = table.refresh(emptyList(), keys = setOf("one"))
        assertTrue(writer.listed.isEmpty())
        assertEquals(0, table.writes)
    }

    @Test fun aGuideThatBreaksOffRemovesNothing() = runBlocking {
        val table = Table((18..23).map { show("one", it, "Show $it") })
        ListingWriter(table, 1).add(show("one", 18, "Show 18")) // and then the download fails: no finish()
        assertEquals(6, table.rows.size)
    }

    @Test fun channelsLeftOutLoseTheirComingListings() {
        val table = Table(listOf("a", "b", "c").flatMap { key -> listOf(show(key, 5, "Past"), show(key, 18, "Later")) })
        table.refresh(listOf(show("a", 18, "Later"), show("b", 18, "Later")), keys = setOf("a", "b", "c"), hour = 12)
        assertEquals(listOf("Past"), table.titles("c"))
        assertEquals(listOf("Past", "Later"), table.titles("a"))
    }

    @Test fun aGuideWithMostChannelsMissingIsNotTrusted() {
        val table = Table(listOf("a", "b", "c").map { show(it, 18, "Later") })
        table.refresh(listOf(show("a", 18, "Later")), keys = setOf("a", "b", "c"))
        assertEquals(3, table.rows.size)
    }

    @Test fun channelsOnlyPartlyFetchedKeepTheRest() {
        val table = Table((18..23).map { show("one", it, "Show $it") })
        table.refresh(listOf(show("one", 18, "Show 18")), incomplete = setOf("one"))
        assertEquals(6, table.rows.size)
    }

    @Test fun gapFillingNeverTouchesTheProvidersListings() {
        val table = Table(listOf(show("one", 18, "Provider's")))
        table.refresh(listOf(show("one", 18, "Backup's", source = -2), show("one", 19, "Backup later", source = -2)), source = -2)
        assertEquals(listOf("Provider's", "Backup later"), table.titles("one"))
        // And the provider takes a gap over, even with the same words.
        table.refresh(listOf(show("one", 18, "Provider's"), show("one", 19, "Backup later")))
        assertTrue(table.rows.values.all { it.sourceId == 1L })
    }

    @Test fun playlistsWithTheSameGuideDoNotTakeTurnsToRewriteIt() {
        val table = Table((18..23).map { show("one", it, "Show $it") })
        assertEquals(0, table.refresh((18..23).map { show("one", it, "Show $it", source = 2) }, source = 2).changes)
        // The second one doesn't clear what the first one has.
        table.refresh(listOf(show("one", 18, "Show 18", source = 2)), source = 2)
        assertEquals(6, table.rows.size)
    }

    @Test fun aListingGivenTwiceSettles() {
        val guide = listOf(show("one", 18, "First"), show("one", 18, "Second"))
        val table = Table()
        table.refresh(guide)
        assertEquals(listOf("First"), table.titles("one"))
        assertEquals(0, table.refresh(guide).changes)
    }

    @Test fun bigGuidesAreWrittenInParts() {
        val guide = List(300) { ch -> List(20) { show("ch$ch", it, "Show $it") } }.flatten().sortedBy { it.start }
        val table = Table()
        table.refresh(guide)
        assertEquals(6_000, table.rows.size)
        assertEquals(0, table.refresh(guide.shuffled()).changes)
    }
}
