package dev.sysmoon.ferry.server.routes

import androidx.room.withTransaction
import dev.sysmoon.ferry.Logs
import dev.sysmoon.ferry.GuideJobs
import dev.sysmoon.ferry.data.BbcIplayer
import dev.sysmoon.ferry.data.CatchupProbe
import dev.sysmoon.ferry.data.SkyLineup
import dev.sysmoon.ferry.data.SourceEntity
import dev.sysmoon.ferry.data.epgKey
import dev.sysmoon.ferry.mqtt.MqttBridge
import dev.sysmoon.ferry.player.PlayTarget
import dev.sysmoon.ferry.server.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/** Groups, channels and favourites. */
internal fun Route.channelRoutes(api: ApiContext) {
    with(api) {
        get("/groups") { call.respond(g.db.channels().groups()) }
        post("/groups/hidden") {
            val req = call.receive<GroupPatch>()
            g.repository.setGroupHidden(req.group, req.hidden)
            g.guideWork.later(GuideJobs(sky = true)) // visible channels changed
            call.respond(OkDto())
        }
        get("/groups/detail") {
            val hidden = g.settings.hiddenGroups()
            call.respond(g.db.channels().groupSummary().map { GroupDto(it.name, it.count, it.name in hidden) })
        }
        // "Show only these groups": everything not listed is hidden, now and on future refreshes.
        put("/groups/visible") {
            g.repository.showOnlyGroups(call.receive<VisibleGroupsRequest>().visible.toSet())
            g.guideWork.later(GuideJobs(sky = true)) // visible channels changed
            call.respond(OkDto())
        }
        get("/channels") {
            val q = call.request.queryParameters["q"].orEmpty().trim()
            val group = call.request.queryParameters["group"].orEmpty()
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
            val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
            call.respond(
                ChannelPage(
                    total = g.db.channels().count(q, group),
                    items = g.db.channels().search(q, group, limit, offset).map { it.toDto() },
                )
            )
        }
        patch("/channels/{id}") {
            val id = call.parameters["id"]!!
            g.db.channels().get(id) ?: throw NotFound("No such channel")
            val patch = call.receive<ChannelPatch>()
            patch.favourite?.let { g.db.channels().setFavourite(id, it) }
            patch.hidden?.let { g.db.channels().setHidden(id, it) }
            call.respond(OkDto())
        }
        get("/favourites") { call.respond(g.db.channels().favourites().map { it.toDto() }) }
        // What each favourite is showing, and what follows. Channels without a guide are left out.
        get("/favourites/now") {
            val now = System.currentTimeMillis()
            val favourites = g.db.channels().favourites()
            val listings = favourites.map { it.epgKey }.distinct().chunked(500).flatMap { g.db.programmes().window(it, now, now + 6 * 3_600_000L) }
            call.respond(nowOn(favourites, listings, now))
        }
        // What is on a channel now and next, for setting reminders from Harbour.
        get("/channels/{id}/later") {
            val channel = g.db.channels().get(call.parameters["id"]!!) ?: throw NotFound("No such channel")
            val now = System.currentTimeMillis()
            val reminded = g.reminders.reminders.value.filter { it.epgKey == channel.epgKey }.map { it.start }.toSet()
            call.respond(later(g.db.programmes().upcoming(channel.epgKey, now, 40), reminded, now, 12))
        }
        // By name, quickly enough to follow someone typing. /guide/search looks in descriptions too, and is slow.
        get("/programmes") {
            val q = call.request.queryParameters["q"].orEmpty().trim()
            val pattern = titlePattern(q)
            if (pattern.length < 2) return@get call.respond(emptyList<FoundDto>())
            val now = System.currentTimeMillis()
            val listings = g.db.programmes().search(pattern, now, 300)
            val channels = listings.map { it.channelKey }.distinct().chunked(400).flatMap { g.db.channels().visibleByEpgKeys(it) }
            val reminded = g.reminders.reminders.value.map { it.epgKey to it.start }.toSet()
            call.respond(found(q, listings, channels, reminded, now, 12))
        }
        get("/reminders") { call.respond(g.reminders.reminders.value.map { it.toDto() }) }
        post("/reminders") {
            val input = call.receive<ReminderInput>()
            val channel = g.db.channels().get(input.channelId) ?: throw NotFound("No such channel")
            val now = System.currentTimeMillis()
            val programme = g.db.programmes().upcoming(channel.epgKey, now, 200).firstOrNull { it.start == input.start } ?: throw NotFound("That programme isn't in the guide any more")
            g.reminders.set(channel, programme, input.on)
            call.respond(OkDto())
        }
        // The reminders that have come due and nobody has shown yet. Taking them means showing them.
        post("/reminders/take") { call.respond(g.reminders.take().map { it.toDto() }) }
        get("/popular/now") { call.respond(popularNow(System.currentTimeMillis())) }
        post("/favourites/order") {
            val ids = call.receive<OrderRequest>().ids
            g.db.withTransaction { ids.forEachIndexed { i, id -> g.db.channels().setSortOrder(id, i) } }
            call.respond(OkDto())
        }
    }
}
