package dev.sysmoon.ferry.parse

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.xml.parsers.SAXParserFactory

class XmltvTest {
    // ---- Times

    @Test fun quickTimesMatchTheCalendar() {
        val stamp = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
        var at = LocalDateTime.of(1999, 12, 28, 23, 59, 58)
        while (at.year < 2101) {
            val text = at.format(stamp)
            val utc = at.toInstant(ZoneOffset.UTC).toEpochMilli()
            assertEquals(text, utc, XmltvTime.quick(text))
            assertEquals(text, utc - 19_800_000, XmltvTime.quick("$text +0530"))
            assertEquals(text, utc + 12_600_000, XmltvTime.quick("$text-0330"))
            at = at.plusHours(37).plusSeconds(11)
        }
    }

    @Test fun unusualTimesAreLeftToTheCarefulParser() {
        listOf("20260230120000 +0000", "20261330120000", "20261030250000", "20261030120000 BST", "2026-10-30 12:00", "20261030120000 +01:00", "0000103012000000")
            .forEach { assertNull(it, XmltvTime.quick(it)) }
        assertNull(XmltvTime.parse("20261330120000"))
        assertEquals(XmltvTime.parse("20240229120000 +0000"), XmltvTime.quick("20240229120000 +0000"))
    }

    // ---- Reading a guide

    /** Just enough of Android's pull parser, over a list of events read beforehand. */
    private class Pull : InvocationHandler {
        private class Event(val type: Int, val name: String?, val attributes: Map<String, String>, val depth: Int, val text: String = "")
        private val events = mutableListOf(Event(XmlPullParser.START_DOCUMENT, null, emptyMap(), 0))
        private var at = 0
        /** Start and stop attributes asked for: each is a date to work out. */
        var timesRead = 0
        val programmesSeen get() = events.take(at + 1).count { it.type == XmlPullParser.START_TAG && it.name == "programme" }

        /** The feed stops without its closing tag. */
        var cutOff = false

        private fun load(input: InputStream) {
            SAXParserFactory.newInstance().newSAXParser().parse(input, object : DefaultHandler() {
                var depth = 0
                override fun startElement(uri: String?, localName: String?, name: String, attributes: Attributes) {
                    events += Event(XmlPullParser.START_TAG, name, (0 until attributes.length).associate { attributes.getQName(it) to attributes.getValue(it) }, ++depth)
                }
                override fun endElement(uri: String?, localName: String?, name: String) { events += Event(XmlPullParser.END_TAG, name, emptyMap(), depth--) }
                override fun characters(ch: CharArray, start: Int, length: Int) { events += Event(XmlPullParser.TEXT, null, emptyMap(), depth, String(ch, start, length)) }
            })
            if (cutOff) events.removeAt(events.lastIndex)
            events += Event(XmlPullParser.END_DOCUMENT, null, emptyMap(), 0)
        }

        override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
            "setInput" -> load(args!![0] as InputStream)
            "next" -> events[++at].type
            "getEventType" -> events[at].type
            "getName" -> events[at].name
            "getDepth" -> events[at].depth
            "nextText" -> buildString { while (events[++at].type == XmlPullParser.TEXT) append(events[at].text) }
            "getAttributeValue" -> {
                if (args!![1] == "start" || args[1] == "stop") timesRead++
                events[at].attributes[args[1]]
            }
            else -> error(method.name)
        }
    }

    private fun programme(channel: String, hour: Int) =
        """<programme start="202610301${hour}0000 +0000" stop="202610301${hour}3000 +0000" channel="$channel"><title>$channel at $hour</title><desc>About it</desc></programme>"""

    private fun read(xml: String, wanted: Set<String>, listsChannels: Boolean = true, cutOff: Boolean = false): Pair<List<String>, Pull> = runBlocking {
        val pull = Pull().also { it.cutOff = cutOff }
        val parser = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(XmlPullParser::class.java), pull) as XmlPullParser
        val titles = mutableListOf<String>()
        val ids = mutableSetOf<String>()
        XmltvParser.parse(
            "<tv>$xml</tv>".byteInputStream(), parser, accept = { it in if (listsChannels) ids else wanted },
            onChannel = if (listsChannels) { id, _ -> if (id in wanted) ids += id } else null,
        ) { titles += it.title }
        titles to pull
    }

    private fun channel(id: String) = """<channel id="$id"><display-name>$id</display-name></channel>"""

    @Test fun readsTheWantedChannelsOnly() {
        val (titles, pull) = read(channel("a") + channel("b") + programme("a", 1) + programme("b", 1) + programme("b", 2), setOf("b"))
        assertEquals(listOf("b at 1", "b at 2"), titles)
        assertEquals("no dates worked out for the others", 4, pull.timesRead)
    }

    @Test fun aFeedWithNothingWantedIsLeftEarly() {
        val (titles, pull) = read(channel("a") + channel("b") + programme("a", 1) + programme("b", 1) + programme("b", 2), setOf("c"))
        assertTrue(titles.isEmpty())
        assertEquals(1, pull.programmesSeen)
    }

    @Test fun feedsThatMixChannelsAndProgrammesAreReadThrough() {
        val (titles, _) = read(channel("a") + programme("a", 1) + channel("b") + programme("b", 1), setOf("b"))
        assertEquals(listOf("b at 1"), titles)
    }

    @Test fun aGuideWithoutChannelsIsReadThrough() {
        assertEquals(listOf("b at 1"), read(programme("a", 1) + programme("b", 1), setOf("b"), listsChannels = false).first)
    }

    @Test fun aGuideThatIsCutOffIsAnError() {
        val whole = channel("a") + programme("a", 1)
        assertEquals(listOf("a at 1"), read(whole, setOf("a")).first)
        assertThrows(IOException::class.java) { read(whole, setOf("a"), cutOff = true) }
    }
}
