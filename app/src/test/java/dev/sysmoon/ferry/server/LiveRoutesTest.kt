package dev.sysmoon.ferry.server

import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.XtreamClient.Usage
import dev.sysmoon.ferry.server.routes.Spare
import dev.sysmoon.ferry.server.routes.fromThisTv
import dev.sysmoon.ferry.server.routes.loopback
import dev.sysmoon.ferry.server.routes.suitable
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL

class LiveRoutesTest {
    private fun stream(id: String, name: String) = ChannelEntity(id = id, sourceId = 1, name = name, tvgId = null, logo = null, groupTitle = null, streamUrl = "http://tv/$id.ts", position = 0, number = null)

    // ---- Who may have a stream's address

    @Test
    fun onlyThisTvsOwnAddressesCount() {
        for (mine in listOf("127.0.0.1", "127.8.9.1", "::1", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1")) assertTrue(mine, loopback(mine))
        // A name could be looked up and answered by anyone, so none of them do.
        for (other in listOf("192.168.1.20", "10.0.0.1", "fe80::1", "8.8.8.8", "localhost", "unknown", "", "127.0.0.1.evil.com")) assertFalse(other, loopback(other))
    }

    @Test
    fun theServerKnowsThisTvFromTheRestOfTheNetwork() {
        val server = embeddedServer(CIO, port = 0, host = "0.0.0.0") { routing { get("/") { call.respondText(call.fromThisTv().toString()) } } }.start(wait = false)
        try {
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            assertEquals("true", URL("http://127.0.0.1:$port/").readText())
            // Going in by this machine's own network address, it looks like a call from the network.
            val lan = NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.asSequence() }.firstOrNull { it is Inet4Address }?.hostAddress
            assumeTrue("no network here", lan != null)
            assertEquals("false", URL("http://$lan:$port/").readText())
        } finally {
            server.stop(0, 0)
        }
    }

    // ---- Which stream

    @Test
    fun theBestStreamThatHasNotBeenTriedAndIsNotTooSharp() {
        val all = listOf(stream("a", "Sky Sports UHD 4K"), stream("b", "Sky Sports FHD"), stream("c", "Sky Sports 720p"), stream("d", "Sky Sports"))
        fun ids(skip: Set<String>, max: Int?) = suitable(all, skip, max).map { it.id }
        assertEquals(listOf("a", "b", "c", "d"), ids(emptySet(), null))
        assertEquals(listOf("b", "c", "d"), ids(emptySet(), 1080))
        assertEquals("one that doesn't say is let through", listOf("c", "d"), ids(setOf("b"), 1080))
        assertEquals(emptyList<String>(), suitable(all.take(1), emptySet(), 1080))
    }

    // ---- Never the last stream somebody else is watching

    @Test
    fun aFullAccountIsLeftAlone() = runBlocking {
        var usage: Usage? = Usage(2, 2)
        var asks = 0
        var now = 1_000L
        val spare = Spare({ now }) { asks++; usage }
        assertFalse(spare.on(1, "u"))
        // Being full isn't remembered: whoever it was may have stopped.
        usage = Usage(1, 2)
        assertTrue(spare.on(1, "u"))
        assertEquals(2, asks)
        // Room is, for a minute, so going along a row doesn't ask the provider at every channel.
        now += 59_000
        assertTrue(spare.on(1, "u"))
        assertEquals(2, asks)
        now += 2_000
        usage = Usage(2, 2)
        assertFalse(spare.on(1, "u"))
        // Another account is another question.
        usage = Usage(0, 1)
        assertTrue(spare.on(2, "v"))
    }

    @Test
    fun aProviderThatDoesNotSayOrIsSlowIsTakenToHaveRoom() = runBlocking {
        assertTrue(Spare { null }.on(1, "u"))
        assertTrue("no limit", Spare { Usage(3, 0) }.on(1, "u"))
        val began = System.nanoTime()
        assertTrue(Spare { delay(20_000); Usage(2, 2) }.on(1, "u"))
        assertTrue((System.nanoTime() - began) / 1_000_000 < 5_000)
    }
}
