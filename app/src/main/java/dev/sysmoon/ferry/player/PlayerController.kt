package dev.sysmoon.ferry.player

import dev.sysmoon.ferry.Logs
import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import dev.sysmoon.ferry.data.BbcIplayer
import dev.sysmoon.ferry.data.XtreamClient
import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.epgKey
import dev.sysmoon.ferry.data.archiveDays
import dev.sysmoon.ferry.data.ChannelRepository
import dev.sysmoon.ferry.data.FerryDatabase
import dev.sysmoon.ferry.data.ProgrammeEntity
import dev.sysmoon.ferry.data.Settings
import dev.sysmoon.ferry.data.SkyMatcher
import dev.sysmoon.ferry.data.StreamQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface PlayTarget {
    /**
     * [exact]: that stream only, as the provider list plays it (no other streams, no fallback).
     * [tvgId] finds the channel again if the playlist has renamed it since (its id is made from its name).
     */
    data class Id(val id: String, val exact: Boolean = false, val tvgId: String? = null) : PlayTarget
    data class Tvg(val tvgId: String) : PlayTarget
    data class Number(val number: Int) : PlayTarget
    data class Name(val name: String) : PlayTarget
    data object Last : PlayTarget
}

enum class PlaybackState { IDLE, BUFFERING, PLAYING, PAUSED, ERROR }

/** Which list channel up/down moves through: the one the user started from in the guide. */
sealed interface ZapScope {
    data object Favourites : ZapScope
    data object All : ZapScope
    data class Group(val name: String) : ZapScope
    /** Sky layout: one Sky section in Sky number order, or every Sky channel when [section] is null. */
    data class Sky(val section: String?) : ZapScope
    /** Recently watched, newest first. */
    data object Recent : ZapScope
    /** A fixed list, e.g. the streams that might show a football match. */
    data class Ids(val label: String, val ids: List<String>) : ZapScope
}

data class NowPlaying(
    val channel: ChannelEntity? = null,
    val now: ProgrammeEntity? = null,
    val next: ProgrammeEntity? = null,
    val state: PlaybackState = PlaybackState.IDLE,
    val error: String? = null,
    /** True when playing a past programme from the provider's archive; [now] is that programme. */
    val catchup: Boolean = false,
    /** The stream actually playing: [channel] itself, or one of its folded duplicates. */
    val stream: ChannelEntity? = null,
    /** How many streams [channel] has (1 unless duplicates were merged into it). */
    val streamCount: Int = 1,
    /** Short message for the banner, e.g. after falling back to a backup stream. */
    val notice: String? = null,
    /** The stream on screen is HDR (PQ/HLG); false again after falling back to an SDR backup. */
    val hdr: Boolean = false,
) {
    val progress: Float?
        get() = now?.let {
            val span = (it.stop - it.start).coerceAtLeast(1)
            ((System.currentTimeMillis() - it.start).toFloat() / span).coerceIn(0f, 1f)
        }
}

/** How the picture fills a 16:9 screen (PlayerView resize modes). */
enum class Zoom(val label: String) { FIT("Fit"), FILL("Stretch"), ZOOM("Zoom") }

/** What the player is actually doing, for the stats overlay, `/api/status` and Home Assistant. */
data class PlayerStats(
    val width: Int = 0,
    val height: Int = 0,
    val frameRate: Float = 0f,
    /** Declared video bitrate (bit/s), or 0 when the stream doesn't say. */
    val bitrate: Int = 0,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val audioChannels: Int = 0,
    val decoder: String? = null,
    val droppedFrames: Int = 0,
    val renderedFrames: Int = 0,
    val bufferedMs: Long = 0,
    val tunnelled: Boolean = false,
    val hdr: Boolean = false,
) {
    val resolution: String? get() = if (width > 0) "${width}×$height" else null
}

/** An audio or subtitle track the viewer can pick. */
data class TrackOption(val group: Int, val track: Int, val label: String, val selected: Boolean)

/** Things worth telling Home Assistant about as they happen. */
sealed interface PlayerEvent {
    data class Failover(val reason: String, val fromStream: Int, val toStream: Int, val streamCount: Int, val channel: String) : PlayerEvent
    data class Backstop(val reason: String, val action: String, val channel: String) : PlayerEvent
}

/**
 * Single long-lived ExoPlayer shared by the UI, deep links, the web API and MQTT.
 * All player calls hop to Main; callers can be on any thread.
 */
@OptIn(UnstableApi::class)
class PlayerController(
    context: Context,
    private val db: FerryDatabase,
    private val settings: Settings,
    appScope: CoroutineScope,
    private val bbc: BbcIplayer,
    /** How many of its connections the account behind a stream's address has in use, if the provider says. */
    private val accountUsage: suspend (String) -> XtreamClient.Usage? = { null },
) {
    /**
     * Everything the controller launches runs on the main thread: ExoPlayer may only be touched
     * there, and a timer that read it from a background thread crashed Ferry. Database and
     * settings calls are suspend functions that move off the main thread themselves.
     */
    private val scope = CoroutineScope(appScope.coroutineContext + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(NowPlaying())
    val state: StateFlow<NowPlaying> = _state.asStateFlow()
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<PlayerEvent> = _events.asSharedFlow()
    private val _zoom = MutableStateFlow(Zoom.FIT)
    val zoom: StateFlow<Zoom> = _zoom.asStateFlow()

    val player: ExoPlayer
    private val trackSelector: androidx.media3.exoplayer.trackselection.DefaultTrackSelector
    /** Tunnelled playback is on (see [Settings.tunnelling]). */
    @Volatile var tunnelling: Boolean = false
        private set
    @Volatile private var decoderName_: String? = null

    init {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(ChannelRepository.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
            .setConstantBitrateSeekingEnabled(true)
        // Live IPTV: start fast (0.8 s), then build a deep buffer so a wobbly Wi-Fi moment doesn't
        // show as "buffering" — and after one does, wait for 5 s of video before resuming so it
        // doesn't happen again straight away. Capped in bytes too, so 4K streams don't eat memory
        // (48 MB ≈ 15 s at 25 Mbit/s, which is plenty; SD streams get the full 50 s).
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, START_BUFFER_MS, 5_000)
            .setTargetBufferBytes(48 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        // Decoder fallback: if the TV's preferred HEVC/AVC decoder fails to start, try the next
        // one rather than erroring. Tunnelling: video goes straight from decoder to display with
        // A/V sync done in hardware — on TV chipsets (MediaTek, Tegra) it's the difference between
        // smooth 4K HDR and dropped frames. Only used where the decoder supports it.
        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        trackSelector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context)
        // Off until the saved setting is read: a box that couldn't do it last time never tries again.
        scope.launch {
            tunnelling = settings.tunnelling()
            trackSelector.setParameters(trackSelector.buildUponParameters().setTunnelingEnabled(tunnelling))
            _zoom.value = runCatching { Zoom.valueOf(settings.zoom()) }.getOrDefault(Zoom.FIT)
        }
        player = ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http, extractors).setLoadErrorHandlingPolicy(StartPolicy { streamStarted }))
            .setLoadControl(load)
            .setTrackSelector(trackSelector)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val live = !_state.value.catchup && _state.value.channel != null
                // A live channel never really "ends": the provider dropped the connection.
                if (playbackState == Player.STATE_ENDED && live) {
                    reconnect("dropped")
                    return
                }
                if (playbackState == Player.STATE_ENDED && _state.value.catchup) {
                    recordingEnded()
                    return
                }
                // Mid-stream stall: it was playing, then buffers and never comes back.
                stallJob?.cancel()
                if (playbackState == Player.STATE_BUFFERING && live && streamStarted) watchStall()
                sync()
            }
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                val transfer = player.videoFormat?.colorInfo?.colorTransfer
                val hdr = transfer == androidx.media3.common.C.COLOR_TRANSFER_ST2084 ||
                    transfer == androidx.media3.common.C.COLOR_TRANSFER_HLG
                if (_state.value.hdr != hdr) _state.update { it.copy(hdr = hdr) }
            }
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                val f = player.videoFormat ?: return
                Logs.i(TAG, "Video ${f.width}×${f.height}@${f.frameRate.toInt()} ${f.sampleMimeType?.substringAfterLast('/')} ${f.bitrate / 1000} kbit/s" +
                    (player.audioFormat?.let { a -> ", audio ${a.sampleMimeType?.substringAfterLast('/')} ${a.channelCount}ch" } ?: "") +
                    (if (_state.value.hdr) ", HDR" else "") + (if (tunnelling) ", tunnelled" else ""))
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                stableJob?.cancel()
                if (isPlaying) {
                    streamStarted = true
                    watchdog?.cancel()
                    // Playing steadily again: a later failure starts a fresh round of backups.
                    stableJob = scope.launch(Dispatchers.Main) {
                        delay(STABLE_MS)
                        recovery.stable()
                    }
                }
                sync()
            }
            override fun onPlayerError(error: PlaybackException) {
                Logs.w(TAG, "Player error ${error.errorCodeName} on ${_state.value.stream?.name}: ${error.cause?.message ?: error.message}")
                // Some TVs (the Philips' MediaTek audio HAL, for one) can't open a tunnelled audio
                // track. Turn tunnelling off for good on this box and carry on with the same stream.
                if (tunnelling && (error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)) {
                    Logs.w(TAG, "Tunnelled playback failed (${error.errorCodeName}): switching it off on this TV")
                    tunnelling = false
                    trackSelector.setParameters(trackSelector.buildUponParameters().setTunnelingEnabled(false))
                    scope.launch { settings.setTunnelling(false) }
                    player.prepare()
                    player.playWhenReady = true
                    return
                }
                val live = !_state.value.catchup && _state.value.channel != null
                // HLS fell behind the live window (common after a hiccup): jump back to live
                // on the same stream rather than treating it as dead.
                if (live && error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition()
                    player.prepare()
                    return
                }
                if (live) {
                    // Before or during playback: move on to the channel's other streams,
                    // then keep retrying for a bit before giving up.
                    reconnect("failed", error)
                } else if (_state.value.catchup && (carriedOn || catchupPlayed() >= CATCHUP_WORKING_MS)) {
                    // It was playing (or was meant to carry on from a pause): don't leave them on an error.
                    recordingEnded()
                } else {
                    _state.update { it.copy(state = PlaybackState.ERROR, error = describe(error, it.catchup)) }
                }
            }
        })
        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
            ) {
                decoderName_ = decoderName
                Logs.i(TAG, "Video decoder $decoderName (${initializationDurationMs} ms)")
            }
            override fun onRenderedFirstFrame(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, output: Any, renderTimeMs: Long,
            ) {
                if (tunedAt == 0L) return // the surface changed size, not the channel
                Logs.i(TAG, "Picture ${android.os.SystemClock.elapsedRealtime() - tunedAt} ms after choosing")
                tunedAt = 0
            }
        })
        // Keep now/next fresh while something is playing.
        scope.launch {
            while (isActive) {
                delay(30_000)
                refreshProgrammes()
            }
        }
        // Backstop for anything the event-driven recovery misses.
        scope.launch {
            while (isActive) {
                delay(BACKSTOP_TICK_MS)
                backstop(System.currentTimeMillis())
            }
        }
    }

    // ---------- Stats, tracks, zoom

    /** A snapshot of what the player is doing (main thread). */
    suspend fun stats(): PlayerStats = withContext(Dispatchers.Main.immediate) {
        val v = player.videoFormat
        val a = player.audioFormat
        val c = player.videoDecoderCounters?.also { it.ensureUpdated() }
        PlayerStats(
            width = v?.width?.takeIf { it > 0 } ?: 0,
            height = v?.height?.takeIf { it > 0 } ?: 0,
            frameRate = v?.frameRate?.takeIf { it > 0 } ?: 0f,
            bitrate = v?.bitrate?.takeIf { it > 0 } ?: 0,
            videoCodec = v?.sampleMimeType?.substringAfterLast('/')?.let(::codecName),
            audioCodec = a?.sampleMimeType?.substringAfterLast('/')?.let(::codecName),
            audioChannels = a?.channelCount?.takeIf { it > 0 } ?: 0,
            decoder = decoderName_,
            droppedFrames = c?.droppedBufferCount ?: 0,
            renderedFrames = c?.renderedOutputBufferCount ?: 0,
            bufferedMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0),
            tunnelled = tunnelling,
            hdr = _state.value.hdr,
        )
    }

    private fun codecName(mime: String) = when (mime.lowercase()) {
        "avc" -> "H.264"; "hevc" -> "HEVC"; "mp4a-latm" -> "AAC"; "ac3" -> "AC-3"; "eac3" -> "E-AC-3"
        "mpeg" -> "MP3"; "mpeg-l2" -> "MP2"; "av01" -> "AV1"; "x-vnd.on2.vp9" -> "VP9"
        else -> mime.uppercase()
    }

    /** The audio tracks of what's playing, in the order the stream lists them. */
    suspend fun audioTracks(): List<TrackOption> = tracks(androidx.media3.common.C.TRACK_TYPE_AUDIO)
    /** Subtitle tracks of what's playing (none for most live streams). */
    suspend fun textTracks(): List<TrackOption> = tracks(androidx.media3.common.C.TRACK_TYPE_TEXT)

    private suspend fun tracks(type: Int): List<TrackOption> = withContext(Dispatchers.Main.immediate) {
        val out = mutableListOf<TrackOption>()
        player.currentTracks.groups.forEachIndexed { gi, g ->
            if (g.type != type) return@forEachIndexed
            for (ti in 0 until g.length) {
                if (!g.isTrackSupported(ti)) continue
                val f = g.getTrackFormat(ti)
                val lang = f.language?.takeIf { it != "und" }?.let { java.util.Locale.forLanguageTag(it).displayLanguage.ifBlank { it } }
                val name = f.label ?: lang
                val parts = listOfNotNull(
                    name,
                    if (type == androidx.media3.common.C.TRACK_TYPE_AUDIO) f.sampleMimeType?.substringAfterLast('/')?.let(::codecName) else null,
                    if (type == androidx.media3.common.C.TRACK_TYPE_AUDIO && f.channelCount > 0) "${f.channelCount}ch" else null,
                    if ((f.roleFlags and androidx.media3.common.C.ROLE_FLAG_DESCRIBES_VIDEO) != 0 && name?.contains("descri", true) != true) "audio description" else null,
                    if ((f.roleFlags and androidx.media3.common.C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0) "hard of hearing" else null,
                )
                val label = parts.ifEmpty { listOf("Track ${out.size + 1}") }.joinToString(" · ")
                // DASH streams (BBC) list the same track at several bitrates: one entry per track,
                // the selected one winning so the tick lands on it.
                val dup = out.indexOfFirst { it.label == label }
                val option = TrackOption(gi, ti, label, g.isTrackSelected(ti))
                if (dup < 0) out += option else if (option.selected) out[dup] = option
            }
        }
        out
    }

    /** Picks one audio track (by its [TrackOption]). */
    fun selectAudio(option: TrackOption) = selectTrack(androidx.media3.common.C.TRACK_TYPE_AUDIO, option)

    /** Picks a subtitle track, or none when [option] is null. */
    fun selectText(option: TrackOption?) = selectTrack(androidx.media3.common.C.TRACK_TYPE_TEXT, option)

    private fun selectTrack(type: Int, option: TrackOption?) {
        scope.launch {
            val groups = player.currentTracks.groups
            val b = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
            if (option == null) {
                b.setTrackTypeDisabled(type, true)
            } else {
                val g = groups.getOrNull(option.group) ?: return@launch
                b.setTrackTypeDisabled(type, false)
                b.setOverrideForType(androidx.media3.common.TrackSelectionOverride(g.mediaTrackGroup, option.track))
            }
            player.trackSelectionParameters = b.build()
            Logs.i(TAG, "Selected ${if (type == androidx.media3.common.C.TRACK_TYPE_AUDIO) "audio" else "subtitles"}: ${option?.label ?: "off"}")
        }
    }

    /** Picks how the picture fills the screen. Remembered across launches. */
    fun setZoom(z: Zoom) {
        _zoom.value = z
        scope.launch { settings.setZoom(z.name) }
    }

    // ---------- Backstop
    private var stuckSince = 0L
    private var lastFrames = -1L
    private var lastPosition = -1L

    /**
     * Every few seconds: is a live channel meant to be on but nothing is moving? Picture frozen
     * (no new frames), position not advancing, buffering, or stuck on an error. After a minute of
     * that, retune from scratch whatever state the player is in: first the same stream, then the
     * channel's next stream. At most 4 times in 10 minutes, so a dead channel isn't hammered.
     */
    private fun backstop(now: Long) {
        val s = _state.value
        val wanted = s.channel != null && !s.catchup && streams.isNotEmpty() &&
            (player.playWhenReady || s.state == PlaybackState.ERROR)
        if (!wanted) { stuckSince = 0; return }
        // In tunnelled mode the decoder renders straight to the display and the frame counters
        // don't always tick, so only the position is trusted there. Audio-only streams have no
        // video counters either: the position alone says it's moving.
        val frames = if (tunnelling) null else player.videoDecoderCounters?.let {
            it.ensureUpdated()
            (it.renderedOutputBufferCount + it.skippedOutputBufferCount + it.droppedBufferCount).toLong()
        }
        val position = player.currentPosition
        val moving = player.isPlaying && position != lastPosition && (frames == null || frames != lastFrames)
        lastFrames = frames ?: -1
        lastPosition = position
        if (moving) { stuckSince = 0; return }
        if (stuckSince == 0L) { stuckSince = now; return }
        if (now - stuckSince < BACKSTOP_STUCK_MS) return
        stuckSince = 0
        val action = recovery.onBackstop() ?: return
        val why = when {
            s.state == PlaybackState.ERROR -> "was stuck on an error"
            player.playbackState == Player.STATE_BUFFERING -> "kept buffering"
            else -> "froze"
        }
        Logs.w(TAG, "Backstop: stream $why for a minute, $action (state=${s.state}, exo=${player.playbackState})")
        val channel = s.channel ?: return
        _events.tryEmit(PlayerEvent.Backstop(why, if (action is Recovery.Action.Switch) "switch to stream ${action.index + 1}" else "retune", channel.name))
        player.stop()
        playJob?.cancel()
        playJob = scope.launch {
            val notice = if (action is Recovery.Action.Switch) "Stream $why — switching to stream ${action.index + 1} of ${streams.size}"
                else "Stream $why — retuning"
            playCurrentStream(channel, s.now, s.next, notice)
        }
    }

    private fun sync() {
        val s = when {
            player.playerError != null -> PlaybackState.ERROR
            player.playbackState == Player.STATE_BUFFERING -> PlaybackState.BUFFERING
            player.isPlaying -> PlaybackState.PLAYING
            player.playbackState == Player.STATE_READY -> PlaybackState.PAUSED
            else -> PlaybackState.IDLE
        }
        _state.update { it.copy(state = s, error = if (s == PlaybackState.ERROR) it.error else null) }
    }

    suspend fun resolve(target: PlayTarget): ChannelEntity? = when (target) {
        is PlayTarget.Id -> db.channels().get(target.id) ?: target.tvgId?.let { db.channels().byTvgId(it) }
        is PlayTarget.Tvg -> db.channels().byTvgId(target.tvgId)
        // The number the lists show: Sky's in the Sky layout (101 = BBC One), else the provider's, else
        // its place. A number no channel shows is nothing, not whatever happens to be that far down.
        is PlayTarget.Number -> db.channels().byShownNumber(target.number).firstOrNull()
        is PlayTarget.Name -> db.channels().byName(target.name)
        PlayTarget.Last -> settings.lastChannelId()?.let { db.channels().get(it) }
            ?: db.channels().atPosition(0)
    }

    private var zapScope: ZapScope = ZapScope.All
    private var playJob: Job? = null
    /** Counts the channel as watched once it has been on for a while. */
    private var watchedJob: Job? = null
    /** When the channel on its way was chosen, until its picture shows (for the log). */
    private var tunedAt = 0L

    /**
     * Channel up/down follows [z] from now on. Recently watched is taken as it is now: it is
     * reordered by watching, so following it live only ever went back and forth between two channels.
     */
    private suspend fun follow(z: ZapScope) {
        zapScope = if (z == ZapScope.Recent) ZapScope.Ids("Recently watched", settings.recents()) else z
    }

    /** Whatever was being tuned, flicked through or held on pause gives way to something newer. */
    private fun supersede() {
        playJob?.cancel()
        endZap()
        pausedLive = null
        carriedOn = false
        skipJob?.cancel()
        _skippingTo.value = null
    }

    // Streams of the channel being played, best first, and which one is on.
    @Volatile private var streams: List<ChannelEntity> = emptyList()
    /** Which stream of [streams] is on, and what to do when it fails. */
    private val recovery = Recovery()
    private val streamIndex: Int get() = recovery.index
    @Volatile private var streamStarted = false
    private var watchdog: Job? = null
    private var stallJob: Job? = null
    private var stableJob: Job? = null

    /**
     * Fire-and-forget start for UI callers. Runs in the app scope so it survives the guide
     * leaving the screen (BBC channels fetch a stream URL first and were being cancelled),
     * and cancels any start still in flight so rapid zapping can't land out of order.
     */
    fun start(channel: ChannelEntity, scope: ZapScope? = null) {
        // Already playing this channel live (e.g. picked it in the guide while it's in the mini
        // player): just carry on, don't retune.
        val cur = _state.value
        if (cur.channel?.id == (channel.primaryId ?: channel.id) && !cur.catchup && cur.error == null && streams.isNotEmpty()) {
            endZap()
            if (scope != null) this.scope.launch { follow(scope) }
            return
        }
        supersede()
        playJob = this.scope.launch { play(channel, scope) }
    }

    /**
     * Plays exactly [stream], from the provider list: none of its row's other streams, no
     * regional backups, so if it fails it fails. Favourites, recents and the channel Ferry
     * reopens on are left as they were; channel up/down carries on in the list you came from.
     */
    fun startExact(stream: ChannelEntity) {
        supersede()
        playJob = scope.launch { playExact(stream) }
    }

    private suspend fun playExact(stream: ChannelEntity) {
        Logs.i(TAG, "Tune ${stream.name} (provider list, this stream only)")
        streams = listOf(stream)
        recovery.tuned(1, 0)
        val (now, next) = programmesFor(stream)
        playCurrentStream(stream, now, next, notice = null)
    }

    /**
     * A channel's streams, best first. Works for a primary or any of its duplicates. A regional
     * channel the Sky layout placed (ITV 1 Granada on 103) also falls back to the playlist's
     * national and other-region copies of it.
     */
    suspend fun streamsFor(channel: ChannelEntity): List<ChannelEntity> {
        val primaryId = channel.primaryId ?: channel.id
        val own = db.channels().streamsOf(primaryId).ifEmpty { listOf(channel) }
        val primary = own.firstOrNull { it.primaryId == null } ?: channel
        val backups = if (primary.skyNumber == null || SkyMatcher.regionalFamily(primary.name) == null) emptyList()
        else withContext(Dispatchers.Default) { SkyMatcher.regionalBackups(primary, db.channels().regionalCandidates(), own.map { it.id }.toSet()) }
        if (own.size + backups.size == 1) return own
        return StreamChoice.order(own, backups, settings.pinnedStreams()[primaryId], settings.streamFailures(), System.currentTimeMillis())
    }

    /** The stream pinned on [row], if any: it plays first until unpinned. */
    suspend fun pinnedStream(row: ChannelEntity): String? = settings.pinnedStreams()[row.primaryId ?: row.id]

    /** Plays [stream] on [row] and keeps it as that row's first choice (long-press menu, HA). */
    fun pickStream(stream: ChannelEntity, row: ChannelEntity, scope: ZapScope? = null) {
        supersede()
        playJob = this.scope.launch {
            settings.setPinnedStream(row.primaryId ?: row.id, stream.id)
            play(stream, scope ?: zapScope.takeIf { _state.value.channel != null }, row)
        }
    }

    /** Lets Ferry choose [row]'s stream again (best first); retunes if [row] is on. */
    fun unpinStream(row: ChannelEntity) {
        val rowId = row.primaryId ?: row.id
        supersede()
        playJob = this.scope.launch {
            settings.setPinnedStream(rowId, null)
            if (_state.value.channel?.id == rowId) play(row, zapScope)
        }
    }

    /** The playing channel's streams in play order, for Home Assistant's stream select. */
    private val _currentStreams = MutableStateFlow<List<ChannelEntity>>(emptyList())
    val currentStreams: StateFlow<List<ChannelEntity>> = _currentStreams

    /** The channel that channel up/down has reached but not tuned yet, for the info card. */
    private val _zapping = MutableStateFlow<ChannelEntity?>(null)
    val zapping: StateFlow<ChannelEntity?> = _zapping.asStateFlow()
    private var zapRun: ZapRun? = null
    private var zapPresses = 0
    private var zapJob: Job? = null

    /**
     * Channel up/down through the list playback started from. Each press shows its channel at once;
     * only the one they stop on is tuned, so flicking past five channels doesn't open five streams
     * on an account that may only allow one. Its streams and listings are looked up meanwhile.
     */
    fun zap(delta: Int) {
        scope.launch {
            // A skip still gathering its presses would bring this channel's recording back over the new one.
            skipJob?.cancel()
            _skippingTo.value = null
            zapPresses += delta
            zapJob?.cancel()
            zapJob = scope.launch {
                val run = zapRun ?: ZapRun(scopeIds(zapScope), _state.value.channel?.id).also { zapRun = it }
                val id = run.move(zapPresses)
                zapPresses = 0
                val channel = id?.let { db.channels().get(it) } ?: return@launch
                _zapping.value = channel
                val ready = async { prepare(channel) }
                delay(ZAP_SETTLE_MS)
                val found = ready.await()
                playJob?.cancel()
                pausedLive = null
                carriedOn = false
                zapJob = null // the pressing is over; see [landed]
                playJob = scope.launch { play(channel, zapScope, ready = found) }
            }
        }
    }

    /**
     * A channel (or another go at the same one) has reached the player. That ends the run, unless
     * channel up or down has been pressed again since: that press is still on its way.
     */
    private fun landed() { if (zapJob?.isActive != true) endZap() }

    /** The run of presses is over: tuned, or something else was chosen. */
    private fun endZap() {
        zapJob?.cancel()
        zapRun = null
        zapPresses = 0
        _zapping.value = null
    }

    /**
     * Resolves [target] and tunes it as the in-flight start, like [start]: a later zap, stop or
     * tune cancels it instead of racing it (a deep link landing just after Ferry's onStop stop).
     */
    suspend fun play(target: PlayTarget): Boolean {
        val channel = resolve(target) ?: return false
        withContext(Dispatchers.Main.immediate) {
            supersede()
            playJob = scope.launch { if ((target as? PlayTarget.Id)?.exact == true) playExact(channel) else play(channel) }
        }
        return true
    }

    /**
     * [scope] defaults to favourites (if starred) or the channel's group, e.g. for HA/deep links.
     * [channel] may be a duplicate stream: the row it belongs to plays, starting from that stream.
     */
    suspend fun play(channel: ChannelEntity, scope: ZapScope? = null, row: ChannelEntity? = null, notice: String? = null, ready: Ready? = null) {
        tunedAt = android.os.SystemClock.elapsedRealtime()
        val primary = row ?: channel.primaryId?.let { db.channels().get(it) } ?: channel
        follow(scope ?: when {
            primary.favourite -> ZapScope.Favourites
            primary.skyNumber != null -> ZapScope.Sky(null)
            primary.groupTitle != null -> ZapScope.Group(primary.groupTitle)
            else -> ZapScope.All
        })
        val found = ready ?: prepare(primary)
        val list = found.streams
        Logs.i(TAG, "Tune ${primary.name} (${list.size} stream${if (list.size == 1) "" else "s"})")
        streams = list
        _currentStreams.value = list
        // Tuning the row starts at the top (a pinned stream, else the best); a stream asked for by
        // id (menu, deep link) starts there.
        val start = if (channel.id == primary.id) 0 else list.indexOfFirst { it.id == channel.id }.coerceAtLeast(0)
        recovery.tuned(list.size, start)
        usage = null; askUsage = true
        // On its own, and first: a stream refused at once has the next one started in this job's place, and
        // whatever this job still had to do is never done.
        this.scope.launch { settings.setLastChannelId(primary.id) }
        // "Recently watched" is for channels watched, not every one passed on the way.
        watchedJob?.cancel()
        watchedJob = this.scope.launch {
            delay(WATCHED_MS)
            if (_state.value.channel?.id == primary.id && streamStarted) settings.pushRecent(primary.id)
        }
        playCurrentStream(primary, found.now, found.next, notice)
    }

    /** What's needed to tune a channel: its streams, best first, and what's on (so the card never flashes "No guide data"). */
    class Ready(val streams: List<ChannelEntity>, val now: ProgrammeEntity?, val next: ProgrammeEntity?)

    private suspend fun prepare(primary: ChannelEntity): Ready = coroutineScope {
        val listings = async { programmesFor(primary) }
        val streams = streamsFor(primary)
        val (now, next) = listings.await()
        Ready(streams, now, next)
    }

    private suspend fun playCurrentStream(
        channel: ChannelEntity,
        now: ProgrammeEntity?,
        next: ProgrammeEntity?,
        notice: String?,
        /** Another go at a channel that failed: one paused in the meantime stays paused. */
        again: Boolean = false,
    ) {
        val stream = streams.getOrNull(streamIndex) ?: channel
        fun state(s: PlaybackState, error: String? = null) =
            NowPlaying(channel, now, next, s, error, stream = stream, streamCount = streams.size, notice = notice)
        watchdog?.cancel()
        stallJob?.cancel()
        stableJob?.cancel()
        streamStarted = false
        // BBC iPlayer channels store candidate service ids; fetch a current stream URL each play.
        val uri = if (BbcIplayer.isBbc(stream.streamUrl)) {
            _state.value = state(PlaybackState.BUFFERING)
            landed()
            when (val r = withContext(Dispatchers.IO) { bbc.resolve(stream.streamUrl) }) {
                is BbcIplayer.Resolved.Ok -> r.url
                is BbcIplayer.Resolved.Failed -> {
                    withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems() }
                    _state.value = state(PlaybackState.ERROR, r.reason)
                    return
                }
            }
        } else stream.streamUrl
        // Set the new channel *before* starting the player, then let the player's own events
        // drive the state. Setting BUFFERING afterwards could overwrite a PLAYING event that
        // already arrived, leaving the status stuck on "buffering" (seen with BBC iPlayer).
        _state.value = state(PlaybackState.BUFFERING)
        landed() // the card goes on showing the same channel, now from the state
        withContext(Dispatchers.Main) {
            player.setMediaItem(
                MediaItem.Builder()
                    .setUri(uri)
                    .setMediaId(stream.id)
                    .build()
            )
            player.prepare()
            if (!again) player.playWhenReady = true
            sync()
        }
        watchStart()
    }

    // Both on the main thread: ExoPlayer may only be touched there (reading its state from a
    // background thread crashed Ferry when a stream hung). A paused stream isn't expected to play,
    // so it isn't given up on; [resume] starts the wait again.

    /** Some dead streams never error, they just buffer forever. Gives up on them too, if there is another to try. */
    private fun watchStart() {
        watchdog?.cancel()
        if (streams.size <= 1) return
        val id = _state.value.stream?.id
        watchdog = scope.launch(Dispatchers.Main) {
            delay(STALL_TIMEOUT_MS)
            if (!streamStarted && player.playWhenReady && _state.value.stream?.id == id) reconnect("didn't start")
        }
    }

    private fun watchStall() {
        stallJob?.cancel()
        val id = _state.value.stream?.id
        stallJob = scope.launch(Dispatchers.Main) {
            delay(MID_STALL_TIMEOUT_MS)
            if (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady && _state.value.stream?.id == id) reconnect("stalled")
        }
    }

    /** Remembers a stream's failure, so it moves down its channel's list for a while. */
    private suspend fun noteFailure(streamId: String) {
        val now = System.currentTimeMillis()
        val times = StreamChoice.recordFailure(settings.streamFailures()[streamId].orEmpty(), now)
        settings.setStreamFailures(streamId, times, keepAfter = now - StreamChoice.FAILURE_WINDOW_MS)
    }

    /** The provider's count for this channel's account, and whether to ask for it (again) at the next refusal. */
    private var usage: XtreamClient.Usage? = null
    private var askUsage = true
    private var usageSource: Long? = null

    private fun inUse() = "TV account is in use" + (usage?.let { " ($it)" } ?: "")

    /**
     * The live stream failed, dropped or stalled (before or during playback). [Recovery] decides:
     * restart the same stream, switch to the channel's next untried stream, retry a round from the
     * best one after a pause, or give up.
     */
    private fun reconnect(reason: String, error: PlaybackException? = null) {
        val current = _state.value
        val channel = current.channel ?: return
        val from = streamIndex
        val failed = streams.getOrNull(from)
        watchdog?.cancel() // it has its answer
        val code = error?.let(::httpCode)
        if (code in ACCOUNT_LIMIT && failed != null && (askUsage || failed.sourceId != usageSource)) {
            // It may mean the account is full, or only that this stream isn't to be had: the provider's own count says which.
            playJob?.cancel()
            playJob = scope.launch {
                _state.update { it.copy(state = PlaybackState.BUFFERING) }
                usage = accountUsage(failed.streamUrl)
                usageSource = failed.sourceId
                askUsage = accountFull(code, usage) && usage != null
                Logs.w(TAG, "HTTP $code; connections in use: ${usage ?: "the provider doesn't say"}")
                decide(reason, error, code)
            }
        } else decide(reason, error, code)
    }

    private fun decide(reason: String, error: PlaybackException?, code: Int?) {
        val current = _state.value
        val channel = current.channel ?: return
        val from = streamIndex
        val failed = streams.getOrNull(from)
        // The account being in use says nothing about the stream.
        val busy = accountFull(code, usage)
        val action = if (busy) recovery.onBusy(streams.indices.filterTo(mutableSetOf()) { streams[it].sourceId == failed?.sourceId })
            else recovery.onFailure(hadStarted = streamStarted)
        if (!busy && failed != null && streams.size > 1) scope.launch { noteFailure(failed.id) }
        Logs.w(TAG, "Stream ${from + 1}/${streams.size} of ${channel.name} $reason (started=$streamStarted): $action")
        if (action is Recovery.Action.Switch) _events.tryEmit(PlayerEvent.Failover(reason, from + 1, action.index + 1, streams.size, channel.name))
        when (action) {
            Recovery.Action.RestartSame -> {
                playJob?.cancel()
                playJob = scope.launch {
                    playCurrentStream(channel, current.now, current.next, notice = "Stream $reason — restarting it", again = true)
                }
            }
            is Recovery.Action.Switch -> {
                playJob?.cancel()
                playJob = scope.launch {
                    val label = StreamQuality.parse(streams[action.index].name).label
                    val notice = "Stream ${from + 1} $reason — switching to stream ${action.index + 1} of ${streams.size}" +
                        (label?.let { " ($it)" } ?: "")
                    playCurrentStream(channel, current.now, current.next, notice, again = true)
                }
            }
            Recovery.Action.Wait -> {
                playJob?.cancel()
                playJob = scope.launch {
                    fun notice() = "Your ${inUse()} — trying again…"
                    _state.update { it.copy(state = PlaybackState.BUFFERING, notice = notice()) }
                    delay(BUSY_WAIT_MS)
                    playCurrentStream(channel, current.now, current.next, notice(), again = true)
                }
            }
            Recovery.Action.RetryRound -> {
                playJob?.cancel()
                playJob = scope.launch {
                    val what = if (streams.size > 1) "All ${streams.size} streams $reason" else "Stream $reason"
                    _state.update { it.copy(state = PlaybackState.BUFFERING, notice = "$what — reconnecting…") }
                    delay(1_500)
                    playCurrentStream(channel, current.now, current.next, notice = "Reconnected after the stream $reason", again = true)
                }
            }
            Recovery.Action.GiveUp -> {
                val msg = when {
                    busy -> "your ${inUse()}, probably on another TV"
                    error != null -> describe(error, false)
                    else -> "the provider keeps dropping the stream — another device may be using the account"
                }
                _state.update { it.copy(state = PlaybackState.ERROR, error = msg) }
            }
        }
    }

    /** Catch-up is possible for programmes that have ended (or started) within the archive window. */
    fun canCatchUp(channel: ChannelEntity, programme: ProgrammeEntity, now: Long = System.currentTimeMillis()): Boolean =
        channel.archiveDays > 0 &&
            programme.start < now &&
            programme.start > now - channel.archiveDays * 86_400_000L &&
            XtreamClient.timeshiftUrl(channel.streamUrl, programme.start, programme.stop, null) != null

    /**
     * Plays [programme] from the provider's archive (Xtream timeshift), starting [offsetMs] into it.
     * Timeshift URLs start on whole minutes, so the offset is rounded down to a minute.
     * [carryOn]: this is live TV carrying on after a pause, so if it can't, live TV comes back.
     */
    fun startCatchUp(
        channel: ChannelEntity, programme: ProgrammeEntity, scope: ZapScope? = null, offsetMs: Long = 0,
        notice: String? = null, carryOn: Boolean = false,
    ) {
        supersede()
        watchdog?.cancel()
        watchedJob?.cancel()
        carriedOn = carryOn
        playJob = this.scope.launch {
            // A merged row's archive may live on one of its other streams.
            val stream = if (channel.streamCount > 1) streamsFor(channel).firstOrNull { it.catchupDays > 0 } ?: channel else channel
            streams = listOf(stream)
            recovery.tuned(1, 0)
            if (scope != null) follow(scope)
            val length = programme.stop - programme.start
            val base = (offsetMs.coerceIn(0, (length - 60_000).coerceAtLeast(0)) / 60_000) * 60_000
            val tz = db.sources().get(stream.sourceId)?.serverTimezone
            val url = XtreamClient.timeshiftUrl(stream.streamUrl, programme.start + base, programme.stop, tz)
            if (url == null) {
                _state.update { NowPlaying(channel, programme, null, PlaybackState.ERROR, "Catch-up not available", true) }
                return@launch
            }
            catchupSince = android.os.SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) {
                // Together: until the new recording is set, the player's position is still the old one's.
                catchupBase = base
                _state.update { NowPlaying(channel, programme, null, PlaybackState.BUFFERING, catchup = true, notice = notice) }
                player.setMediaItem(MediaItem.Builder().setUri(url).setMediaId("${channel.id}@${programme.start}+$base").build())
                player.prepare()
                player.playWhenReady = true
                sync()
            }
        }
    }

    /** Where the current catch-up recording started, relative to the programme start. */
    @Volatile private var catchupBase = 0L

    private var catchupSince = 0L
    private fun catchupPlayed() = android.os.SystemClock.elapsedRealtime() - catchupSince
    /** The recording on is live TV carrying on after a pause. */
    private var carriedOn = false

    /** A recording stopped: carry on where it broke off, play what came next, or go back to live. */
    private fun recordingEnded() {
        val s = _state.value
        val channel = s.channel ?: return
        val programme = s.now ?: return
        val now = System.currentTimeMillis()
        val position = catchupBase + player.currentPosition.coerceAtLeast(0)
        val lost = carriedOn && catchupPlayed() < CATCHUP_WORKING_MS
        val then = if (lost) AfterRecording.LIVE
            else afterRecording(position, programme.stop - programme.start, catchupPlayed(), stillOn = programme.stop > now)
        Logs.i(TAG, "Recording of ${programme.title} stopped at ${position / 60_000} min: $then")
        when (then) {
            AfterRecording.RESUME -> startCatchUp(channel, programme, offsetMs = position)
            AfterRecording.LIVE -> goLive(if (lost) "Couldn't go back to where you paused, so this is live" else "Back to live")
            AfterRecording.NEXT -> playNext(channel, programme)
        }
    }

    /** What was on after [programme], from the archive, or live TV when that is still to come. */
    private fun playNext(channel: ChannelEntity, programme: ProgrammeEntity) {
        playJob?.cancel()
        playJob = scope.launch {
            val next = runCatching { db.programmes().window(listOf(channel.epgKey), programme.stop - 60_000, programme.stop + 6 * 3_600_000L) }
                .getOrDefault(emptyList()).sortedBy { it.start }.firstOrNull { it.start >= programme.stop - 60_000 }
            if (next != null && canCatchUp(channel, next)) startCatchUp(channel, next, notice = "Next: ${next.title}")
            else goLive("Back to live")
        }
    }

    /** Playback position within the programme when watching catch-up (ms from its start), else null. */
    suspend fun catchupPosition(): Long? {
        val s = _state.value
        if (!s.catchup || s.now == null) return null
        val pos = withContext(Dispatchers.Main) { player.currentPosition }
        return (catchupBase + pos).coerceIn(0, s.now.stop - s.now.start)
    }

    /** Can the programme on now be restarted / rewound (channel has an archive)? */
    fun canRewindLive(): Boolean {
        val s = _state.value
        val ch = s.channel ?: return false
        val now = s.now ?: return false
        return !s.catchup && canCatchUp(ch, now)
    }

    /**
     * Skips [deltaMs] (negative = back). In catch-up this seeks within the recording (or re-requests
     * it from the new point if the server doesn't allow seeking); on live TV going back switches to
     * catch-up of the current programme, if the channel has an archive.
     */
    fun seekBy(deltaMs: Long) {
        val s = _state.value
        val ch = s.channel ?: return
        val programme = s.now ?: return
        if (!s.catchup && (deltaMs > 0 || !canCatchUp(ch, programme))) return
        skipJob?.cancel()
        skipJob = scope.launch(Dispatchers.Main.immediate) {
            val aired = System.currentTimeMillis() - programme.start
            val here = if (s.catchup) catchupBase + player.currentPosition.coerceAtLeast(0)
                else (pausedLive?.at ?: System.currentTimeMillis()) - programme.start
            // Presses add up: from where the last one was heading, not from the picture it hasn't left yet.
            val to = ((_skippingTo.value ?: here) + deltaMs).coerceAtLeast(0)
            val within = s.catchup && player.isCurrentMediaItemSeekable && player.duration > 0 && to >= catchupBase
            val length = programme.stop - programme.start
            _skippingTo.value = minOf(to, length)
            // Asking for the recording again takes a second or two, so once, when the pressing stops.
            if (!within) delay(SKIP_GATHER_MS)
            when (val skip = skipTo(here, to, length, aired, wholeMinutes = !within)) {
                is Skip.To -> if (within) { player.seekTo(skip.position - catchupBase); _skippingTo.value = null }
                    else startCatchUp(ch, programme, offsetMs = skip.position)
                Skip.Next -> { supersede(); playNext(ch, programme) }
                Skip.Live -> goLive("Back to live")
            }
        }
    }

    private var skipJob: Job? = null
    private val _skippingTo = MutableStateFlow<Long?>(null)
    /** How far into the programme a skip on its way is going. */
    val skippingTo: StateFlow<Long?> = _skippingTo.asStateFlow()

    /** Restart what's on: catch-up from the programme start. */
    fun restartProgramme() {
        val s = _state.value
        val ch = s.channel ?: return
        val programme = s.now ?: return
        if (s.catchup) seekBy(-24 * 3_600_000L) // to the start
        else if (canCatchUp(ch, programme)) startCatchUp(ch, programme, offsetMs = 0)
    }

    /** Back to the live channel from catch-up. */
    fun goLive(notice: String? = null) {
        val ch = _state.value.channel ?: return
        supersede()
        playJob = scope.launch { play(ch, zapScope, notice = notice) }
    }

    /**
     * The channel for a number typed on the remote. In the Sky layout that's Sky's number, or one in the list
     * being watched: the thousands of others have numbers too, which nobody sees, so a mistyped one would
     * always find something.
     */
    suspend fun typed(number: Int): ChannelEntity? {
        val all = db.channels().byShownNumber(number)
        val first = all.firstOrNull() ?: return null
        if (first.skyNumber != null || !settings.skyLayout() || db.channels().skyIds(null).isEmpty()) return first
        val ids = scopeIds(zapScope).toHashSet()
        return all.firstOrNull { it.id in ids }
    }

    /** The channel [offset] places away in the current zap list (for browsing without tuning). */
    suspend fun channelAt(offset: Int): ChannelEntity? {
        val current = _state.value.channel ?: return null
        if (offset == 0) return current
        val dao = db.channels()
        val ids = scopeIds(zapScope)
        if (ids.isEmpty()) return null
        val index = ids.indexOf(current.id).coerceAtLeast(0)
        return dao.get(ids[Math.floorMod(index + offset, ids.size)])
    }

    private suspend fun scopeIds(z: ZapScope): List<String> {
        val dao = db.channels()
        return when (z) {
            ZapScope.Favourites -> dao.favourites().map { it.id }
            is ZapScope.Group -> dao.inGroup(z.name).map { it.id }
            ZapScope.All -> dao.visibleIds()
            is ZapScope.Sky -> dao.skyIds(z.section)
            ZapScope.Recent -> settings.recents()
            is ZapScope.Ids -> z.ids
        }
    }

    /** Flips back to the channel watched before this one. */
    fun previousChannel() {
        supersede()
        playJob = scope.launch {
            val current = _state.value.channel?.id
            val id = settings.recents().firstOrNull { it != current } ?: return@launch
            // Flipping between two counts for both, however short the visit.
            if (current != null) settings.pushRecent(current)
            db.channels().get(id)?.let { play(it, zapScope) }
        }
    }

    /** A channel's programmes around now, for the info card's previous/next browsing. */
    suspend fun programmesAround(channel: ChannelEntity): List<ProgrammeEntity> {
        val now = System.currentTimeMillis()
        val back = if (channel.archiveDays > 0) 24 * 3_600_000L else 6 * 3_600_000L
        return runCatching { db.programmes().window(listOf(channel.epgKey), now - back, now + 24 * 3_600_000L) }
            .getOrDefault(emptyList()).sortedBy { it.start }
    }

    /** Current zap scope, so the UI can tune a browsed channel within the same list. */
    val currentScope: ZapScope get() = zapScope

    /**
     * Everything on the main thread in one go, with any tune still in flight cancelled first:
     * otherwise a stop racing a start could reset the state while the player went on to play
     * (seen as "playing" with no channel in Home Assistant).
     */
    suspend fun stop() = withContext(Dispatchers.Main.immediate) {
        supersede()
        watchedJob?.cancel()
        watchdog?.cancel()
        stallJob?.cancel()
        stableJob?.cancel()
        streams = emptyList()
        _currentStreams.value = emptyList()
        player.stop(); player.clearMediaItems()
        _state.value = NowPlaying()
    }

    /** Live TV on hold: what was on, and when. */
    private class PausedLive(val channel: ChannelEntity, val programme: ProgrammeEntity?, val at: Long)
    private var pausedLive: PausedLive? = null

    suspend fun togglePause() = withContext(Dispatchers.Main.immediate) {
        if (player.playWhenReady && _state.value.state != PlaybackState.ERROR) pause() else resume()
    }

    suspend fun pause() = withContext(Dispatchers.Main.immediate) {
        val s = _state.value
        val channel = s.channel ?: return@withContext
        if (!player.playWhenReady) return@withContext
        player.pause()
        if (!s.catchup) pausedLive = PausedLive(channel, s.now, System.currentTimeMillis())
    }

    /**
     * Carries on after a pause. A short one plays on from what the player had stored. After that the
     * provider has hung up, so a channel with catch-up goes on from its archive, from the minute it
     * was paused at, and the rest from as far as the stored part goes.
     */
    suspend fun resume() = withContext(Dispatchers.Main.immediate) {
        val s = _state.value
        val channel = s.channel ?: return@withContext
        if (s.state == PlaybackState.ERROR) { goLive(); return@withContext }
        val held = pausedLive
        pausedLive = null
        val programme = held?.programme
        if (held != null && programme != null && !s.catchup && held.channel.id == channel.id &&
            carryOnFromArchive(System.currentTimeMillis() - held.at, player.isLoading) && canCatchUp(channel, programme)
        ) {
            startCatchUp(channel, programme, offsetMs = held.at - programme.start, notice = "Carrying on from where you paused", carryOn = true)
        } else {
            player.play()
            if (!s.catchup && player.playbackState == Player.STATE_BUFFERING) { if (streamStarted) watchStall() else watchStart() }
        }
    }

    private suspend fun programmesFor(channel: ChannelEntity): Pair<ProgrammeEntity?, ProgrammeEntity?> {
        val now = System.currentTimeMillis()
        val upcoming = runCatching { db.programmes().upcoming(channel.epgKey, now, 2) }.getOrDefault(emptyList())
        val current = upcoming.firstOrNull()?.takeIf { it.start <= now }
        val next = if (current != null) upcoming.getOrNull(1) else upcoming.firstOrNull()
        return current to next
    }

    companion object {
        private const val TAG = "FerryPlayer"
        /** Video to have in hand before showing a new channel. */
        private const val START_BUFFER_MS = 800
        /** Channel up/down tunes once the presses stop for this long. */
        private const val ZAP_SETTLE_MS = 250L
        /** On for this long, a channel has been watched. */
        private const val WATCHED_MS = 20_000L
        private const val CATCHUP_WORKING_MS = 60_000L
        /** Skips pressed this close together are one skip. */
        private const val SKIP_GATHER_MS = 400L
        private const val STALL_TIMEOUT_MS = 12_000L
        /** A provider takes a few seconds to notice that the last channel has been let go. */
        private const val BUSY_WAIT_MS = 2_500L
        /** What providers answer when an account is full, and one of them for a channel it won't serve. */
        private val ACCOUNT_LIMIT = setOf(407, 429, 458)

        /** Whether a stream was turned down (with [code]) because the account has all the streams it may have. */
        internal fun accountFull(code: Int?, usage: XtreamClient.Usage?): Boolean = when {
            code !in ACCOUNT_LIMIT -> false
            usage == null || usage.allowed <= 0 -> code != 407
            else -> usage.inUse >= usage.allowed
        }

        /** Buffering this long after the stream was playing counts as a failure. */
        private const val MID_STALL_TIMEOUT_MS = 15_000L
        /** Playing this long counts as steady: the next failure gets a fresh round of backups. */
        private const val STABLE_MS = 30_000L
        private const val BACKSTOP_TICK_MS = 5_000L
        /** Nothing moving this long (in any state) and the backstop retunes. */
        private const val BACKSTOP_STUCK_MS = 60_000L

        /** Plain-language reason for a playback failure; falls back to ExoPlayer's code name. */
        fun describe(error: PlaybackException, catchup: Boolean): String {
            return when (val code = httpCode(error)) {
                null -> error.errorCodeName
                401, 403 -> "provider refused the stream (HTTP $code) — check the account is active"
                404 -> if (catchup) "provider has no recording of this programme (HTTP 404)" else "stream not found (HTTP 404)"
                407 -> "provider turned the stream down (HTTP 407)"
                429, 458 -> "your TV account is in use, probably on another TV (HTTP $code)"
                in 500..599 -> "provider server error (HTTP $code)"
                else -> "HTTP $code from provider"
            }
        }

        /** What the provider answered, if that's what went wrong. Android reports a 407 without its code. */
        internal fun httpCode(error: Throwable): Int? = generateSequence(error) { it.cause }.firstNotNullOfOrNull { cause ->
            (cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
                ?: (cause as? java.net.ProtocolException)?.message?.let { Regex("""\((\d{3})\)""").find(it) }?.groupValues?.get(1)?.toInt()
        }
    }

    private suspend fun refreshProgrammes() {
        if (_state.value.catchup) return // [now] is the archived programme being watched
        val channel = _state.value.channel ?: return
        val (current, next) = programmesFor(channel)
        _state.update { if (it.channel?.id == channel.id) it.copy(now = current, next = next) else it }
    }
}

/**
 * A stream the provider turns down as it is asked for (gone, not allowed, account in use) isn't asked
 * for another three times first: that took four seconds, for the same answer. Once it's playing, the
 * usual goes at picking it up again are worth having, and nobody sees them.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class StartPolicy(private val started: () -> Boolean) : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (!started() && PlayerController.httpCode(loadErrorInfo.exception) in 400..499) androidx.media3.common.C.TIME_UNSET
        else super.getRetryDelayMsFor(loadErrorInfo)
}
