package dev.sysmoon.ferry.server.routes

import dev.sysmoon.ferry.data.BbcIplayer
import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.ChannelRepository
import dev.sysmoon.ferry.data.StreamQuality
import dev.sysmoon.ferry.data.XtreamClient
import dev.sysmoon.ferry.player.PlaybackState
import dev.sysmoon.ferry.server.ApiContext
import dev.sysmoon.ferry.server.ErrorDto
import dev.sysmoon.ferry.server.LiveDto
import dev.sysmoon.ferry.server.LiveFailedRequest
import dev.sysmoon.ferry.server.NotFound
import dev.sysmoon.ferry.server.OkDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Channels for Harbour to play itself, behind its menus. A stream's address has the TV account's name and password in it,
 * so these only answer apps on this TV, whoever is paired.
 */
internal fun Route.liveRoutes(api: ApiContext) {
    with(api) {
        val spare = Spare { g.repository.accountUsage(it) }

        // The best stream there is: ?skip=<id> (as often as needed) for the one after those, ?max=1080 for none sharper.
        get("/channels/{id}/stream") {
            if (!call.fromThisTv()) return@get call.respond(HttpStatusCode.Forbidden, ErrorDto("Only for apps on this TV"))
            val channel = g.db.channels().get(call.parameters["id"]!!) ?: return@get call.respond(LiveDto(why = "none"))
            // One stream at a time on each TV: there are only so many to go round.
            if (g.player.state.value.state.let { it == PlaybackState.PLAYING || it == PlaybackState.BUFFERING }) return@get call.respond(LiveDto(why = "playing"))
            val query = call.request.queryParameters
            val streams = suitable(g.player.streamsFor(channel), query.getAll("skip").orEmpty().toSet(), query["max"]?.toIntOrNull())
            var full = false
            for (s in streams) {
                if (BbcIplayer.isBbc(s.streamUrl)) {
                    val found = withContext(Dispatchers.IO) { g.bbc.resolve(s.streamUrl) }
                    if (found is BbcIplayer.Resolved.Ok) return@get call.respond(LiveDto(s.id, found.url, ChannelRepository.USER_AGENT))
                } else if (spare.on(s.sourceId, s.streamUrl)) return@get call.respond(LiveDto(s.id, s.streamUrl, ChannelRepository.USER_AGENT))
                else full = true
            }
            call.respond(LiveDto(why = if (full) "full" else "none"))
        }

        // One that wouldn't play moves down its channel's list for a while, just as when Ferry finds it out.
        post("/channels/{id}/stream/failed") {
            if (!call.fromThisTv()) return@post call.respond(HttpStatusCode.Forbidden, ErrorDto("Only for apps on this TV"))
            val channel = g.db.channels().get(call.parameters["id"]!!) ?: throw NotFound("No such channel")
            val failed = call.receive<LiveFailedRequest>().stream
            val streams = g.player.streamsFor(channel)
            if (streams.size > 1 && streams.any { it.id == failed }) g.player.noteFailure(failed)
            call.respond(OkDto())
        }
    }
}

/** An app on the TV itself is asking, rather than something else on the network. */
internal fun ApplicationCall.fromThisTv(): Boolean = loopback(request.local.remoteAddress)

/** Only an address as numbers will do, so a name is never looked up. */
internal fun loopback(address: String): Boolean =
    address.isNotEmpty() && address.all { it.isDigit() || it in "abcdefABCDEF.:" } && runCatching { InetAddress.getByName(address).isLoopbackAddress }.getOrDefault(false)

/** What is left of [streams], best first, without those already tried and those named as sharper than [max] lines. */
internal fun suitable(streams: List<ChannelEntity>, skip: Set<String>, max: Int?): List<ChannelEntity> =
    streams.filter { it.id !in skip && (max == null || (StreamQuality.parse(it.name).height ?: 0) <= max) }

/**
 * Whether a TV account has a stream to spare. A picture behind the menus must never cost another TV what it's watching, and
 * some providers make room for a new stream by dropping an old one. Asking takes a moment, so a yes holds for a minute.
 */
internal class Spare(private val clock: () -> Long = System::currentTimeMillis, private val usage: suspend (String) -> XtreamClient.Usage?) {
    private val asked = ConcurrentHashMap<Long, Long>()

    suspend fun on(source: Long, url: String): Boolean {
        val now = clock()
        asked[source]?.let { if (now - it in 0 until HOLDS_MS) return true }
        // Not saying isn't the same as being full. The provider will turn the stream down itself if it is.
        val u = withTimeoutOrNull(PATIENCE_MS) { usage(url) }
        if (u != null && u.allowed > 0 && u.inUse >= u.allowed) return false
        asked[source] = now
        return true
    }

    private companion object {
        const val HOLDS_MS = 60_000L
        const val PATIENCE_MS = 1_500L
    }
}
