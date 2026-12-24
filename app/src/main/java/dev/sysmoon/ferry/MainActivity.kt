package dev.sysmoon.ferry

import android.content.Intent
import android.view.WindowManager
import android.widget.Toast
import dev.sysmoon.ferry.player.PlaybackState
import androidx.compose.runtime.remember
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.lifecycleScope
import dev.sysmoon.ferry.ui.ALL
import dev.sysmoon.ferry.ui.Section
import dev.sysmoon.ferry.ui.FerryTheme
import dev.sysmoon.ferry.ui.GuideReturn
import dev.sysmoon.ferry.ui.GuideScreen
import dev.sysmoon.ferry.ui.VideoLayer
import dev.sysmoon.ferry.ui.FootballScreen
import dev.sysmoon.ferry.ui.FootballState
import dev.sysmoon.ferry.ui.ReminderPopup
import dev.sysmoon.ferry.ui.SearchScreen
import dev.sysmoon.ferry.ui.SearchState
import dev.sysmoon.ferry.ui.SleepWarning
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import dev.sysmoon.ferry.ui.PlayerScreen
import dev.sysmoon.ferry.ui.SettingsScreen
import dev.sysmoon.ferry.data.displayName
import dev.sysmoon.ferry.player.PlayTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key

enum class Screen { GUIDE, PLAYER, SETTINGS, SEARCH, FOOTBALL }

/**
 * What's on screen, bottom to top. The guide is always at the bottom (it stays composed under
 * everything); Search, Settings and Sports sit on it; the player sits on the guide, Search or
 * Sports (so Back from a match stream returns to the match's stream list). Back pops one level.
 */
private class NavStack {
    var stack by mutableStateOf(listOf(Screen.GUIDE))
        private set
    val top: Screen get() = stack.last()
    /** [screen] is somewhere in the stack (composed, maybe under the player). */
    operator fun contains(screen: Screen) = screen in stack
    /** Opens [screen] over the guide alone. */
    fun open(screen: Screen) { stack = listOf(Screen.GUIDE, screen) }
    /** Puts the player on top of whatever is showing. */
    fun pushPlayer() { if (top != Screen.PLAYER) stack = stack + Screen.PLAYER }
    /** Back: the screen underneath. Returns the new top. */
    fun pop(): Screen { if (stack.size > 1) stack = stack.dropLast(1); return top }
    fun reset() { stack = listOf(Screen.GUIDE) }
}

@OptIn(ExperimentalComposeUiApi::class)
class MainActivity : ComponentActivity() {
    private val nav = NavStack()
    private val screen: Screen get() = nav.top
    // Kept here so the guide's list survives trips to the player and back, and saved so the next
    // launch opens where this one left off.
    private var guideGroup by mutableStateOf(ALL)
    // Main menu section shown on the guide screen.
    private var section by mutableStateOf(Section.GUIDE)
    // Bumped whenever the guide comes back into view, so it re-takes focus (on the playing
    // channel after the player, on the group list after search/settings).
    private var returnSignal by mutableIntStateOf(0)
    private var returnTo by mutableStateOf(GuideReturn.PLAYING)

    private val football = FootballState()
    private val search = SearchState()

    private fun openPlayer() { nav.pushPlayer() }

    // Launching straight into a stream (resume last channel, or a deep link with the app closed):
    // cover everything in black until the player is up, and put the video full screen at once
    // instead of growing it out of the mini player, so the guide and menus never flash up.
    private var covered by mutableStateOf(false)
    /** "Later"/"Hide" on the update prompt: don't show it again until the next launch. */
    private var updateHidden by mutableStateOf(false)
    private var snapVideo by mutableStateOf(false)
    /** When the remote was last touched; "Still watching?" after hours without. */
    private var lastKeyAt by mutableStateOf(System.currentTimeMillis())
    private var stillWatching by mutableStateOf(false)

    /**
     * Turning the TV off and on is as good as a key press: nobody's asleep in front of a TV that
     * was just switched on. Without this the clock kept running from the last key before standby,
     * so a resumed stream got "Still watching?" within a minute.
     */
    private fun resetIdle(why: String) {
        lastKeyAt = System.currentTimeMillis()
        if (stillWatching) Logs.i("Ferry", "Still watching? dismissed: $why")
        stillWatching = false
    }

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> { Logs.i("Ferry", "Screen off"); resetIdle("screen off") }
                Intent.ACTION_SCREEN_ON -> { Logs.i("Ferry", "Screen on"); resetIdle("screen on") }
            }
        }
    }

    private fun screenOn(): Boolean =
        (getSystemService(POWER_SERVICE) as android.os.PowerManager).isInteractive

    private fun openPlayerInstantly() {
        snapVideo = true
        nav.reset(); openPlayer()
        covered = false
        lifecycleScope.launch {
            kotlinx.coroutines.delay(300) // a few frames: the layer has snapped to full screen
            snapVideo = false
        }
    }

    /** Back from the player: whatever it was opened over. */
    private fun leavePlayer() {
        if (nav.pop() == Screen.GUIDE) guideReturned(rail = false)
    }

    private fun backToGuide(rail: Boolean) {
        nav.reset()
        guideReturned(rail)
    }

    private fun guideReturned(rail: Boolean) {
        returnTo = if (rail || graph.player.state.value.channel == null) GuideReturn.MENU else GuideReturn.PLAYING
        returnSignal++
    }

    /** False until the section and group from last time have been read. */
    private var placed = false
    private var guideWanted = false

    /** The TV guide itself, on its channels: what ferry://guide means, whichever section was open last. */
    private fun openGuide() {
        covered = false
        nav.reset()
        returnTo = GuideReturn.CHANNELS
        // Just launched: the place from last time is still being read, and would go over this one.
        if (!placed) { guideWanted = true; return }
        guideWanted = false
        section = Section.GUIDE
        guideGroup = ALL // every channel, whatever it was narrowed to last time
        returnSignal++
    }

    /** The Sports screen, on [fixtureId]'s streams when given (deep link, fixture reminder). */
    private fun openFootball(fixtureId: String?) {
        football.pendingFixtureId = fixtureId
        if (fixtureId != null) football.closeMatch()
        nav.open(Screen.FOOTBALL)
    }

    /** Search, empty and ready to type. Back from something played in it doesn't come through here, so that finds the results as they were. */
    private fun openSearch() {
        search.clear()
        nav.open(Screen.SEARCH)
    }

    private fun savePlace() {
        lifecycleScope.launch { graph.settings.setLastPlace(section.name, guideGroup) }
    }
    // Launched (or brought back from Home) without a deep link: offer the last channel.
    private var pendingResume = false
    /** Bringing back the last channel, or finding the one a link asks for. Dropped when a (newer) link turns up, which Android can deliver after [onStart]. */
    private var resuming: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FerryService.start(this)
        registerReceiver(screenReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        })
        // Made again after Android closed it in the background is the same as coming back to it.
        // The link it was first opened with is still there when it is made again: that one has been dealt with.
        val link = intent.takeIf { savedInstanceState == null && it.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 && DeepLinks.parse(it) != null }
        pendingResume = savedInstanceState?.getBoolean(RECONFIGURED) != true
        covered = pendingResume
        lifecycleScope.launch {
            val (sec, grp) = graph.settings.lastPlace()
            sec?.let { name -> Section.entries.firstOrNull { it.name == name }?.let { section = it } }
            grp?.let { guideGroup = it }
            placed = true
            if (guideWanted) openGuide()
            // First run (no playlists yet): open on the pairing card rather than an empty guide
            // that says to go to Settings.
            if (link == null && runCatching { graph.db.sources().all().isEmpty() }.getOrDefault(false)) {
                nav.open(Screen.SETTINGS)
            }
        }
        handle(link)
        setContent {
            FerryTheme {
                // Only which channel it is: everything else about what's playing would redraw this on each change.
                val playingId by remember { graph.player.state.map { it.channel?.id }.distinctUntilChanged() }.collectAsState(initial = graph.player.state.value.channel?.id)
                val moving by remember { graph.player.state.map { it.state == PlaybackState.PLAYING || it.state == PlaybackState.BUFFERING }.distinctUntilChanged() }
                    .collectAsState(initial = false)
                // Nobody touches the remote during a film: the TV mustn't take that for nobody being there.
                LaunchedEffect(moving) {
                    if (moving) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                // The web server and the rest wait for this: the first picture on screen comes first.
                LaunchedEffect(Unit) { withFrameNanos { }; withFrameNanos { }; FerryService.screenReady() }
                val sleepWarning by graph.sleep.warning.collectAsState()
                val due by graph.reminders.due.collectAsState()
                val update by graph.updater.state.collectAsState()
                val idleHours by graph.settings.idleStopHours.collectAsState(initial = 0)
                LaunchedEffect(Unit) { graph.sleep.slept.collect { backToGuide(rail = true) } }
                // "Still watching?" after [idleHours] of playback with the remote untouched.
                LaunchedEffect(idleHours, playingId) {
                    if (idleHours <= 0 || playingId == null) return@LaunchedEffect
                    while (true) {
                        kotlinx.coroutines.delay(60_000)
                        // Screen off (standby, or a TV that keeps the app running with the panel
                        // dark): don't count, and start afresh when it comes back on.
                        if (!screenOn()) { lastKeyAt = System.currentTimeMillis(); continue }
                        if (!stillWatching && graph.player.state.value.state == PlaybackState.PLAYING &&
                            System.currentTimeMillis() - lastKeyAt >= idleHours * 3_600_000L) stillWatching = true
                    }
                }
                Box(
                    Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { e ->
                        lastKeyAt = System.currentTimeMillis()
                        // Sleep timer's last minute: any key keeps watching.
                        if (sleepWarning) {
                            if (e.type == KeyEventType.KeyUp) graph.sleep.cancel()
                            return@onPreviewKeyEvent true
                        }
                        // A reminder over full-screen playback is a corner banner, not a dialog:
                        // OK switches to it, Back dismisses it, every other key is the player's.
                        val banner = due.takeIf { screen == Screen.PLAYER }
                        if (banner != null) {
                            val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
                            val back = e.key == Key.Back || e.key == Key.Escape
                            if (ok || back) {
                                if (e.type == KeyEventType.KeyUp) { if (ok) watchReminder(banner) else graph.reminders.dismiss() }
                                return@onPreviewKeyEvent true
                            }
                        }
                        // The remote's search key opens Search from any of the browsing screens.
                        if (e.key == Key.Search && screen != Screen.SEARCH && screen != Screen.PLAYER) {
                            if (e.type == KeyEventType.KeyUp) openSearch()
                            return@onPreviewKeyEvent true
                        }
                        false
                    }
                ) {
                    val guideActive = screen == Screen.GUIDE
                    // The guide stays composed underneath everything, so coming back to it (Back from
                    // the player, search or settings) reveals it as it was instead of rebuilding it.
                    // While another screen is up, focus can't wander into it.
                    Box(
                        Modifier.fillMaxSize()
                            .focusProperties { enter = { if (guideActive) FocusRequester.Default else FocusRequester.Cancel } }
                            .focusGroup()
                    ) {
                        // Back in the main menu isn't handled here, so it leaves the app (onStop
                        // stops any stream that's still playing in the mini player).
                        GuideScreen(
                            selected = guideGroup,
                            onSelect = { guideGroup = it; savePlace() },
                            section = section,
                            onSection = { section = it; savePlace() },
                            playingId = playingId,
                            active = guideActive,
                            playerShowing = screen == Screen.PLAYER,
                            returnSignal = returnSignal,
                            returnTo = returnTo,
                            onOpenPlayer = { openPlayer() },
                            onOpenSettings = { nav.open(Screen.SETTINGS) },
                            onOpenSearch = { openSearch() },
                            onOpenFootball = { nav.open(Screen.FOOTBALL) },
                        )
                    }
                    // Secondary screens slide up over the guide and fade away again.
                    val enter = fadeIn(tween(220)) + slideInVertically(tween(260)) { it / 24 }
                    val exit = fadeOut(tween(150))
                    // Kept composed under the player, so Back from something found returns to the results.
                    AnimatedVisibility(visible = Screen.SEARCH in nav, enter = enter, exit = exit) {
                        BackHandler(enabled = screen == Screen.SEARCH) { backToGuide(rail = true) }
                        SearchScreen(search, active = screen == Screen.SEARCH, onOpenPlayer = { openPlayer() })
                    }
                    AnimatedVisibility(visible = screen == Screen.SETTINGS, enter = enter, exit = exit) {
                        BackHandler { backToGuide(rail = true) }
                        SettingsScreen(onBack = { backToGuide(rail = true) })
                    }
                    // Kept composed under the player, so Back from a stream returns to the same list.
                    AnimatedVisibility(visible = Screen.FOOTBALL in nav, enter = enter, exit = exit) {
                        FootballScreen(
                            football,
                            active = screen == Screen.FOOTBALL,
                            onOpenPlayer = { openPlayer() },
                            onBack = { backToGuide(rail = true) },
                        )
                    }
                    // Full screen in the player; shrinks to the corner over the guide and search.
                    VideoLayer(
                        full = screen == Screen.PLAYER,
                        animate = !snapVideo,
                        show = screen == Screen.PLAYER ||
                            ((screen == Screen.GUIDE || screen == Screen.SEARCH || screen == Screen.FOOTBALL) && playingId != null),
                    )
                    if (screen == Screen.PLAYER) {
                        // Leaving the player keeps the stream going in the corner mini player.
                        BackHandler { leavePlayer() }
                        PlayerScreen(onBack = { leavePlayer() })
                    }
                    // Offered at launch when a newer release is out, but never over full-screen viewing.
                    val showUpdate = update is dev.sysmoon.ferry.update.UpdateState.Available ||
                        update is dev.sysmoon.ferry.update.UpdateState.Downloading ||
                        update is dev.sysmoon.ferry.update.UpdateState.Installing ||
                        (update as? dev.sysmoon.ferry.update.UpdateState.Failed)?.release != null
                    if (showUpdate && !updateHidden && screen != Screen.PLAYER && !covered && due == null) {
                        dev.sysmoon.ferry.ui.UpdatePrompt(
                            update,
                            onUpdate = { graph.updater.install() },
                            onLater = {
                                updateHidden = true
                                if (update is dev.sysmoon.ferry.update.UpdateState.Available) graph.updater.dismiss()
                            },
                        )
                    }
                    if (stillWatching) {
                        dev.sysmoon.ferry.ui.StillWatching(
                            hours = idleHours,
                            onKeep = { stillWatching = false; lastKeyAt = System.currentTimeMillis() },
                            onStop = {
                                stillWatching = false
                                Logs.i("Ferry", "Still watching? — no answer after $idleHours h, stopping playback")
                                graph.scope.launch { graph.player.stop() }
                                backToGuide(rail = true)
                            },
                        )
                    }
                    if (covered) Box(Modifier.fillMaxSize().background(Color.Black))
                    if (sleepWarning) SleepWarning(Modifier.align(Alignment.TopCenter).padding(top = 32.dp))
                    // A reminder has a question to answer, so it goes first. Sports shows the scores itself.
                    val goals by graph.goals.waiting.collectAsState()
                    val goal = goals.firstOrNull()
                    if (goal != null && screen == Screen.FOOTBALL) LaunchedEffect(goal) { graph.goals.shown(goal) }
                    if (goal != null && due == null && !covered && !stillWatching && screen != Screen.FOOTBALL) {
                        // The guide has the small picture at the top.
                        val full = screen == Screen.PLAYER
                        dev.sysmoon.ferry.ui.GoalNote(
                            goal, onDone = { graph.goals.shown(goal) },
                            modifier = Modifier.align(if (full) Alignment.TopEnd else Alignment.BottomEnd).padding(horizontal = 32.dp, vertical = 28.dp),
                        )
                    }
                    due?.let { r ->
                        if (screen == Screen.PLAYER) {
                            dev.sysmoon.ferry.ui.ReminderBanner(
                                r,
                                onExpired = { graph.reminders.dismiss() },
                                modifier = Modifier.align(Alignment.TopEnd).padding(top = 28.dp, end = 32.dp),
                            )
                        } else {
                            ReminderPopup(r, onWatch = { watchReminder(r) }, onDismiss = { graph.reminders.dismiss() })
                        }
                    }
                }
            }
        }
    }

    /** "Watch" on a reminder: the programme's channel, or the match's stream list. */
    private fun watchReminder(r: dev.sysmoon.ferry.data.Reminder) {
        graph.reminders.dismiss()
        if (r.fixtureId != null) openFootball(r.fixtureId)
        else {
            nav.reset(); openPlayer()
            lifecycleScope.launch {
                // The guide key as well: the id changes when the provider renames the channel.
                if (!graph.player.play(PlayTarget.Id(r.channelId, tvgId = r.epgKey))) backToGuide(rail = true)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        graph.uiVisible.value = true
        Logs.i("Ferry", "App shown")
        resetIdle("app shown")
        updateHidden = false
        graph.updater.resumePendingInstall()
        graph.updater.checkIfDue()
        if (!pendingResume) { covered = false; return }
        pendingResume = false
        covered = true
        resuming = lifecycleScope.launch {
            val last = graph.settings.lastChannelId()
            if (!graph.settings.resumeLastChannel() || last == null) {
                covered = false
                return@launch
            }
            // The channel that was on when Ferry crashed would only crash it again, at every opening.
            if (!withContext(Dispatchers.Default) { CrashGuard.shouldResume(last) }) {
                backToGuide(rail = true)
                covered = false
                val name = graph.db.channels().get(last)?.displayName ?: return@launch
                Toast.makeText(this@MainActivity, "Ferry closed while $name was on, so it hasn't been put back on", Toast.LENGTH_LONG).show()
                return@launch
            }
            openPlayerInstantly()
            if (!graph.player.play(PlayTarget.Last)) backToGuide(rail = true)
        }
    }

    override fun onStop() {
        super.onStop()
        graph.uiVisible.value = false
        Logs.i("Ferry", "App hidden")
        // Voice input for Search covers Ferry for a moment: that isn't leaving the app.
        if (graph.awaitingResult) return
        if (!isChangingConfigurations) pendingResume = true
        // Leaving the app (Home, another app launched) stops playback, like a normal TV app.
        // HA can still start it again via deep link / MQTT.
        // App scope, not lifecycleScope: Back out of the app destroys the activity straight after
        // onStop, which would cancel the stop half-way and leave the audio playing.
        if (!isChangingConfigurations) graph.scope.launch { graph.player.stop() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(RECONFIGURED, isChangingConfigurations)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        super.onDestroy()
    }

    private fun handle(intent: Intent?) {
        val action = DeepLinks.parse(intent)
        if (action != null) {
            // A deep link says what to show. When Ferry was in the background Android starts it first and
            // hands over the link second, by when it had begun bringing back the last channel instead.
            pendingResume = false
            resuming?.cancel()
            guideWanted = false
            Logs.i("Ferry", "Link: ${intent?.data ?: intent?.action}")
        }
        when (action) {
            is LaunchAction.Play -> {
                // Opening for this (launched by HA / a deep link): straight into the stream.
                if (screen != Screen.PLAYER && (covered || !graph.uiVisible.value)) openPlayerInstantly() else { nav.reset(); openPlayer(); covered = false }
                // Its own reminder has done its job.
                graph.reminders.due.value?.let { if (it.channelId == (action.target as? PlayTarget.Id)?.id) graph.reminders.dismiss() }
                // Two can arrive together: the next one cancels this if it is still finding its channel, so the last one wins.
                resuming = lifecycleScope.launch {
                    if (!graph.player.play(action.target)) openGuide()
                }
            }
            LaunchAction.Guide -> openGuide()
            is LaunchAction.Football -> {
                covered = false
                graph.reminders.due.value?.let { if (it.fixtureId != null && it.fixtureId == action.fixtureId) graph.reminders.dismiss() }
                openFootball(action.fixtureId)
            }
            null -> Unit
        }
    }

    private companion object { const val RECONFIGURED = "reconfigured" }
}
