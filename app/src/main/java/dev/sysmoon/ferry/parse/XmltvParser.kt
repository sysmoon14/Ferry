package dev.sysmoon.ferry.parse

import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.io.InputStream

data class XmltvProgramme(
    val channel: String,
    val start: Long,
    val stop: Long,
    val title: String,
    val description: String?,
)

/**
 * Streaming XMLTV parser. Pass a fresh XmlPullParser (android.util.Xml.newPullParser()
 * on device). Calls [onProgramme] for each programme whose channel passes [accept],
 * so whole-country guides can be filtered down to the channels you actually have.
 *
 * With [onChannel], a feed that lists its channels first and has none that [accept] wants is
 * left at its first programme: the rest would be megabytes read for nothing.
 *
 * Throws if the feed stops before its closing tag, which the pull parser itself lets pass: half a
 * guide mustn't look like a guide with half its programmes removed.
 */
object XmltvParser {
    suspend fun parse(
        input: InputStream,
        parser: XmlPullParser,
        accept: (String) -> Boolean = { true },
        /** Called for each <channel> (they come before the programmes) with its id and display names. */
        onChannel: ((id: String, names: List<String>) -> Unit)? = null,
        /** Suspending, so callers can write batches to the database without blocking a thread. */
        onProgramme: suspend (XmltvProgramme) -> Unit,
    ) {
        parser.setInput(input, null)
        var channels = 0
        var wanted = 0
        var complete = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "channel" && onChannel != null) {
                val id = parser.getAttributeValue(null, "id")
                val names = mutableListOf<String>()
                val depth = parser.depth
                while (!(parser.next() == XmlPullParser.END_TAG && parser.depth == depth)) {
                    if (parser.eventType == XmlPullParser.END_DOCUMENT) break
                    if (parser.eventType != XmlPullParser.START_TAG) continue
                    if (parser.name == "display-name") names += parser.nextText().trim() else skip(parser)
                }
                if (id != null) {
                    onChannel(id, names)
                    channels++
                    if (accept(id)) wanted++
                }
            } else if (event == XmlPullParser.START_TAG && parser.name == "programme") {
                // After a single channel this may be a feed that puts each channel's programmes after it.
                if (channels > 1 && wanted == 0) return
                val channel = parser.getAttributeValue(null, "channel")
                val times = if (channel != null && accept(channel)) times(parser) else null
                if (channel != null && times != null) {
                    readProgramme(parser, channel, times.first, times.second)?.let { onProgramme(it) }
                } else {
                    skip(parser)
                }
            } else if (event == XmlPullParser.END_TAG && parser.depth == 1) {
                complete = true
            }
            event = parser.next()
        }
        if (!complete) throw IOException("the guide was cut off")
    }

    private fun times(p: XmlPullParser): Pair<Long, Long>? {
        val start = XmltvTime.parse(p.getAttributeValue(null, "start")) ?: return null
        val stop = XmltvTime.parse(p.getAttributeValue(null, "stop")) ?: return null
        return start to stop
    }

    private fun readProgramme(p: XmlPullParser, channel: String, start: Long, stop: Long): XmltvProgramme? {
        var title: String? = null
        var desc: String? = null
        val depth = p.depth
        while (!(p.next() == XmlPullParser.END_TAG && p.depth == depth)) {
            if (p.eventType == XmlPullParser.END_DOCUMENT) break
            if (p.eventType != XmlPullParser.START_TAG) continue
            when (p.name) {
                "title" -> if (title == null) title = p.nextText().trim() else skip(p)
                "desc" -> if (desc == null) desc = p.nextText().trim() else skip(p)
                else -> skip(p)
            }
        }
        return title?.takeIf { it.isNotEmpty() }?.let { XmltvProgramme(channel, start, stop, it, desc) }
    }

    private fun skip(p: XmlPullParser) {
        if (p.eventType != XmlPullParser.START_TAG) return
        var depth = 1
        while (depth != 0) {
            when (p.next()) {
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }
}
