package dev.sysmoon.ferry.server

import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.ProgrammeEntity
import dev.sysmoon.ferry.data.Settings
import dev.sysmoon.ferry.data.SourceType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ApiHelpersTest {
    // ---- Slow results computed in the background (guide search, football candidates)

    private fun await(results: BackgroundResults, key: String, work: suspend () -> JsonElement): JsonElement = runBlocking {
        withTimeout(5_000) {
            var value = results.get(key, work)
            while (value == null) { delay(10); value = results.get(key, work) }
            value
        }
    }

    @Test
    fun firstRequestStartsTheWorkAndLaterOnesGetTheResult() {
        val runs = AtomicInteger()
        val results = BackgroundResults(CoroutineScope(Dispatchers.Default))
        val work: suspend () -> JsonElement = { runs.incrementAndGet(); delay(50); JsonPrimitive("done") }
        assertNull("nothing yet on the first ask", results.get("k", work))
        assertEquals(JsonPrimitive("done"), await(results, "k", work))
        // The same key again is answered from the result, not by running the work again.
        assertEquals(JsonPrimitive("done"), results.get("k", work))
        assertEquals(1, runs.get())
    }

    @Test
    fun resultsExpireSoTheMapCannotGrowForever() {
        val runs = AtomicInteger()
        val results = BackgroundResults(CoroutineScope(Dispatchers.Default), ttlMs = 300)
        val work: suspend () -> JsonElement = { JsonPrimitive(runs.incrementAndGet()) }
        assertEquals(JsonPrimitive(1), await(results, "k", work))
        Thread.sleep(450)
        assertNull("the old result has been dropped", results.get("k", work))
        assertEquals(JsonPrimitive(2), await(results, "k", work))
    }

    @Test
    fun failedWorkIsReportedInsteadOfPollingForever() {
        val results = BackgroundResults(CoroutineScope(Dispatchers.Default))
        val value = await(results, "k") { error("guide database is busy") }
        assertEquals(JsonPrimitive("guide database is busy"), value.jsonObject["error"])
    }

    // ---- Answers kept until something changes (the shortlist for /popular/now)

    @Test
    fun anAnswerIsWorkedOutOnceUntilItIsForgotten() = runBlocking {
        val runs = AtomicInteger()
        val kept = Kept { delay(20); runs.incrementAndGet() }
        assertEquals(listOf(1, 1, 1), List(3) { async(Dispatchers.Default) { kept.get() } }.awaitAll())
        kept.forget()
        assertEquals(2, kept.get())
        assertEquals(2, kept.get())
    }

    @Test
    fun anAnswerOutOfDateBeforeItIsReadyIsNotKept() = runBlocking {
        val runs = AtomicInteger()
        val kept = Kept { runs.incrementAndGet().also { delay(200) } }
        val first = async(Dispatchers.Default) { kept.get() }
        delay(80)
        kept.forget() // the channels changed while they were being read
        assertEquals(1, first.await())
        assertEquals(2, kept.get())
    }

    // ---- Guide search

    @Test
    fun searchTextBecomesAPatternThatFindsItAnywhere() {
        assertEquals("%match of the day%", likePattern("match of the day"))
        assertEquals("%100!% !_ !!%", likePattern("100% _ !"))
        // SQLite only ignores case for plain letters, so others match anything and are checked afterwards.
        assertEquals("%_lite caf_%", likePattern("élite café"))
        assertEquals("%%", likePattern(""))
    }

    // ---- Source validation

    @Test
    fun sourceUrlsMustBeHttp() {
        assertThrows(IllegalArgumentException::class.java) { SourceInput(name = "Provider", url = "ftp://example.com/list.m3u").validated() }
        assertThrows(IllegalArgumentException::class.java) { SourceInput(name = " ", url = "http://example.com/list.m3u").validated() }
        assertThrows(IllegalArgumentException::class.java) { SourceInput(name = "Provider", url = "http://example.com", refreshHours = 0).validated() }
        val ok = SourceInput(name = " Provider ", url = " http://example.com/list.m3u", epgUrl = "  ").validated()
        assertEquals("Provider", ok.name)
        assertNull("a blank guide URL is no guide URL", ok.epgUrl)
    }

    @Test
    fun bbcSourcesCarryARegionAndNoLogin() {
        val bbc = SourceInput(name = "BBC", type = SourceType.BBC, url = "nowhere", username = "u", password = "p", refreshHours = 500).validated()
        assertNull(bbc.username)
        assertNull(bbc.password)
        assertTrue(bbc.refreshHours in 1..168)
    }

    // ---- What favourites are showing

    @Test
    fun favouritesSayWhatIsOnAndWhatFollows() {
        fun channel(id: String, tvg: String?) = ChannelEntity(id, 1, id, tvg, null, null, "http://x/$id", 0, null, favourite = true)
        fun show(key: String, start: Long, stop: Long, title: String) = ProgrammeEntity(key, start * 60_000, stop * 60_000, title, null, 1)
        val now = 100 * 60_000L
        val on = nowOn(
            listOf(channel("one", "one.uk"), channel("no-guide", null), channel("off air", "off.uk"), channel("two", "two.uk"), channel("Film Channel", null)),
            listOf(
                show("one.uk", 60, 100, "Ended this second"), show("one.uk", 100, 130, "News"), show("one.uk", 130, 160, "Drama"),
                show("off.uk", 160, 200, "Later"),
                // Two guides that disagree: the later start is the more precise one.
                show("two.uk", 0, 300, "To be announced"), show("two.uk", 90, 120, "Quiz"), show("two.uk", 180, 200, "After a gap"),
                show("Film Channel", 50, 150, "A film"),
            ), now,
        )
        assertEquals(listOf("one", "two", "Film Channel"), on.map { it.id })
        assertEquals(NowDto("one", "News", 100 * 60_000L, 130 * 60_000L, "Drama", 160 * 60_000L), on[0])
        assertEquals("Quiz", on[1].title)
        assertNull("a gap isn't next", on[1].next)
        assertEquals("A film", on[2].title)
    }

    // ---- What's on later, for setting reminders

    @Test
    fun laterStartsWithWhatIsOnAndListsEachSlotOnce() {
        fun show(start: Long, stop: Long, title: String) = ProgrammeEntity("one.uk", start * 60_000, stop * 60_000, title, null, 1)
        val now = 100 * 60_000L
        val listings = listOf(
            show(60, 100, "Ended this second"), show(0, 300, "To be announced"), show(90, 120, "Quiz"),
            // A second guide with the same programme a minute out, and one that starts half-way through it.
            show(120, 150, "Drama"), show(121, 150, "Drama"), show(130, 150, "Drama, part two"),
            show(180, 200, "After a gap"), show(200, 230, "News"),
        )
        val all = later(listings, setOf(180 * 60_000L), now, 12)
        assertEquals(listOf("Quiz", "Drama", "After a gap", "News"), all.map { it.title })
        assertEquals(listOf(false, false, true, false), all.map { it.reminder })
        assertEquals(listOf("Quiz", "Drama"), later(listings, emptySet(), now, 2).map { it.title })
        // Nothing on just now, but something later.
        assertEquals(listOf("News"), later(listOf(show(200, 230, "News")), emptySet(), now, 12).map { it.title })
    }

    // ---- Paired devices

    @Test
    fun pairedDevicesAreNamedFromTheirUserAgent() {
        assertEquals(
            "iPhone · Safari",
            ConfigServer.deviceLabel("Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"),
        )
        assertEquals(
            "Android · Chrome",
            ConfigServer.deviceLabel("Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"),
        )
        assertEquals("Home Assistant", ConfigServer.deviceLabel("HomeAssistant/2026.11 aiohttp/3.10 Python/3.13"))
        assertEquals("Unnamed device", ConfigServer.deviceLabel(null))
    }

    @Test
    fun aTokensIdDoesNotGiveTheTokenAway() {
        val token = "0123456789abcdef0123456789abcdef0123456789abcdef"
        val id = Settings.tokenId(token)
        assertEquals(id, Settings.tokenId(token))
        assertEquals(12, id.length)
        assertFalse(token.contains(id))
        assertNotEquals(id, Settings.tokenId(token.reversed()))
    }
}
