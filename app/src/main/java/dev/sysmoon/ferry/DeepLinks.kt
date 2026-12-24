package dev.sysmoon.ferry

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import dev.sysmoon.ferry.player.PlayTarget

sealed interface LaunchAction {
    data class Play(val target: PlayTarget) : LaunchAction
    data object Guide : LaunchAction
    /** The Sports screen, on one match's streams when [fixtureId] is set. */
    data class Football(val fixtureId: String?) : LaunchAction
}

/**
 * ferry://channel/<channelId>     add ?tvg=<tvg-id> to still find it after the playlist renames it
 * ferry://stream/<channelId>      that stream only, as the provider list plays it (no fallback)
 * ferry://tvg/<tvg-id>            e.g. ferry://tvg/BBCOne.uk  (best for HA / NFC: survives re-imports)
 * ferry://number/<n>
 * ferry://name/<channel name>
 * ferry://last
 * ferry://guide
 * ferry://football                 the Sports screen
 * ferry://football/<espn event id>  a match's streams (ids from /api/football/fixtures or HA's next match sensor)
 *
 * am start -a dev.sysmoon.ferry.action.PLAY --es tvg_id BBCOne.uk
 */
object DeepLinks {
    const val ACTION_PLAY = "dev.sysmoon.ferry.action.PLAY"
    private const val ASKED_AT = "asked_at"
    private const val GOOD_FOR_MS = 60_000L

    /**
     * Used by MQTT and the web API to start playback. Going through the activity (rather than
     * the player directly) brings Ferry to the front if another app is showing. From the
     * background this needs "Display over other apps" — see README.
     */
    fun playIntent(context: Context, target: PlayTarget): Intent =
        Intent(context, MainActivity::class.java).apply {
            action = ACTION_PLAY
            putExtra(ASKED_AT, SystemClock.elapsedRealtime())
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            when (target) {
                is PlayTarget.Id -> { putExtra("channel_id", target.id); putExtra("exact", target.exact) }
                is PlayTarget.Tvg -> putExtra("tvg_id", target.tvgId)
                is PlayTarget.Number -> putExtra("number", target.number)
                is PlayTarget.Name -> putExtra("name", target.name)
                PlayTarget.Last -> Unit
            }
        }

    /**
     * Android keeps a request it didn't let open Ferry, and hands it over whenever Ferry is next opened. By then
     * nobody is waiting for that channel. One without a time (an `am start`, say) is always good.
     */
    fun outOfDate(askedAt: Long, now: Long): Boolean = askedAt >= 0 && now - askedAt > GOOD_FOR_MS

    fun parse(intent: Intent?): LaunchAction? {
        intent ?: return null
        return when (intent.action) {
            ACTION_PLAY -> {
                if (outOfDate(intent.getLongExtra(ASKED_AT, -1L), SystemClock.elapsedRealtime())) return null
                val target = intent.getStringExtra("channel_id")?.let { PlayTarget.Id(it, intent.getBooleanExtra("exact", false)) }
                    ?: intent.getStringExtra("tvg_id")?.let { PlayTarget.Tvg(it) }
                    ?: intent.getStringExtra("name")?.let { PlayTarget.Name(it) }
                    ?: intent.getIntExtra("number", -1).takeIf { it > 0 }?.let { PlayTarget.Number(it) }
                    ?: PlayTarget.Last
                LaunchAction.Play(target)
            }
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return null
                if (uri.scheme != "ferry") return null
                val arg = uri.pathSegments.firstOrNull()
                when (uri.host) {
                    "channel" -> arg?.let { LaunchAction.Play(PlayTarget.Id(it, tvgId = uri.getQueryParameter("tvg"))) }
                    "stream" -> arg?.let { LaunchAction.Play(PlayTarget.Id(it, exact = true)) }
                    "tvg" -> arg?.let { LaunchAction.Play(PlayTarget.Tvg(it)) }
                    "number" -> arg?.toIntOrNull()?.let { LaunchAction.Play(PlayTarget.Number(it)) }
                    "name" -> arg?.let { LaunchAction.Play(PlayTarget.Name(it)) }
                    "last" -> LaunchAction.Play(PlayTarget.Last)
                    "guide" -> LaunchAction.Guide
                    "football", "sports" -> LaunchAction.Football(arg)
                    else -> null
                }
            }
            else -> null
        }
    }
}
