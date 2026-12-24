package dev.sysmoon.ferry.mqtt

import dev.sysmoon.ferry.data.MqttConfig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/** Just enough of a broker: it answers, notes who connected and what was published, and can hang up. */
private class TinyBroker(private val answer: Int = 0) : AutoCloseable {
    private val server = ServerSocket(0)
    val port: Int = server.localPort
    val clientIds: MutableList<String> = Collections.synchronizedList(ArrayList())
    val published: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val open: MutableList<Socket> = Collections.synchronizedList(ArrayList())

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: IOException) { break }
                open += s
                thread(isDaemon = true) { runCatching { serve(s) } }
            }
        }
    }

    private fun serve(s: Socket) {
        val input = DataInputStream(s.getInputStream())
        val out = s.getOutputStream()
        fun text(b: ByteArray, at: Int): String {
            val n = ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff)
            return String(b, at + 2, n)
        }
        while (true) {
            val head = input.readUnsignedByte()
            var length = 0; var shift = 0
            do { val b = input.readUnsignedByte(); length = length or ((b and 0x7f) shl shift); shift += 7 } while (b and 0x80 != 0)
            val body = ByteArray(length).also(input::readFully)
            when (head shr 4) {
                1 -> { clientIds += text(body, 10); out.write(byteArrayOf(0x20, 2, 0, answer.toByte())); if (answer != 0) return s.close() }
                3 -> {
                    val topic = text(body, 0)
                    val id = 2 + topic.length
                    published += topic + "=" + String(body, id + 2, body.size - id - 2)
                    out.write(byteArrayOf(0x40, 2, body[id], body[id + 1]))
                }
                8 -> out.write(byteArrayOf(0x90.toByte(), 3, body[0], body[1], 1))
                12 -> out.write(byteArrayOf(0xD0.toByte(), 0))
                14 -> return s.close()
            }
            out.flush()
        }
    }

    fun hangUp() { synchronized(open) { open.forEach { runCatching { it.close() } }; open.clear() } }
    override fun close() { server.close(); hangUp() }
}

class MqttLinkTest {
    private var broker = TinyBroker()
    private fun config(port: Int = broker.port) = MqttConfig(enabled = true, host = "127.0.0.1", port = port, username = "someone", password = "not-this-one")

    @After fun stop() = broker.close()

    @Test
    fun aDroppedConnectionIsNoticedAtOnceAndTheNextHasTheSameId() = runBlocking {
        val first = MqttLink(config(), "ferry-box1")
        first.connect("ferry/box1/availability")
        first.publish("ferry/box1/availability", "online")
        assertFalse(first.lost.isCompleted)
        broker.hangUp()
        assertNotNull("noticed without publishing anything", withTimeoutOrNull(2_000) { first.lost.await() })

        val second = MqttLink(config(), "ferry-box1")
        second.connect("ferry/box1/availability")
        second.publish("ferry/box1/availability", "online")
        second.close("ferry/box1/availability")
        // The same id: the broker ends the old connection first, so its "offline" can't come last.
        assertEquals(listOf("ferry-box1", "ferry-box1"), broker.clientIds.toList())
        assertEquals(listOf("online", "online", "offline"), broker.published.map { it.substringAfter('=') })
        assertTrue(second.lost.isCompleted)
    }

    @Test
    fun aRefusedLoginIsSaidPlainlyWithoutThePassword() = runBlocking {
        broker.close()
        broker = TinyBroker(answer = 5)
        val link = MqttLink(config(), "ferry-box1")
        val e = runCatching { withTimeout(5_000) { link.connect(null) } }.exceptionOrNull()!!
        val why = MqttLink.reason(e, config())
        assertEquals("The broker didn't accept the username or password", why)
        assertFalse(why.contains("not-this-one"))
        assertEquals(why, MqttLink.reason(link.lost.await(), config()))
    }

    @Test
    fun noBrokerThereIsSaidPlainlyToo() = runBlocking {
        val port = broker.port
        broker.close()
        val link = MqttLink(config(port), "ferry-box1")
        val e = runCatching { withTimeout(5_000) { link.connect(null) } }.exceptionOrNull()!!
        assertEquals("Nothing answered at 127.0.0.1:$port", MqttLink.reason(e, config(port)))
        assertEquals("Can't find broker.example on the network", MqttLink.reason(RuntimeException(java.net.UnknownHostException("broker.example")), config().copy(host = "broker.example")))
    }

    @Test
    fun retriesGetFurtherApartAndStartAfreshAfterAConnectionThatHeld() {
        var now = 1_000_000L
        val retry = Retry { now }
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 15_000L, 15_000L), List(5) { retry.nextDelay() })
        retry.connected(); now += 5_000
        assertEquals("let go again within seconds: that wasn't a recovery", 15_000L, retry.nextDelay())
        retry.connected(); now += 61_000
        assertEquals(1_000L, retry.nextDelay())
        assertEquals(2_000L, retry.nextDelay())
    }
}
