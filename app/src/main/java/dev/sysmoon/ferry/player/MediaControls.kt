package dev.sysmoon.ferry.player

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState as Playback
import dev.sysmoon.ferry.data.displayName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Tells Android what's on, so its own media controls (and anything that uses them) can show it,
 * pause it and change channel. Made with the first channel played: opening Ferry doesn't wait for it.
 */
class MediaControls(context: Context, private val player: PlayerController, private val scope: CoroutineScope) {
    private data class Shown(val channel: String, val title: String?, val state: PlaybackState)

    private val session by lazy {
        MediaSession(context, "Ferry").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { scope.launch { player.resume() } }
                override fun onPause() { scope.launch { player.pause() } }
                override fun onStop() { scope.launch { player.stop() } }
                override fun onSkipToNext() = player.zap(1)
                override fun onSkipToPrevious() = player.zap(-1)
                override fun onFastForward() = player.seekBy(SKIP_MS)
                override fun onRewind() = player.seekBy(-SKIP_MS)
            })
        }
    }
    private var made = false

    init {
        scope.launch(Dispatchers.Main) {
            player.state.map { s -> s.channel?.let { Shown(it.displayName, s.now?.title, s.state) } }
                .distinctUntilChanged()
                .collect(::show)
        }
    }

    private fun show(s: Shown?) {
        if (s == null) {
            if (made) {
                // Home Assistant, for one, reads the last state without asking whether it still counts.
                session.setPlaybackState(Playback.Builder().setState(Playback.STATE_STOPPED, Playback.PLAYBACK_POSITION_UNKNOWN, 0f).build())
                session.setMetadata(null)
                session.isActive = false
            }
            return
        }
        made = true
        val state = when (s.state) {
            PlaybackState.PLAYING -> Playback.STATE_PLAYING
            PlaybackState.PAUSED -> Playback.STATE_PAUSED
            PlaybackState.BUFFERING -> Playback.STATE_BUFFERING
            PlaybackState.ERROR -> Playback.STATE_ERROR
            PlaybackState.IDLE -> Playback.STATE_NONE
        }
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, s.title ?: s.channel)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, s.channel)
                .build()
        )
        session.setPlaybackState(
            Playback.Builder()
                .setState(state, Playback.PLAYBACK_POSITION_UNKNOWN, if (state == Playback.STATE_PLAYING) 1f else 0f)
                .setActions(ACTIONS)
                .build()
        )
        session.isActive = true
    }

    private companion object {
        const val SKIP_MS = 30_000L
        const val ACTIONS = Playback.ACTION_PLAY or Playback.ACTION_PAUSE or Playback.ACTION_PLAY_PAUSE or Playback.ACTION_STOP or
            Playback.ACTION_SKIP_TO_NEXT or Playback.ACTION_SKIP_TO_PREVIOUS or Playback.ACTION_FAST_FORWARD or Playback.ACTION_REWIND
    }
}
