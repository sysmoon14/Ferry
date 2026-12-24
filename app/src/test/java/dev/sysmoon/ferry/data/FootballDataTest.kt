package dev.sysmoon.ferry.data

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** The scores service, its copy on disk, and what happens when one of them lets Ferry down. */
class FootballDataTest {
    @get:Rule val dir = TemporaryFolder()

    private val asked = AtomicInteger()
    private var answer: (String) -> String = { day -> scoreboard(day, "1") }

    private fun scoreboard(day: String, score: String) = """{"events":[{"id":"$day","date":"2026-12-20T15:00Z","status":{"type":{"state":"in","shortDetail":"20'"}},
        "competitions":[{"competitors":[{"homeAway":"home","score":"$score","team":{"id":"1","displayName":"Leeds United"}},
        {"homeAway":"away","score":"0","team":{"id":"2","displayName":"Everton"}}]}]}]}"""

    private val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        asked.incrementAndGet()
        val body = answer(chain.request().url.queryParameter("dates") ?: "teams")
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }).build()

    private fun data() = FootballData(http, dir.root)
    private val today = FootballData.today()
    private val c = Competition.PREMIER_LEAGUE

    @Test fun nothingSavedIsNotTheSameAsNoMatches() = runBlocking {
        assertNull(data().saved(c, today, 2))
        answer = { """{"events":[]}""" }
        data().refresh(c, today, 2)
        assertEquals(emptyList<Fixture>(), data().saved(c, today, 2))
    }

    @Test fun lastTimesScoresComeStraightFromDisk() = runBlocking {
        assertEquals(3, data().refresh(c, today, 2).fixtures.size)
        answer = { throw IOException("offline") }
        val again = data() // a new launch
        val before = asked.get()
        assertEquals(3, again.saved(c, today, 2)!!.size)
        assertEquals(before, asked.get())
    }

    @Test fun onlyWhatIsOutOfDateIsAskedForAgain() = runBlocking {
        val data = data()
        data.refresh(c, today, 2)
        assertEquals(3, asked.get())
        data.refresh(c, today, 2)
        assertEquals(3, asked.get())
        // Scores as they stand now: today's day only.
        answer = { day -> scoreboard(day, "2") }
        val fresh = data.refresh(c, today, 2, scoresMaxAge = 0)
        assertEquals(4, asked.get())
        assertEquals(listOf("2", "1", "1"), fresh.fixtures.map { it.homeScore })
    }

    @Test fun anOutageKeepsTheOldScoresAndSaysSo() = runBlocking {
        data().refresh(c, today, 2)
        answer = { throw IOException("offline") }
        val answer = data().refresh(c, today, 2, scoresMaxAge = 0)
        assertEquals(3, answer.fixtures.size)
        assertTrue(answer.known)
        assertNotNull(answer.error)
        assertEquals(3, data().fixtures(c, today, 2).size)
    }

    @Test fun withNothingSavedAnOutageIsAnError() = runBlocking {
        answer = { throw IOException("offline") }
        val answer = data().refresh(c, today, 2)
        assertFalse(answer.known)
        assertNotNull(answer.error)
        assertTrue(runCatching { data().fixtures(c, today, 2) }.isFailure)
    }

    @Test fun aSignInPageIsNotSavedAsScores() = runBlocking {
        data().refresh(c, today, 0)
        answer = { "<html>Welcome to the hotel</html>" }
        val answer = data().refresh(c, today, 0, scoresMaxAge = 0)
        assertNotNull(answer.error)
        assertEquals("1", answer.fixtures.single().homeScore)
        assertEquals("1", data().saved(c, today, 0)!!.single().homeScore)
        assertEquals(1, dir.root.listFiles()!!.size) // and no half-written file left behind
    }
}
