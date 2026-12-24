package dev.sysmoon.ferry.server.routes

import dev.sysmoon.ferry.server.ApiContext
import dev.sysmoon.ferry.server.UpdateDto
import dev.sysmoon.ferry.server.UpdateRequest
import dev.sysmoon.ferry.update.UpdateState
import dev.sysmoon.ferry.update.Updater
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/** Ferry's own version: what is installed, what is out, and starting the update. */
internal fun Route.updateRoutes(api: ApiContext) {
    with(api) {
        get("/update") { call.respond(updateStatus()) }
        // {install: true} downloads it and asks on the TV; otherwise looks for a newer release.
        post("/update") {
            if (call.receive<UpdateRequest>().install) g.updater.install() else g.updater.check()
            call.respond(updateStatus())
        }
    }
}

private fun ApiContext.updateStatus(): UpdateDto {
    val state = g.updater.state.value
    val installed = g.updater.installedVersion
    val latest = g.updater.latest.value?.version
    return UpdateDto(
        installed = installed,
        latest = latest,
        newer = latest != null && Updater.isNewer(latest, installed),
        state = when (state) {
            UpdateState.Idle -> "idle"
            UpdateState.Checking -> "checking"
            UpdateState.UpToDate -> "latest"
            is UpdateState.Available -> "available"
            is UpdateState.Downloading -> "downloading"
            is UpdateState.Installing -> "installing"
            is UpdateState.Failed -> "failed"
        },
        percent = (state as? UpdateState.Downloading)?.percent ?: 0,
        error = (state as? UpdateState.Failed)?.message,
    )
}
