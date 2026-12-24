package dev.sysmoon.ferry

import dev.sysmoon.ferry.data.SourceEntity
import dev.sysmoon.ferry.data.SourceType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class GuideWorkTest {
    private val playing = MutableStateFlow(false)
    private val done: MutableList<GuideJobs> = Collections.synchronizedList(ArrayList())
    private val passes = MutableStateFlow(0)
    private val atOnce = AtomicInteger()
    private var most = 0
    private var takes = 30L
    private var breaks = false

    private fun work(longestWaitMs: Long = 60_000) = GuideWork(
        CoroutineScope(Dispatchers.Default), playing, longestWaitMs, settleMs = 60, gatherMs = 40, failed = { },
    ) { jobs ->
        most = maxOf(most, atOnce.incrementAndGet())
        delay(takes)
        atOnce.decrementAndGet()
        done += jobs
        passes.value++
        if (breaks) throw OutOfMemoryError("a very big guide")
    }

    private suspend fun passes(n: Int) = withTimeout(5_000) { passes.first { it >= n } }

    @Test
    fun nothingPlayingMeansItRunsAndWhatIsAskedTogetherIsOnePass() = runBlocking {
        val w = work()
        w.later(GuideJobs(sky = true))
        w.later(GuideJobs(sky = true, gaps = true))
        w.later(GuideJobs(sources = setOf(1)))
        w.later(GuideJobs(sources = setOf(2, 1)))
        passes(1)
        delay(150)
        assertEquals(listOf(GuideJobs(setOf(1, 2), sky = true, gaps = true)), done.toList())
        assertTrue(w.waiting().none)
        assertTrue(w.underway().none)
    }

    @Test
    fun itWaitsForPlaybackToStopAndAGapBetweenChannelsIsNotThat() = runBlocking {
        playing.value = true
        val w = work()
        w.later(GuideJobs(sources = setOf(1)))
        delay(200)
        playing.value = false; delay(20); playing.value = true // stopped, and something else put on
        delay(150)
        assertEquals("nothing while it plays", 0, done.size)
        assertEquals(setOf(1L), w.waiting().sources)
        w.later(GuideJobs(gaps = true))
        playing.value = false
        passes(1)
        assertEquals(listOf(GuideJobs(setOf(1), gaps = true)), done.toList())
    }

    @Test
    fun itDoesNotWaitForEver() = runBlocking {
        playing.value = true
        work(longestWaitMs = 150).later(GuideJobs(gaps = true))
        passes(1)
        assertEquals(1, done.size)
    }

    @Test
    fun aButtonRunsStraightAwayAndCoversTheSameThingWaiting() = runBlocking {
        playing.value = true
        val w = work()
        w.later(GuideJobs(sources = setOf(1, 2), sky = true))
        delay(80)
        w.start(GuideJobs(sources = setOf(1)))
        assertEquals("shown as under way at once", setOf(1L), w.underway().sources)
        passes(1)
        assertEquals(GuideJobs(sources = setOf(1)), done.single())
        assertEquals("source 1 and the layout are done; source 2 still waits", GuideJobs(sources = setOf(2)), w.waiting())
    }

    @Test
    fun workTheCallerWaitsForIsQueuedInsteadWhilePlayingOrBusy() = runBlocking {
        val w = work()
        assertTrue(w.now(GuideJobs(sky = true), whilePlaying = false))
        assertEquals(1, done.size)
        playing.value = true
        assertFalse(w.now(GuideJobs(sky = true), whilePlaying = false))
        assertTrue(w.waiting().sky)
        assertTrue(w.now(GuideJobs(sky = true), whilePlaying = true))
        assertTrue("done now, so no longer waiting", w.waiting().none)
        takes = 200
        w.start(GuideJobs(sources = setOf(1)))
        delay(60)
        assertFalse("a download is running", w.now(GuideJobs(gaps = true), whilePlaying = true))
        passes(4)
        assertEquals("two passes never overlap", 1, most)
    }

    @Test
    fun aFailedPassDoesNotStopTheNext() = runBlocking {
        breaks = true
        val w = work()
        w.later(GuideJobs(sources = setOf(1)))
        passes(1)
        delay(50)
        assertTrue(w.underway().none)
        w.later(GuideJobs(sources = setOf(2)))
        passes(2)
        assertEquals(setOf(2L), done.last().sources)
    }

    @Test
    fun onlySourcesWhoseTimeHasComeAndThatCanLoadAreDue() {
        val now = 100 * 3_600_000L
        fun source(id: Long, type: SourceType, url: String, hoursAgo: Long, user: String? = null, retry: Long = 0) =
            SourceEntity(id = id, name = "s$id", type = type, url = url, username = user, lastRefreshed = now - hoursAgo * 3_600_000L, guideRetryAt = retry)
        assertEquals(
            "a guide that failed is tried again by itself, unless everything is due anyway",
            GuideJobs(sources = setOf(1L, 5L), guides = setOf(6L)),
            GuideWork.due(
                listOf(
                    source(1, SourceType.M3U, "http://example.com/list.m3u", 13),
                    source(2, SourceType.M3U, "http://example.com/other.m3u", 11),
                    source(3, SourceType.M3U, "", 99), // its link was left out of the backup it came from
                    source(4, SourceType.XTREAM, "http://example.com", 99),
                    source(5, SourceType.XTREAM, "http://example.com", 99, user = "someone", retry = now - 1),
                    source(6, SourceType.M3U, "http://example.com/a.m3u", 1, retry = now - 1),
                    source(7, SourceType.M3U, "http://example.com/b.m3u", 1, retry = now + 1),
                ), now,
            ),
        )
    }
}
