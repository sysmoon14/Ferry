package dev.sysmoon.ferry.server.routes

import dev.sysmoon.ferry.server.ApiContext
import dev.sysmoon.ferry.server.NotFound
import dev.sysmoon.ferry.server.OkDto
import dev.sysmoon.ferry.server.ReminderCancel
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.flow.first

/** Cancelling a reminder from the list. Setting one, and Harbour's reminder routes, are with the channels. */
internal fun Route.reminderRoutes(api: ApiContext) {
    with(api) {
        post("/reminders/cancel") {
            val r = call.receive<ReminderCancel>()
            // Not through the guide, like switching one off: its programme may have moved since, and a
            // match was never in there.
            val hit = g.settings.reminders.first().firstOrNull { it.channelId == r.channelId && it.start == r.start && it.fixtureId == r.fixtureId }
                ?: throw NotFound("That reminder has already gone")
            // MERGE: g.reminders.cancel(hit), so that one made by "every episode" doesn't come straight back
            g.settings.updateReminders { list -> list.filterNot { it.key == hit.key } }
            call.respond(OkDto())
        }
    }
}
