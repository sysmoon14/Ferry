package dev.sysmoon.ferry

import android.os.Build
import android.provider.Settings
import dev.sysmoon.ferry.player.PlayTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What came of a command. [BLOCKED]: Ferry isn't on screen, and Android won't let it open itself. */
enum class CommandResult { DONE, UNKNOWN, BLOCKED }

/** One entry point for commands arriving from MQTT and the web API. */
class RemoteCommands(private val graph: AppGraph) {

    /** Ferry can come to the front by itself. From Android 10 that takes "Display over other apps" (see README). */
    val canOpen: Boolean
        get() = graph.uiVisible.value || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(graph.context)

    /** Tunes [target], opening Ferry if need be. */
    suspend fun play(target: PlayTarget): CommandResult {
        val allowed = canOpen
        runCatching { graph.context.startActivity(DeepLinks.playIntent(graph.context, target)) }
            .onFailure { Logs.w(TAG, "Couldn't bring Ferry to the front", it) }
        if (allowed) return CommandResult.DONE
        // Android refuses without a word, and a few TVs let it through all the same: see what happened.
        if (withTimeoutOrNull(OPENS_WITHIN_MS) { graph.uiVisible.first { it } } != null) return CommandResult.DONE
        Logs.w(TAG, "Couldn't open Ferry: \"Display over other apps\" is off")
        return CommandResult.BLOCKED
    }

    /**
     * On the main thread, like the remote's own keys: MQTT and the web API call this from
     * background threads, and the player's zap/tune bookkeeping is main-thread only. Channel
     * up/down go through zap, which cancels a tune still in flight, so quick presses from Home
     * Assistant can't land out of order.
     */
    suspend fun key(key: String): CommandResult = withContext(Dispatchers.Main.immediate) {
        // Nothing on: there is no channel to go up from, and tuning one here would play sound behind
        // whatever is on screen. Ferry opens on the last channel instead.
        val on = graph.player.state.value.channel != null
        when (key.lowercase().trim()) {
            "up", "channel_up", "next" -> if (on) graph.player.zap(1) else return@withContext play(PlayTarget.Last)
            "down", "channel_down", "prev", "previous" -> if (on) graph.player.zap(-1) else return@withContext play(PlayTarget.Last)
            "stop" -> graph.player.stop()
            "pause", "play_pause", "toggle" -> graph.player.togglePause()
            "last", "previous_channel" -> if (on) graph.player.previousChannel() else return@withContext play(PlayTarget.Last)
            "live" -> graph.player.goLive()
            else -> return@withContext CommandResult.UNKNOWN
        }
        CommandResult.DONE
    }

    /** Tunes what [payload] names: see [target]. */
    suspend fun playPayload(payload: String) { target(payload)?.let { play(it) } }

    /** A choice from Home Assistant's favourites: that favourite, even when its name is a number ("5"). */
    suspend fun playFavourite(name: String) {
        val favourite = graph.db.channels().favourites().firstOrNull { it.name == name }
        if (favourite != null) play(PlayTarget.Id(favourite.id)) else playPayload(name)
    }

    companion object {
        private const val TAG = "RemoteCommands"
        /** Long enough for a slow TV to draw Ferry from cold. */
        private const val OPENS_WITHIN_MS = 4_000L

        /** Free-form play payload: "tvg:BBCOne.uk", "id:3fa2…", "number:101", "101", or a channel name. */
        fun target(payload: String): PlayTarget? {
            val p = payload.trim()
            return when {
                p.startsWith("tvg:") -> PlayTarget.Tvg(p.removePrefix("tvg:"))
                p.startsWith("id:") -> PlayTarget.Id(p.removePrefix("id:"))
                p.startsWith("number:") -> p.removePrefix("number:").toIntOrNull()?.let { PlayTarget.Number(it) }
                p.toIntOrNull() != null -> PlayTarget.Number(p.toInt())
                p.isNotEmpty() -> PlayTarget.Name(p)
                else -> null
            }
        }
    }
}
