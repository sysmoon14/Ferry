@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.sysmoon.ferry.ui

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.clickable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import dev.sysmoon.ferry.Logs
import dev.sysmoon.ferry.data.Competition
import dev.sysmoon.ferry.data.Fixture
import dev.sysmoon.ferry.data.FootballData
import dev.sysmoon.ferry.data.MatchState
import dev.sysmoon.ferry.data.StreamCandidate
import dev.sysmoon.ferry.data.Team
import dev.sysmoon.ferry.data.nextScoresIn
import dev.sysmoon.ferry.graph
import dev.sysmoon.ferry.player.ZapScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/** A tab on the Sports screen: My teams, Today, one per enabled competition, Clubs. */
sealed interface FootballTab {
    val label: String
    data object MyTeams : FootballTab { override val label = "My teams" }
    data object Today : FootballTab { override val label = "Today" }
    data class Comp(val c: Competition) : FootballTab { override val label get() = c.label }
    data object Clubs : FootballTab { override val label = "Clubs" }
}

/** Where the highlight goes when a page of the Sports screen comes up. Used once, then it's the viewer's. */
internal enum class Landing { TOP, MATCH, CLUB, FIRST_MATCH }

/** Kept by MainActivity so a trip to the player comes back to the same list. */
class FootballState {
    var tab by mutableStateOf<FootballTab>(FootballTab.Today)
    var club by mutableStateOf<Team?>(null)
    var fixture by mutableStateOf<Fixture?>(null)
        private set
    var candidates by mutableStateOf<List<StreamCandidate>?>(null)
    /** True while the finder is still looking (the list grows as passes finish). */
    var searching by mutableStateOf(false)
    /** Last stream played from the list, refocused on return. */
    var lastPlayed by mutableStateOf<String?>(null)
    /** A fixture to open as soon as fixtures load (deep link, reminder). */
    var pendingFixtureId by mutableStateOf<String?>(null)

    /** The match and the club opened last: Back goes back to their row. */
    internal var lastFixtureId: String? = null
    internal var lastClubId: String? = null
    internal var landing by mutableStateOf<Landing?>(Landing.TOP)

    /** Where each tab's list was scrolled to, for Back from a match. */
    private val lists = HashMap<String, LazyListState>()
    internal fun listState(page: String): LazyListState = lists.getOrPut(page) { LazyListState() }
    internal var grid = LazyGridState()
    /** And how far along the tabs were: with many leagues they don't all fit. */
    internal val row = LazyListState()

    internal fun open(f: Fixture) {
        fixture = f; lastFixtureId = f.id
        candidates = null; searching = f.state != MatchState.OFF; lastPlayed = null
    }

    /** The scores have moved on: the same match, as it stands now. */
    internal fun update(f: Fixture) { if (fixture?.id == f.id) fixture = f }

    fun closeMatch() {
        if (fixture != null) landing = Landing.MATCH
        fixture = null; candidates = null; searching = false; lastPlayed = null
    }

    internal fun openClub(t: Team) { club = t; lastClubId = t.id; landing = Landing.TOP }
    internal fun closeClub() { club = null; landing = Landing.CLUB }

    /** Sports has been left: next time it opens on its front page, not deep in a match that's over. */
    internal fun leave() {
        closeMatch()
        club = null; landing = Landing.TOP
        lists.clear(); grid = LazyGridState()
    }
}

/**
 * Football: fixtures for the Premier League and Champions League (and the user's clubs), then
 * every stream in the playlist that might show a match. Playing one makes those streams the
 * channel up/down list, so a dead stream is one press away from the next.
 *
 * What was saved last time shows at once; each competition is then brought up to date on its own,
 * and again every minute while one of its matches is on.
 */
@Composable
fun FootballScreen(state: FootballState, active: Boolean, onOpenPlayer: () -> Unit, onBack: () -> Unit) {
    val graph = LocalContext.current.graph
    val scope = rememberCoroutineScope()
    val teamIds by remember { graph.settings.myTeams }.collectAsState(initial = null)
    val myTeams = teamIds.orEmpty()
    val enabledNames by remember { graph.settings.competitions }.collectAsState(initial = null)
    val competitions = remember(enabledNames) { enabledNames?.let { Competition.enabled(it) }.orEmpty() }
    val playing = graph.player.state.collectAsState()
    val miniShowing by remember { derivedStateOf { playing.value.channel != null } }
    val reminderList by graph.reminders.reminders.collectAsState()
    val reminded = remember(reminderList) { reminderList.mapNotNullTo(HashSet()) { it.fixtureId } }

    var byCompetition by remember { mutableStateOf<Map<Competition, List<Fixture>>>(emptyMap()) }
    var readSaved by remember { mutableStateOf(false) }
    // Competitions that have been asked about since this opened, and those that couldn't be brought up to date.
    var answered by remember { mutableStateOf<Set<Competition>>(emptySet()) }
    var failed by remember { mutableStateOf<Set<Competition>>(emptySet()) }
    var again by remember { mutableIntStateOf(0) }
    val fixtures = remember(byCompetition) { byCompetition.values.flatten().distinctBy { it.id }.sortedBy { it.kickoff } }

    DisposableEffect(Unit) { onDispose { state.leave(); graph.matchFinder.release() } }
    LaunchedEffect(Unit) { graph.matchFinder.warm() }
    LaunchedEffect(competitions, active, again) {
        if (!active || competitions.isEmpty()) return@LaunchedEffect
        if (!readSaved) {
            val from = FootballData.today().minusDays(1)
            val saved = competitions.map { c -> async { c to graph.football.saved(c, from, DAYS) } }.awaitAll()
            byCompetition = saved.mapNotNull { (c, list) -> list?.let { c to it } }.toMap() + byCompetition
            readSaved = true
        }
        // Each at its own pace: one with a match on asks every minute, the rest now and then.
        for (c in competitions) launch {
            while (true) {
                graph.uiVisible.first { it }
                val answer = graph.football.refresh(c, FootballData.today().minusDays(1), DAYS, scoresMaxAge = 50_000L)
                if (answer.known) byCompetition = byCompetition + (c to answer.fixtures)
                failed = if (answer.error != null) failed + c else failed - c
                answered = answered + c
                answer.error?.let { Logs.w("Football", "Couldn't update ${c.label}: ${it.message}") }
                answer.fixtures.firstOrNull { it.id == state.fixture?.id }?.let(state::update)
                graph.reminderRules.follow(answer.fixtures)
                val wait = nextScoresIn(answer.fixtures, System.currentTimeMillis())
                delay(if (answer.error != null) minOf(wait, 2 * 60_000L) else wait)
            }
        }
    }
    var onStale by remember { mutableStateOf(false) }
    fun tryAgain() { answered = answered - failed; again++ }

    // Opens on My teams once the user has some.
    LaunchedEffect(teamIds == null) {
        if (myTeams.isNotEmpty() && state.tab == FootballTab.Today && state.fixture == null) state.tab = FootballTab.MyTeams
    }
    // A deep link or reminder named a match: open it as soon as it turns up.
    LaunchedEffect(fixtures, state.pendingFixtureId, answered) {
        val id = state.pendingFixtureId ?: return@LaunchedEffect
        val f = fixtures.firstOrNull { it.id == id }
        if (f != null) state.open(f)
        if (f != null || (competitions.isNotEmpty() && answered.containsAll(competitions))) state.pendingFixtureId = null
    }
    // The finder belongs to the open match: leaving the match stops it.
    LaunchedEffect(state.fixture?.id) {
        val f = state.fixture ?: return@LaunchedEffect
        if (!state.searching) return@LaunchedEffect
        val sameSlot = fixtures.count { it.competition == f.competition && it.state != MatchState.OFF && kotlin.math.abs(it.kickoff - f.kickoff) <= 30 * 60_000L }
        try {
            graph.matchFinder.find(f, sameSlot).collect { state.candidates = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w("Football", "The finder failed for ${f.title}", e)
        }
        if (state.candidates == null) state.candidates = emptyList()
        state.searching = false
    }

    BackHandler(enabled = active) {
        when {
            state.fixture != null -> state.closeMatch()
            state.club != null -> state.closeClub()
            else -> onBack()
        }
    }

    // The highlight is placed once when a page comes up. After that it's the viewer's: scores and
    // streams arriving never move it.
    val top = remember { FocusRequester() }
    LaunchedEffect(active) { if (active && state.fixture == null && state.landing == null) state.landing = Landing.TOP }
    LaunchedEffect(active, state.fixture == null, state.landing, teamIds == null) {
        if (!active || state.fixture != null || teamIds == null || state.landing != Landing.TOP) return@LaunchedEffect
        top.requestWhenReady()
        state.landing = null
    }

    // 12- or 24-hour, as the TV is set.
    val time = remember { java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT) }
    val day = remember { SimpleDateFormat("EEEE d MMMM", Locale.getDefault()) }

    val tab = state.tab
    val club = state.club
    val concerned = if (tab is FootballTab.Comp && club == null) listOf(tab.c) else competitions
    val stale = concerned.filter { it in failed }

    Column(
        Modifier.fillMaxSize().background(FerryColors.Deep).padding(horizontal = 56.dp, vertical = 40.dp)
            // Under the player this stays as it was, but the highlight can't wander into it.
            .focusProperties { enter = { if (active) FocusRequester.Default else FocusRequester.Cancel } }
            .focusGroup()
    ) {
        // Clear of the small player, which sits over this corner.
        val clear = Modifier.padding(end = if (miniShowing) MINI_CLEARANCE else 0.dp)
        Box(clear.height(40.dp), contentAlignment = Alignment.CenterStart) {
            val f = state.fixture
            ScreenTitle(
                when {
                    f != null -> "${f.home.name} v ${f.away.name}"
                    club != null -> club.name
                    else -> "Football"
                },
                FerryIcons.Football,
                // Up here, so nothing below moves when it comes or goes. It stays while it has the highlight.
                trailing = if (f != null || (stale.isEmpty() && !onStale)) null else ({
                    StaleScores(stale, trying = stale.none { it in answered }, onAgain = { tryAgain() }, onFocus = { onStale = it })
                }),
            )
        }
        Spacer(Modifier.height(18.dp))

        val fixture = state.fixture
        if (fixture != null) {
            Candidates(
                state, fixture, active, clear,
                hasReminder = fixture.id in reminded,
                mine = fixture.home.id in myTeams || fixture.away.id in myTeams,
                onPlay = { c, order ->
                    state.lastPlayed = c.channel.id
                    val ids = order.map { it.channel.id }
                    graph.footballPicks.started(fixture, ids.toSet())
                    graph.player.start(c.channel, ZapScope.Ids(fixture.title, ids))
                    onOpenPlayer()
                },
            )
            return@Column
        }
        if (club == null) Tabs(state, competitions, myTeams.isNotEmpty(), top, clear)
        else {
            Button(onClick = { scope.launch { graph.settings.toggleMyTeam(club.id) } }, colors = ferryButtonColors(), modifier = Modifier.focusRequester(top)) {
                androidx.tv.material3.Icon(if (club.id in myTeams) FerryIcons.Star else FerryIcons.StarOutline, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (club.id in myTeams) "Remove from My teams" else "Add to My teams")
            }
        }
        Spacer(Modifier.height(10.dp))
        if (tab == FootballTab.Clubs && club == null) {
            Clubs(state, competitions, myTeams)
            return@Column
        }

        val now = System.currentTimeMillis()
        val today = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()
        val shown = remember(fixtures, tab, club, myTeams, today) {
            when {
                club != null -> fixtures.filter { it.home.id == club.id || it.away.id == club.id }
                tab == FootballTab.MyTeams -> fixtures.filter { it.home.id in myTeams || it.away.id in myTeams }
                tab == FootballTab.Today -> fixtures.filter { it.state == MatchState.LIVE || dayOf(it.kickoff) == today }
                tab is FootballTab.Comp -> fixtures.filter { it.competition == tab.c }
                else -> fixtures
            }
        }
        val page = club?.id ?: tab.label
        val rows = remember(shown, page, today) { sportsRows(shown, System.currentTimeMillis(), { time.format(Date(it)) }, { day.format(Date(it)) }) }
        when {
            rows.isNotEmpty() -> androidx.compose.runtime.key(page) {
                FixtureList(
                    state, state.listState(page), rows, myTeams, reminded,
                    showCompetition = club != null || tab !is FootballTab.Comp,
                    onPick = { state.open(it) },
                )
            }
            // Nothing yet, but some of it hasn't been heard from: still looking.
            !readSaved || concerned.any { it !in answered && it !in byCompetition } -> SkeletonRows(6, Modifier.padding(top = 6.dp))
            stale.isNotEmpty() -> EmptyMessage(
                FerryIcons.Football, "Couldn't load ${competitionNames(stale)}",
                "The scores service isn't answering. Ferry keeps trying every couple of minutes.", Modifier.fillMaxSize(),
            )
            else -> EmptyMessage(
                FerryIcons.Football, "No matches",
                when {
                    tab == FootballTab.MyTeams && club == null && myTeams.isEmpty() -> "Pick your clubs under Clubs and their matches appear here."
                    tab == FootballTab.Today && club == null -> "Nothing on today in your competitions."
                    else -> "Nothing in the next two weeks."
                },
                Modifier.fillMaxSize(),
            )
        }
        // The row it should have landed on isn't in this list any more.
        if (rows.isEmpty()) LaunchedEffect(state.landing) { if (state.landing == Landing.MATCH || state.landing == Landing.FIRST_MATCH) state.landing = Landing.TOP }
    }
}

/** How many days are listed, counting from yesterday. */
private const val DAYS = FootballData.DAYS_AHEAD + 1

private fun dayOf(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()

private fun competitionNames(list: List<Competition>): String = when (list.size) {
    1 -> list.first().label
    2 -> "${list[0].label} and ${list[1].label}"
    else -> "the scores"
}

/** Beside the title when some scores couldn't be brought up to date: what's listed is from last time. */
@Composable
private fun StaleScores(stale: List<Competition>, trying: Boolean, onAgain: () -> Unit, onFocus: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (stale.isNotEmpty()) Text("Couldn't update ${competitionNames(stale)}", color = FerryColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1)
        Spacer(Modifier.width(12.dp))
        Button(onClick = onAgain, colors = ferryButtonColors(), modifier = Modifier.onFocusChanged { onFocus(it.isFocused) }) {
            Text(when { stale.isEmpty() -> "Up to date"; trying -> "Trying…"; else -> "Try again" }, maxLines = 1)
        }
    }
}

@Composable
private fun Tabs(state: FootballState, competitions: List<Competition>, haveMyTeams: Boolean, focus: FocusRequester, modifier: Modifier) {
    val tabs = remember(competitions, haveMyTeams) {
        buildList {
            if (haveMyTeams) add(FootballTab.MyTeams)
            add(FootballTab.Today)
            competitions.forEach { add(FootballTab.Comp(it)) }
            add(FootballTab.Clubs)
        }
    }
    // Moving along the tabs switches by itself (no OK needed), after a moment's pause so going past
    // a tab doesn't build its list. Coming back up from the list is always to the tab it belongs to, so
    // the list doesn't change under you (the row is made again after a match: it's told which tab).
    var over by remember { mutableStateOf<FootballTab?>(null) }
    fun choose(t: FootballTab) { if (state.tab != t) state.tab = t }
    LaunchedEffect(over) { over?.let { delay(160); choose(it) } }
    // The tab that's on has to be in sight to take the highlight.
    LaunchedEffect(tabs) {
        val seen = snapshotFlow { state.row.layoutInfo.visibleItemsInfo }.first { it.isNotEmpty() }
        val at = tabs.indexOf(state.tab)
        if (at >= 0 && seen.none { it.index == at }) state.row.scrollToItem(at)
    }
    LazyRow(
        modifier.focusRestorer(focus).onPreviewKeyEvent { e ->
            // Down before the pause is up: into the list of the tab that's highlighted, not the one before.
            val next = over
            if (e.key != Key.DirectionDown || e.type != KeyEventType.KeyDown || next == null || next == state.tab) return@onPreviewKeyEvent false
            choose(next)
            if (next != FootballTab.Clubs) state.landing = Landing.FIRST_MATCH
            true
        },
        state = state.row,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(tabs, key = { it.label }) { t ->
            val selected = state.tab == t
            TabPill(
                // Long competition names get their short form so the row fits.
                if (t is FootballTab.Comp && competitions.size > 4) t.c.short else t.label,
                if (t == FootballTab.MyTeams) FerryIcons.Star else null,
                selected,
                (if (selected) Modifier.focusRequester(focus) else Modifier).onFocusChanged { if (it.isFocused) over = t },
            ) { choose(t) }
        }
    }
}

/** One tab. The highlight is drawn, not animated: the row stays quick to move along. */
@Composable
private fun TabPill(label: String, icon: ImageVector?, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val ink = if (focused) FerryColors.Deep else if (selected) FerryColors.Gold else FerryColors.Muted
    Row(
        modifier.height(42.dp)
            .onFocusChanged { focused = it.isFocused }
            .drawBehind {
                val round = CornerRadius(size.height / 2)
                if (focused) drawRoundRect(FerryColors.Gold, cornerRadius = round)
                else if (selected) drawRoundRect(FerryColors.Gold.copy(alpha = 0.16f), cornerRadius = round)
            }
            .semantics { this.selected = selected }
            .clickable(interactionSource = null, indication = null, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) androidx.tv.material3.Icon(icon, null, tint = ink, modifier = Modifier.padding(end = 6.dp).size(16.dp))
        Text(label, color = ink, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

/** A line of a match list, ready to draw. */
internal sealed interface SportsRow {
    val key: String
    data class Heading(val label: String, val live: Boolean = false) : SportsRow { override val key get() = "h$label" }
    data class Match(val f: Fixture, val time: String) : SportsRow { override val key get() = f.id }
}

/**
 * Matches that are on first, then what's still to come today, then the last day's results, then
 * the days ahead: what can be watched now before what can't.
 */
internal fun sportsRows(
    fixtures: List<Fixture>, now: Long, time: (Long) -> String, day: (Long) -> String, zone: ZoneId = ZoneId.systemDefault(),
): List<SportsRow> {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    fun over(f: Fixture) = f.state == MatchState.FINISHED || (f.state == MatchState.OFF && f.kickoff < now)
    val sorted = fixtures.sortedBy { it.kickoff }
    val (past, ahead) = sorted.filter { it.state != MatchState.LIVE }.partition(::over)
    val byDay = ahead.groupBy { Instant.ofEpochMilli(it.kickoff).atZone(zone).toLocalDate() }
    fun rows(list: List<Fixture>) = list.map { SportsRow.Match(it, time(it.kickoff)) }
    return buildList {
        val live = sorted.filter { it.state == MatchState.LIVE }
        if (live.isNotEmpty()) { add(SportsRow.Heading("Live now", live = true)); addAll(rows(live)) }
        byDay.filterKeys { it <= today }.values.flatten().let { if (it.isNotEmpty()) { add(SportsRow.Heading("Today")); addAll(rows(it)) } }
        past.filter { now - it.kickoff < 20 * 3_600_000L }.let { if (it.isNotEmpty()) { add(SportsRow.Heading("Results")); addAll(rows(it)) } }
        byDay.filterKeys { it > today }.forEach { (_, list) -> add(SportsRow.Heading(day(list.first().kickoff))); addAll(rows(list)) }
    }
}

/**
 * [new] with everything that was already in [old] in the place it had, and anything else after it:
 * what the list shows while the highlight is in it, so nothing moves under it.
 */
internal fun <T> keepPlaces(old: List<T>, new: List<T>, key: (T) -> String): List<T> {
    val latest = new.associateBy(key)
    val places = old.mapTo(HashSet(), key)
    return old.map { latest[key(it)] ?: it } + new.filter { key(it) !in places }
}

@Composable
private fun FixtureList(
    state: FootballState,
    list: LazyListState,
    latest: List<SportsRow>,
    myTeams: Set<String>,
    reminded: Set<String>,
    showCompetition: Boolean,
    onPick: (Fixture) -> Unit,
) {
    var inside by remember { mutableStateOf(false) }
    // While the highlight is in the list only the scores change; the order catches up when it leaves.
    // More or fewer matches is a different list, and is shown as one.
    val held = remember { arrayOf(latest) }
    val same = remember(latest) { latest.mapTo(HashSet()) { it.key }.containsAll(held[0].filterIsInstance<SportsRow.Match>().map { it.key }) && latest.count { it is SportsRow.Match } == held[0].count { it is SportsRow.Match } }
    val rows = if (inside && same) {
        val byId = latest.associateBy { it.key }
        held[0].map { if (it is SportsRow.Match) byId[it.key] ?: it else it }
    } else latest
    held[0] = rows
    LaunchedEffect(rows.size) { if (!inside && state.landing == null) list.requestScrollToItem(0) }

    val land = remember { FocusRequester() }
    val landing = state.landing
    val landOn = when (landing) {
        Landing.MATCH -> state.lastFixtureId
        Landing.FIRST_MATCH -> rows.firstOrNull { it is SportsRow.Match }?.key
        else -> null
    }
    LaunchedEffect(landOn) {
        if (landOn == null) return@LaunchedEffect
        val at = rows.indexOfFirst { it.key == landOn }
        if (at >= 0 && list.layoutInfo.visibleItemsInfo.none { it.key == landOn }) list.scrollToItem((at - 1).coerceAtLeast(0))
        state.landing = if (at >= 0 && land.requestWhenReady()) null else Landing.TOP
    }
    LazyColumn(
        Modifier.onFocusChanged { inside = it.hasFocus }.focusRestorer(), state = list,
        verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp),
    ) {
        items(rows, key = { it.key }, contentType = { it is SportsRow.Heading }) { row ->
            when (row) {
                is SportsRow.Heading -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 14.dp, bottom = 4.dp, start = 12.dp)) {
                    if (row.live) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(FerryColors.Live))
                        Spacer(Modifier.width(7.dp))
                    }
                    Text(row.label.uppercase(), color = if (row.live) FerryColors.Live else FerryColors.Muted, style = MaterialTheme.typography.labelSmall)
                }
                is SportsRow.Match -> MatchRow(
                    row.f, row.time, myTeams, row.f.id in reminded, showCompetition,
                    if (row.key == landOn) Modifier.focusRequester(land) else Modifier,
                ) { onPick(row.f) }
            }
        }
    }
}

@Composable
private fun MatchRow(f: Fixture, time: String, myTeams: Set<String>, reminded: Boolean, showCompetition: Boolean, modifier: Modifier, onClick: () -> Unit) {
    FerryRow(
        onClick = onClick,
        modifier = modifier,
        leading = {
            Box(Modifier.width(84.dp), contentAlignment = Alignment.CenterStart) {
                when (f.state) {
                    MatchState.LIVE -> Tag(f.detail, FerryColors.Live, dot = true)
                    MatchState.FINISHED -> Tag(f.badge, FerryColors.Muted, filled = false)
                    MatchState.UPCOMING, MatchState.OFF -> Text(time, color = FerryColors.Muted,
                        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = TABULAR), maxLines = 1)
                }
            }
        },
        headline = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TeamName(f.home, f.home.id in myTeams, Modifier.weight(1f), alignEnd = true)
                Text(
                    when {
                        f.state == MatchState.OFF -> f.detail
                        f.homeScore != null -> "${f.homeScore} – ${f.awayScore}"
                        else -> "v"
                    },
                    color = if (f.homeScore != null) FerryColors.Text else FerryColors.Muted,
                    style = (if (f.homeScore != null) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleSmall).copy(fontFeatureSettings = TABULAR),
                    modifier = Modifier.padding(horizontal = 14.dp), maxLines = 1,
                )
                TeamName(f.away, f.away.id in myTeams, Modifier.weight(1f), alignEnd = false)
            }
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (reminded) {
                    androidx.tv.material3.Icon(FerryIcons.Bell, null, tint = FerryColors.Sea, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(8.dp))
                }
                if (showCompetition) Text(f.competition.short, color = FerryColors.Muted, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        },
    )
}

@Composable
private fun TeamName(t: Team, mine: Boolean, modifier: Modifier, alignEnd: Boolean) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (alignEnd) Arrangement.End else Arrangement.Start) {
        if (!alignEnd) Crest(t)
        if (mine && alignEnd) androidx.tv.material3.Icon(FerryIcons.Star, null, tint = FerryColors.Text, modifier = Modifier.size(13.dp))
        Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.titleSmall)
        if (mine && !alignEnd) androidx.tv.material3.Icon(FerryIcons.Star, null, tint = FerryColors.Text, modifier = Modifier.size(13.dp))
        if (alignEnd) Crest(t)
    }
}

@Composable
private fun Crest(t: Team, size: androidx.compose.ui.unit.Dp = 28.dp) {
    var failed by remember(t.logo) { mutableStateOf(false) }
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        if (t.logo != null && !failed) AsyncImage(t.logo, null, Modifier.size(size), onError = { failed = true })
        else {
            // No crest (or it didn't load): the club's initials on a disc, so the row isn't lopsided.
            val initials = t.name.split(' ', '-').filter { it.isNotBlank() && it.first().isLetter() }.take(2)
                .joinToString("") { it.first().uppercase() }.ifEmpty { "?" }
            Box(Modifier.size(size).clip(androidx.compose.foundation.shape.CircleShape).background(FerryColors.Raised), contentAlignment = Alignment.Center) {
                Text(initials, color = FerryColors.Muted, style = if (size >= 40.dp) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        }
    }
}

/** Every club in the enabled competitions. Only asked for when this tab is opened. */
@Composable
private fun Clubs(state: FootballState, competitions: List<Competition>, myTeams: Set<String>) {
    val graph = LocalContext.current.graph
    var teams by remember { mutableStateOf<List<Team>>(emptyList()) }
    var waiting by remember { mutableStateOf(true) }
    var again by remember { mutableIntStateOf(0) }
    LaunchedEffect(competitions, again) {
        waiting = true
        teams = competitions.map { c -> async { runCatching { graph.football.teams(c) }.getOrDefault(emptyList()) } }.awaitAll()
            .flatten().distinctBy { it.id }.sortedBy { it.name }
        waiting = false
    }
    when {
        teams.isNotEmpty() -> ClubGrid(state, teams, myTeams)
        waiting -> SkeletonRows(5, Modifier.padding(top = 6.dp))
        else -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            EmptyMessage(FerryIcons.Football, "Couldn't load the clubs", "The scores service isn't answering.")
            Spacer(Modifier.height(16.dp))
            Button(onClick = { state.landing = Landing.TOP; again++ }, colors = ferryButtonColors()) { Text("Try again") }
        }
    }
    if (teams.isEmpty()) LaunchedEffect(state.landing, waiting) { if (state.landing == Landing.CLUB && !waiting) state.landing = Landing.TOP }
}

@Composable
private fun ClubGrid(state: FootballState, teams: List<Team>, myTeams: Set<String>) {
    // Mine first, as they were when this opened: adding one doesn't move the rest about.
    val ordered = remember(teams) { teams.partition { it.id in myTeams }.let { (mine, others) -> mine + others } }
    val land = remember { FocusRequester() }
    LaunchedEffect(state.landing) {
        if (state.landing != Landing.CLUB) return@LaunchedEffect
        val at = ordered.indexOfFirst { it.id == state.lastClubId }
        if (at >= 0 && state.grid.layoutInfo.visibleItemsInfo.none { it.key == state.lastClubId }) state.grid.scrollToItem(at)
        state.landing = if (at >= 0 && land.requestWhenReady()) null else Landing.TOP
    }
    // A grid of crests: a whole league fits on one screen instead of a long single column.
    LazyVerticalGrid(
        columns = GridCells.Fixed(6),
        state = state.grid,
        modifier = Modifier.focusRestorer(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(vertical = 8.dp, horizontal = 4.dp),
    ) {
        items(ordered, key = { it.id }) { t ->
            val tile = RoundedCornerShape(14.dp)
            Surface(
                onClick = { state.openClub(t) },
                modifier = if (t.id == state.lastClubId) Modifier.focusRequester(land) else Modifier,
                shape = ClickableSurfaceDefaults.shape(tile),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f),
                colors = ClickableSurfaceDefaults.colors(
                    containerColor = FerryColors.Navy, contentColor = FerryColors.Text,
                    focusedContainerColor = FerryColors.FocusFill, focusedContentColor = FerryColors.Text,
                ),
                border = ClickableSurfaceDefaults.border(focusedBorder = Border(androidx.compose.foundation.BorderStroke(2.dp, FerryColors.Gold), shape = tile)),
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Crest(t, 48.dp)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (t.id in myTeams) {
                            androidx.tv.material3.Icon(FerryIcons.Star, "In My teams", tint = FerryColors.Text, modifier = Modifier.size(12.dp))
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

/** A match more than a quarter of an hour off is one to be reminded of; nearer than that, one to watch. */
internal fun remindFirst(f: Fixture, now: Long): Boolean = f.state == MatchState.UPCOMING && f.kickoff - now > 15 * 60_000L

@Composable
private fun Candidates(
    state: FootballState,
    f: Fixture,
    active: Boolean,
    clear: Modifier,
    hasReminder: Boolean,
    mine: Boolean,
    onPlay: (StreamCandidate, List<StreamCandidate>) -> Unit,
) {
    val graph = LocalContext.current.graph
    val dayFormat = remember { SimpleDateFormat("EEE d MMM", Locale.getDefault()) }
    val clock = remember { java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT) }
    val list = state.candidates
    val played = remember { FocusRequester() }
    val watch = remember { FocusRequester() }
    val remind = remember { FocusRequester() }
    var asking by remember { mutableStateOf(false) }
    // Placed once when the match opens, and again on coming back from the player (on the stream that
    // was played). Watch takes the highlight even while Ferry is still looking, so it isn't moved later.
    LaunchedEffect(f.id, active) {
        if (!active) return@LaunchedEffect
        val done = when {
            state.lastPlayed != null -> played.requestWhenReady()
            remindFirst(f, System.currentTimeMillis()) -> remind.requestWhenReady()
            else -> false
        }
        if (!done) watch.requestWhenReady()
    }
    Row(clear, verticalAlignment = Alignment.CenterVertically) {
        if (f.state == MatchState.LIVE) { Tag("Live ${f.detail}", FerryColors.Live, dot = true); Spacer(Modifier.width(12.dp)) }
        Text(
            listOf(
                f.competition.label,
                when (f.state) {
                    MatchState.LIVE -> "${f.homeScore} – ${f.awayScore}"
                    MatchState.FINISHED, MatchState.OFF -> f.outcome
                    MatchState.UPCOMING -> "Kick-off ${dayFormat.format(Date(f.kickoff))}, ${clock.format(Date(f.kickoff))}"
                },
            ).joinToString("  ·  "),
            color = FerryColors.Muted, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = TABULAR), maxLines = 1,
        )
    }
    Spacer(Modifier.height(12.dp))
    if (f.state == MatchState.OFF) {
        Button(onClick = { state.closeMatch() }, colors = ferryButtonColors(), modifier = Modifier.focusRequester(watch)) { Text("Back to the matches") }
        EmptyMessage(FerryIcons.Football, f.detail, "This match isn't being played now. It's listed again here when it has a new date.", Modifier.fillMaxSize())
        return
    }
    // Watch the best stream in one press; remind me before kick-off.
    val best = list?.firstOrNull()
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(
            onClick = { best?.let { onPlay(it, list) } },
            enabled = best != null,
            colors = ferryButtonColors(),
            modifier = Modifier.focusRequester(watch),
        ) {
            androidx.tv.material3.Icon(FerryIcons.Play, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(best?.let { "Watch  ·  ${it.name}" } ?: if (state.searching) "Looking for streams…" else "No stream found")
        }
        if (f.state == MatchState.UPCOMING) {
            Button(
                // One of mine: this match, or all of them? Any other is a plain switch.
                onClick = { if (mine) asking = true else graph.scope.launch { graph.reminders.toggleFixture(f) } },
                colors = ferryOutlinedButtonColorsAsButton(), border = ferrySecondaryButtonBorder(), modifier = Modifier.focusRequester(remind),
            ) {
                androidx.tv.material3.Icon(FerryIcons.Bell, null, tint = if (hasReminder) FerryColors.Sea else FerryColors.Text, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (hasReminder) "Reminder set  ·  5 min before" else "Remind me")
            }
        }
    }
    if (asking) MatchReminderDialog(f) { asking = false }
    Spacer(Modifier.height(10.dp))
    when {
        list.isNullOrEmpty() && state.searching -> Column {
            Hint("Looking through your playlist and guides…")
            Spacer(Modifier.height(10.dp))
            SkeletonRows(5)
        }
        list.isNullOrEmpty() -> EmptyMessage(
            FerryIcons.Search, "No streams found yet",
            "Providers often rename their event channels shortly before kick-off, so check again nearer the time.",
            Modifier.fillMaxSize(),
        )
        else -> {
            Hint(
                (if (state.searching) "${list.size} so far, still looking…" else "${list.size} possible streams, best first") +
                    "   ·   while watching, ▲ ▼ moves through this list   ·   Back returns here",
                color = FerryColors.Muted,
            )
            Spacer(Modifier.height(8.dp))
            Streams(state, f.id, list, played, onPlay)
        }
    }
}

@Composable
private fun Streams(state: FootballState, match: String, latest: List<StreamCandidate>, played: FocusRequester, onPlay: (StreamCandidate, List<StreamCandidate>) -> Unit) {
    var inside by remember(match) { mutableStateOf(false) }
    // The finder adds to the list and re-sorts it as it goes: not while someone is moving through it.
    val held = remember(match) { arrayOf(latest) }
    val list = if (inside) keepPlaces(held[0], latest) { it.channel.id } else latest
    held[0] = list
    val listState = rememberLazyListState()
    // Rows arriving above the first visible one would otherwise push the list down.
    LaunchedEffect(latest) { if (!inside && state.lastPlayed == null) listState.requestScrollToItem(0) }
    val groups = remember(list) { list.groupBy { it.group }.toSortedMap() }
    // Up and down while watching go through the streams in the order they're listed here.
    val order = remember(groups) { groups.values.flatten() }
    LazyColumn(
        Modifier.onFocusChanged { inside = it.hasFocus }, state = listState,
        verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp),
    ) {
        groups.forEach { (group, members) ->
            item(key = "h${group.name}", contentType = "heading") {
                Text(group.label.uppercase(), color = FerryColors.Muted, style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp, start = 12.dp))
            }
            items(members, key = { it.channel.id }, contentType = { "stream" }) { c ->
                FerryRow(
                    onClick = { onPlay(c, order) },
                    modifier = if (c.channel.id == state.lastPlayed) Modifier.focusRequester(played) else Modifier,
                    leading = { LogoChip(c.channel.logo, c.channel.name, width = 58.dp, height = 36.dp) },
                    headline = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(c.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f, fill = false))
                            c.quality?.let { Spacer(Modifier.width(8.dp)); Tag(it, FerryColors.Muted, filled = false, upper = false) }
                            if (c.country != null && group != StreamCandidate.Group.UK) { Spacer(Modifier.width(6.dp)); Tag(c.country, FerryColors.Muted, filled = false) }
                        }
                    },
                    supporting = {
                        Text(if (c.channel.groupTitle == null) c.reason else "${c.reason}  ·  ${c.channel.groupTitle}",
                            color = FerryColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    trailing = {
                        Tag(c.strength, when { c.score >= 85 -> FerryColors.Gold; c.score >= 60 -> FerryColors.Sea; else -> FerryColors.Muted }, filled = c.score >= 85)
                    },
                )
            }
        }
    }
}
