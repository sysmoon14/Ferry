@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class, androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package dev.sysmoon.ferry.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.runtime.State
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.util.lerp
import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.displayName
import dev.sysmoon.ferry.data.epgKey
import dev.sysmoon.ferry.data.shownNumber
import dev.sysmoon.ferry.graph
import dev.sysmoon.ferry.player.ZapScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.DateFormat
import java.util.Date

const val FAVOURITES = "\u0000fav"
const val ALL = "\u0000all"
const val RECENT = "\u0000recent"
/** Rail keys for Sky layout sections ("\u0000sky:Sports"). */
const val SKY_PREFIX = "\u0000sky:"
private const val GUIDE_LIMIT = 1_000

/** Top-level menu sections that live on the guide screen (Sports, Search and Settings open their own screens). */
enum class Section(val label: String) {
    FAVOURITES("Favourites"),
    GUIDE("TV Guide"),
    LIST("Channels"),
}

/** Where focus is on the guide screen: the main menu, the group list, or the channels. */
private enum class Level { MENU, RAIL, CONTENT }

/** What a move into the channels should land on. */
sealed interface GuideFocus {
    /** The first channel, at the current time. */
    data object Top : GuideFocus
    /** A particular channel (the one playing, coming back from the player). */
    data class Channel(val id: String) : GuideFocus
    /** Wherever the highlight was left. */
    data object Stay : GuideFocus
    /** This channel if the list has it (the one last watched), otherwise the first. */
    data class Near(val id: String?) : GuideFocus
}

/** Where focus goes when the guide comes back into view. */
enum class GuideReturn {
    /** The main menu: back from search, settings or sports. */
    MENU,
    /** The channel playing: back from the player. */
    PLAYING,
    /** Into the channels, near the one last watched: the guide was asked for by a link. */
    CHANNELS,
}

/**
 * One request to focus the channels; [n] makes each one distinct. [group] is the list it is for:
 * only that group's grid/list acts on it (the outgoing group's grid was answering requests for
 * the next one, taking focus for a frame and then vanishing under it). [toMenu]: it came from the main menu.
 */
data class FocusRequest(val n: Int, val target: GuideFocus, val toMenu: Boolean, val group: String)

private enum class MenuItem(val label: String, val icon: ImageVector) {
    SEARCH("Search", FerryIcons.Search),
    FAVOURITES("Favourites", FerryIcons.Star),
    SPORTS("Sports", FerryIcons.Football),
    GUIDE("TV Guide", FerryIcons.Grid),
    LIST("Channels", FerryIcons.List),
    SETTINGS("Settings", FerryIcons.Settings),
}

private fun MenuItem.section() = when (this) {
    MenuItem.FAVOURITES -> Section.FAVOURITES
    MenuItem.GUIDE -> Section.GUIDE
    MenuItem.LIST -> Section.LIST
    else -> null
}

private val RAIL_WIDTH = 236.dp
/** Longest a link waits for the channels before the menu opens after all. */
private const val LANDING_MS = 6_000L
/** Width of the collapsed main menu: its 56dp icon items plus 12dp padding each side. */
private val NAV_COLLAPSED = 80.dp
private val NAV_OPEN = 256.dp

@Composable
fun GuideScreen(
    /** The group picked in TV Guide / Channel List (Favourites has its own list). */
    selected: String,
    onSelect: (String) -> Unit,
    section: Section,
    onSection: (Section) -> Unit,
    /** The channel playing (kept in view behind the player, focused when coming back to the guide). */
    playingId: String?,
    /** False while another screen (player, search, settings) is on top. */
    active: Boolean,
    /** The full-screen player is covering the guide. */
    playerShowing: Boolean,
    /** Bumped each time the guide comes back into view. */
    returnSignal: Int,
    /** Where focus should go then. */
    returnTo: GuideReturn,
    onOpenPlayer: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenFootball: () -> Unit,
) {
    val graph = LocalContext.current.graph
    val scope = rememberCoroutineScope()
    val dao = graph.db.channels()
    // Only the selected group is ever loaded (capped), so 20k+ channel lineups stay light.
    // .catch: a failed read (e.g. mid-refresh) shows an empty list instead of crashing.
    val groups by remember { dao.observeGroups().catch { emit(emptyList()) } }
        .collectAsState(initial = emptyList())
    val total by remember { dao.observeVisibleCount().catch { emit(0) } }.collectAsState(initial = 0)
    val groupCounts by remember { dao.observeGroupCounts().map { rows -> rows.associate { it.name to it.count } }.catch { emit(emptyMap()) } }
        .collectAsState(initial = emptyMap())
    // Sky layout: Sky's sections replace provider groups; picked provider groups follow as extras.
    // Null until read. Which list this is depends on them, and the wrong one mustn't show first: a jump
    // to a channel landed in it, and lost its place when the right one came.
    val skyChosen by remember { graph.settings.skyLayout }.collectAsState(initial = null as Boolean?)
    val skyFound by remember { dao.observeSkySections().catch { emit(emptyList()) } }.collectAsState(initial = null as List<dev.sysmoon.ferry.data.GroupSummary>?)
    val settled = skyChosen != null && skyFound != null
    val skyLayout = skyChosen == true
    val skyCounts = remember(skyFound) { skyFound.orEmpty().associate { it.name to it.count } }
    val skySections = skyCounts.keys
    val skyExtras by remember { graph.settings.skyExtraGroups }.collectAsState(initial = emptySet())
    val sky = skyLayout && skySections.isNotEmpty()
    val railGroups = if (sky) groups.filter { it in skyExtras } else groups
    val recents by remember { graph.settings.recents }.collectAsState(initial = emptyList())

    val gridView = section != Section.LIST
    // One clock for the channel list: now/next and the progress bars follow it.
    val listNow = rememberMinute()
    val hasRail = section != Section.FAVOURITES
    val validKeys = buildSet {
        add(ALL); if (recents.isNotEmpty()) add(RECENT)
        if (sky) skySections.forEach { add(SKY_PREFIX + it) }
        addAll(railGroups)
        add(PROVIDER)
    }
    // Fall back to All when the selection disappears (layout switched, recents cleared…).
    val effective = when {
        section == Section.FAVOURITES -> FAVOURITES
        selected == RECENT && recents.isEmpty() -> ALL
        (groups.isEmpty() || !settled) && selected != FAVOURITES -> selected // lists still loading: keep the selection
        selected in validKeys -> selected
        else -> ALL
    }
    val wanted = Triple(effective, sky, settled)
    val shownFlow = remember(wanted) {
        when {
            !settled -> kotlinx.coroutines.flow.emptyFlow<List<ChannelEntity>>()
            effective == FAVOURITES -> dao.observeFavourites()
            effective == PROVIDER -> kotlinx.coroutines.flow.flowOf(emptyList<ChannelEntity>()) // ProviderBrowser loads its own
            effective == RECENT -> graph.settings.recents.flatMapLatest { ids ->
                dao.observeByIds(ids).map { rows -> ids.mapNotNull { id -> rows.firstOrNull { it.id == id && !it.hidden } } }
            }
            effective == ALL && sky -> dao.observeSkyAll()
            effective == ALL -> dao.observeFirst(GUIDE_LIMIT)
            effective.startsWith(SKY_PREFIX) -> dao.observeSkySection(effective.removePrefix(SKY_PREFIX))
            else -> dao.observeGroup(effective, GUIDE_LIMIT)
        }.catch { emit(emptyList()) }.map { wanted to it }
    }
    // Tagged with the list it belongs to: collectAsState keeps the previous group's rows until the
    // new query emits, and showing (or focusing) those for a frame is the "opens at 121" jump.
    val loaded by shownFlow.collectAsState(initial = null)
    val loading = loaded?.first != wanted
    val shown = if (loading) emptyList() else loaded?.second.orEmpty()
    val zapScope = when {
        effective == FAVOURITES -> ZapScope.Favourites
        effective == RECENT -> ZapScope.Recent
        effective == ALL && sky -> ZapScope.Sky(null)
        effective == ALL -> ZapScope.All
        effective.startsWith(SKY_PREFIX) -> ZapScope.Sky(effective.removePrefix(SKY_PREFIX))
        else -> ZapScope.Group(effective)
    }
    // Long-press menu (favourite + stream picker) for this channel, if open, and the evenings it can jump to.
    var menuFor by remember { mutableStateOf<ChannelEntity?>(null) }
    var menuJumps by remember { mutableStateOf(emptyList<Pair<String, () -> Unit>>()) }
    var hiddenSignal by remember { mutableIntStateOf(0) }
    menuFor?.let { ChannelMenu(it, zapScope, onDismiss = { menuFor = null }, onPlayed = onOpenPlayer, onHidden = { hiddenSignal++ }, jumps = menuJumps) }

    // OK on something still to come: this one, or every one? The bells that appear say the rest.
    var remindFor by remember { mutableStateOf<Pair<ChannelEntity, dev.sysmoon.ferry.data.ProgrammeEntity>?>(null) }
    remindFor?.let { (ch, p) -> ReminderDialog(ch, p) { remindFor = null } }

    // Where focus goes when it moves into the channels. Every way in names its target: picking a
    // group starts at the top; coming back from the player lands on the playing channel. Nothing
    // else moves the list or the focus (no restoring, no following the stream in the background).
    var focusRequest by remember { mutableStateOf<FocusRequest?>(null) }
    var focusCounter by remember { mutableIntStateOf(0) }
    val listState = remember(effective) { androidx.compose.foundation.lazy.LazyListState() }
    /** The list row that a focus request should land on. */
    var listTargetId by remember { mutableStateOf<String?>(null) }
    val listTargetFocus = remember { FocusRequester() }

    data class RailEntry(val key: String, val label: String, val icon: ImageVector? = null)
    val rail = buildList {
        if (recents.isNotEmpty()) add(RailEntry(RECENT, "Recently watched"))
        add(RailEntry(ALL, "All channels"))
        if (sky) skySections.forEach { add(RailEntry(SKY_PREFIX + it, it)) }
        railGroups.forEach { add(RailEntry(it, it)) }
        add(RailEntry(PROVIDER, "Provider lists", FerryIcons.Layers))
    }
    val currentMenuItem = when (section) {
        Section.FAVOURITES -> MenuItem.FAVOURITES
        Section.GUIDE -> MenuItem.GUIDE
        Section.LIST -> MenuItem.LIST
    }

    // Three levels: the main menu (which opens out while it has focus), then (TV Guide and
    // Channels) the group list, then the channels. Back walks back up; Back in the main menu
    // leaves the app.
    val railState = rememberLazyListState()
    val railFocus = remember { FocusRequester() }
    val menuFocus = remember { FocusRequester() }
    var level by remember { mutableStateOf(if (playerShowing) Level.CONTENT else Level.MENU) }
    var channelsFocused by remember { mutableStateOf(false) }
    var railFocused by remember { mutableStateOf(false) }
    LaunchedEffect(channelsFocused) { if (channelsFocused) level = Level.CONTENT }
    // Already in its final state when the player shrinks away.
    LaunchedEffect(playerShowing) { if (playerShowing) level = Level.CONTENT }

    val focusMenu: () -> Unit = {
        scope.launch {
            if (level != Level.MENU) { level = Level.MENU; withFrameNanos { } }
            runCatching { menuFocus.requestFocus() }
        }
    }
    val focusRail: () -> Unit = {
        scope.launch {
            if (level != Level.RAIL) { level = Level.RAIL; withFrameNanos { } }
            val index = rail.indexOfFirst { it.key == effective }.coerceAtLeast(0)
            if (railState.layoutInfo.visibleItemsInfo.none { it.index == index }) {
                railState.scrollToItem(index)
                withFrameNanos { }
            }
            runCatching { railFocus.requestFocus() }
        }
    }
    /**
     * Moves into the channels at [target]. The group list stays as it is until a channel has
     * actually taken focus (then [channelsFocused] flips the level and the list slides away), so a
     * row that takes a few frames to compose never shows as a flicker. [toMenu]: whether the move
     * came from the main menu (Favourites), for the one case where there's nothing to focus.
     */
    val focusContent: (target: GuideFocus, toMenu: Boolean, group: String) -> Unit = { target, toMenu, group ->
        focusRequest = FocusRequest(++focusCounter, target, toMenu, group)
    }
    /** Back (or Left at the edge) from the channels. */
    val backFromContent: () -> Unit = { if (hasRail) focusRail() else focusMenu() }
    // A hidden channel's row vanishes under the focus: put it back on the list. (The grid keeps its own place.)
    LaunchedEffect(hiddenSignal) { if (hiddenSignal > 0 && !gridView) focusContent(GuideFocus.Top, !hasRail, effective) }
    /**
     * A focus request found nothing to land on. Focus hasn't moved, so there's nothing to undo:
     * from the group list you simply stay on the group (the empty message shows beside it); from
     * the main menu (Favourites, with none yet) the menu stays open.
     */
    val focusFailed: (FocusRequest) -> Unit = { _ -> }
    fun enter(item: MenuItem) {
        when (item) {
            MenuItem.SEARCH -> onOpenSearch()
            MenuItem.SPORTS -> onOpenFootball()
            MenuItem.SETTINGS -> onOpenSettings()
            else -> {
                val s = item.section()!!
                onSection(s)
                if (s == Section.FAVOURITES) focusContent(GuideFocus.Top, true, FAVOURITES) else focusRail()
            }
        }
    }
    BackHandler(enabled = active && channelsFocused && !gridView) { backFromContent() }
    BackHandler(enabled = active && railFocused) { focusMenu() }

    // On the way into the channels for a link: until the highlight is there, the menu can't have it and stays closed.
    var landing by remember { mutableStateOf(returnTo == GuideReturn.CHANNELS) }
    val nothingToShow by rememberUpdatedState(!loading && shown.isEmpty())
    LaunchedEffect(Unit) { if (!playerShowing && returnTo != GuideReturn.CHANNELS) { withFrameNanos { }; runCatching { menuFocus.requestFocus() } } }
    // Back from the player (or search/settings/sports, which go to the main menu), or opened by a link.
    LaunchedEffect(returnSignal) {
        if (returnSignal == 0) return@LaunchedEffect
        landing = returnTo == GuideReturn.CHANNELS
        if (returnTo == GuideReturn.MENU) { focusMenu(); return@LaunchedEffect }
        if (returnTo == GuideReturn.CHANNELS) {
            val last = graph.settings.lastChannelId()
            level = Level.CONTENT
            focusContent(GuideFocus.Near(last), false, effective)
            // It goes from the row for a moment when the programmes arrive, so it has to stay a while to count.
            withTimeoutOrNull(LANDING_MS) {
                snapshotFlow { channelsFocused to nothingToShow }.mapLatest { (there, empty) -> if (there) delay(500); there || empty }.first { it }
            }
            landing = false
            if (!channelsFocused) focusMenu()
            return@LaunchedEffect
        }
        val id = playingId
        val inList = id != null && (gridView || effective == PROVIDER || shown.any { it.id == id })
        if (!inList) { backFromContent(); return@LaunchedEffect }
        level = Level.CONTENT
        focusContent(GuideFocus.Channel(id!!), false, effective)
    }
    // List view: carry out a focus request — scroll the row on screen, let it compose, focus it.
    var doneRequest by remember { mutableIntStateOf(0) }
    LaunchedEffect(focusRequest, gridView, loading, shown.isEmpty()) {
        val r = focusRequest ?: return@LaunchedEffect
        // The grid and the provider list handle their own.
        if (loading || gridView || effective == PROVIDER || r.n == doneRequest || r.group != effective) return@LaunchedEffect
        // The list may still be loading: wait for it (the effect runs again when rows arrive).
        if (shown.isEmpty()) { delay(1_500); if (shown.isEmpty()) { doneRequest = r.n; focusFailed(r) }; return@LaunchedEffect }
        doneRequest = r.n
        val index = when (val t = r.target) {
            GuideFocus.Top, GuideFocus.Stay -> 0
            is GuideFocus.Channel -> shown.indexOfFirst { it.id == t.id }
            is GuideFocus.Near -> shown.indexOfFirst { it.id == t.id }.coerceAtLeast(0)
        }
        if (index < 0) { if (r.target is GuideFocus.Channel) backFromContent(); return@LaunchedEffect }
        listTargetId = shown[index].id
        listState.scrollToItem(if (r.target == GuideFocus.Top) 0 else (index - 2).coerceAtLeast(0))
        // The row composes over the next frame or two: keep trying before giving up.
        var focused = false
        for (attempt in 0 until 20) {
            withFrameNanos { }
            if (runCatching { listTargetFocus.requestFocus() }.isSuccess) { focused = true; break }
        }
        if (!focused && r.target is GuideFocus.Channel) backFromContent()
    }

    var menuFocused by remember { mutableStateOf(false) }
    // The group list slides over from the left and the channels move along to make room. They are
    // laid out once, at their full width, and only drawn further over: giving them a new width on
    // every frame of the slide is what used to make it stutter.
    val railOpen = level == Level.RAIL && hasRail
    val railShown = animateFloatAsState(if (railOpen) 1f else 0f, tween(200), label = "groups")
    // Built once the first screen has settled, so opening it later is only a slide.
    var railBuilt by remember { mutableStateOf(false) }
    LaunchedEffect(railOpen) { if (!railOpen) delay(1_200); railBuilt = true }
    val miniShowing = playingId != null
    Box(Modifier.fillMaxSize().background(FerryColors.Deep)) {
        // The menu overlays the content (it doesn't push it), so leave its collapsed width clear.
        Box(Modifier.fillMaxSize().padding(start = NAV_COLLAPSED + 20.dp, end = 32.dp, top = 14.dp, bottom = 10.dp)) {
            // Channels
            Column(
                Modifier.fillMaxSize()
                    .graphicsLayer { translationX = railShown.value * (RAIL_WIDTH + 24.dp).toPx() }
                    .onFocusChanged { channelsFocused = it.hasFocus }
                    .focusGroup()
            ) {
                // Leave room on the right for the clock, and the corner mini player when a stream is playing.
                // Room for the clock: "10:51", or "10:51 AM".
                val clock = remember { if (DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(0)).any { it.isLetter() }) 100.dp else 72.dp }
                Row(
                    Modifier.fillMaxWidth().height(40.dp).padding(start = 4.dp, bottom = 10.dp, end = clock + if (miniShowing) MINI_CLEARANCE else 0.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        when {
                            effective == FAVOURITES -> "Favourites"
                            effective == RECENT -> "Recently watched"
                            effective == ALL -> "All channels"
                            effective == PROVIDER -> "Provider lists"
                            else -> effective.removePrefix(SKY_PREFIX)
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (effective == ALL && !sky && total > GUIDE_LIMIT) Row(
                        Modifier.graphicsLayer { alpha = 1f - railShown.value }, verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Spacer(Modifier.width(14.dp))
                        Tag("first $GUIDE_LIMIT of $total", FerryColors.Muted, filled = false)
                        Spacer(Modifier.width(10.dp))
                        Text("Pick a group, or use Search, for the rest", color = FerryColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                // A message sits in the middle of the room there is, which it can be moved to in one go.
                val besideRail = Modifier.padding(end = if (railOpen) RAIL_WIDTH + 24.dp else 0.dp)
                if (effective == PROVIDER) {
                    ProviderBrowser(
                        active = active,
                        focusRequest = focusRequest,
                        refreshKey = total,
                        onOpenPlayer = onOpenPlayer,
                        onBack = backFromContent,
                        modifier = Modifier.weight(1f),
                    )
                } else if (loading) {
                    Spacer(Modifier.weight(1f))
                } else if (shown.isEmpty()) {
                    if (effective == FAVOURITES && total > 0) {
                        EmptyMessage(
                            FerryIcons.StarOutline, "No favourites yet",
                            "Hold OK on any channel in the TV Guide or Channels to add it here.",
                            Modifier.weight(1f).fillMaxWidth().then(besideRail),
                        )
                    } else {
                        EmptyMessage(
                            FerryIcons.Tv, "No channels yet",
                            "Open Settings, scan the code with your phone and add a playlist from there.",
                            Modifier.weight(1f).fillMaxWidth().then(besideRail),
                        )
                    }
                } else if (gridView) key(effective) {
                    GuideGrid(
                        channels = shown,
                        zap = zapScope,
                        active = active,
                        miniShowing = miniShowing,
                        focusRequest = focusRequest,
                        groupKey = effective,
                        onFocusFailed = focusFailed,
                        onOpenPlayer = onOpenPlayer,
                        onMenu = { ch, jumps -> menuJumps = jumps; menuFor = ch },
                        onRemind = { ch, p -> remindFor = ch to p },
                        onBackToGroups = backFromContent,
                        modifier = Modifier.weight(1f),
                        detailAlpha = { 1f - railShown.value },
                    )
                } else {
                    LazyColumn(
                        Modifier.weight(1f),
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        contentPadding = PaddingValues(vertical = 8.dp, horizontal = 4.dp),
                    ) {
                        items(shown, key = { it.id }) { channel ->
                            ChannelRow(
                                channel = channel,
                                nowMs = listNow,
                                playing = playingId == channel.id,
                                modifier = if (channel.id == listTargetId) Modifier.focusRequester(listTargetFocus) else Modifier,
                                onLongClick = { menuJumps = emptyList(); menuFor = channel },
                                onClick = {
                                    // Zapping follows the list you started from, not the provider's group.
                                    graph.player.start(channel, zapScope)
                                    onOpenPlayer()
                                },
                            )
                        }
                    }
                }
            }
            Box(Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = if (miniShowing) MINI_CLEARANCE else 0.dp)) { Clock() }

            // Group list (TV Guide and Channels)
            if (hasRail && (railBuilt || railOpen)) Column(
                Modifier.width(RAIL_WIDTH).fillMaxHeight()
                    .graphicsLayer { alpha = railShown.value; translationX = (railShown.value - 1f) * 24.dp.toPx() }
                    .onFocusChanged { railFocused = it.hasFocus }
                    .focusGroup(),
            ) {
                Text(
                    currentMenuItem.label,
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 14.dp),
                )
                LazyColumn(
                    Modifier.weight(1f),
                    state = railState,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp),
                ) {
                    items(rail, key = { it.key }) { entry ->
                        val isSelected = entry.key == effective
                        // How many channels the group holds, so a 4-channel group and a 400-channel one look different.
                        val count = when {
                            entry.key == ALL -> (if (sky) skyCounts.values.sum() else total).takeIf { it > 0 }
                            entry.key.startsWith(SKY_PREFIX) -> skyCounts[entry.key.removePrefix(SKY_PREFIX)]
                            else -> groupCounts[entry.key]
                        }
                        GroupRow(
                            entry.label, entry.icon, count, isSelected,
                            Modifier.focusProperties { canFocus = railOpen }.then(if (isSelected) Modifier.focusRequester(railFocus) else Modifier),
                            // To the menu's own current entry, like Back, not whichever is level with this row.
                            onLeft = focusMenu,
                            // Right goes into the group, like OK.
                            onRight = {
                                if (isSelected) focusContent(GuideFocus.Stay, false, entry.key)
                                else { onSelect(entry.key); focusContent(GuideFocus.Top, false, entry.key) }
                            },
                            onClick = { onSelect(entry.key); focusContent(GuideFocus.Top, false, entry.key) },
                        )
                    }
                }
            }
        }
        NavRail(
            open = menuFocused && !landing,
            current = currentMenuItem,
            menuFocus = menuFocus,
            reachable = !landing,
            onFocus = { menuFocused = it },
            onEnter = ::enter,
        )
    }
}

/**
 * The main menu: a rail of icons that opens out to show labels while it has focus (and dims
 * what's behind it), like the side menu of any streaming app. It is laid out open and only drawn
 * narrower, so opening it is a few rectangles a frame.
 */
@Composable
private fun NavRail(open: Boolean, current: MenuItem, menuFocus: FocusRequester, reachable: Boolean, onFocus: (Boolean) -> Unit, onEnter: (MenuItem) -> Unit) {
    val shown = animateFloatAsState(if (open) 1f else 0f, tween(200), label = "menu")
    Box(Modifier.fillMaxSize().drawBehind {
        if (shown.value > 0f) drawRect(Color.Black.copy(alpha = 0.5f * shown.value))
        drawRect(FerryColors.Deep, size = Size(lerp(NAV_COLLAPSED.toPx(), NAV_OPEN.toPx(), shown.value), size.height))
    })
    Column(
        Modifier
            .onFocusChanged { onFocus(it.hasFocus) }
            .focusGroup()
            .fillMaxHeight()
            .padding(horizontal = 12.dp, vertical = 16.dp),
    ) {
        // Brand
        Row(Modifier.height(56.dp).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(BrandMark, "Ferry", tint = Color.Unspecified, modifier = Modifier.size(40.dp))
            Text(
                "Ferry", style = MaterialTheme.typography.headlineSmall, maxLines = 1, softWrap = false,
                modifier = Modifier.padding(start = 14.dp).graphicsLayer { alpha = shown.value },
            )
        }
        Spacer(Modifier.height(20.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MenuItem.entries.forEach { item ->
                // Said for each item: said for the menu as a whole, the menu itself could take the
                // highlight, and then nothing in it was lit and Up and Down did nothing.
                val place = Modifier.focusProperties { canFocus = reachable }
                NavItem(item, item == current, shown, if (item == current) place.focusRequester(menuFocus) else place) { onEnter(item) }
            }
        }
    }
}

/** A group in the group list. The highlight is drawn, not animated: it's where you are the moment you press. */
@Composable
private fun GroupRow(label: String, icon: ImageVector?, count: Int?, isSelected: Boolean, modifier: Modifier, onLeft: () -> Unit, onRight: () -> Unit, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val ink = if (isSelected) FerryColors.Gold else FerryColors.Text
    Row(
        modifier.fillMaxWidth().height(48.dp)
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { e ->
                val move = when (e.key) { Key.DirectionLeft -> onLeft; Key.DirectionRight -> onRight; else -> return@onPreviewKeyEvent false }
                if (e.type == KeyEventType.KeyDown) move()
                true
            }
            .drawBehind {
                val round = CornerRadius(12.dp.toPx())
                if (focused) {
                    val w = 2.dp.toPx()
                    drawRoundRect(FerryColors.FocusFill, cornerRadius = round)
                    drawRoundRect(FerryColors.Gold, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), round, Stroke(w))
                } else if (isSelected) drawRoundRect(FerryColors.Navy, cornerRadius = round)
            }
            .semantics { selected = isSelected }
            .clickable(interactionSource = null, indication = null, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, tint = ink, modifier = Modifier.padding(end = 12.dp).size(20.dp))
        Text(label, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        if (count != null) Text("%,d".format(count), color = ink, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        if (isSelected) Icon(FerryIcons.ChevronRight, null, tint = FerryColors.Gold, modifier = Modifier.padding(start = 6.dp).size(20.dp))
    }
}

private val NAV_ITEM = 56.dp

@Composable
private fun NavItem(item: MenuItem, current: Boolean, shown: State<Float>, modifier: Modifier, onEnter: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val ink = if (focused) FerryColors.Deep else if (current) FerryColors.Gold else FerryColors.Muted
    Row(
        modifier.width(NAV_OPEN - 24.dp).height(NAV_ITEM)
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { e ->
                // Right goes into the item, like OK.
                if (e.key == Key.DirectionRight) {
                    if (e.type == KeyEventType.KeyDown) onEnter()
                    true
                } else false
            }
            .drawBehind {
                if (focused) drawRoundRect(FerryColors.Gold, size = Size(lerp(NAV_ITEM.toPx(), size.width, shown.value), size.height), cornerRadius = CornerRadius(14.dp.toPx()))
            }
            .semantics { selected = current }
            .clickable(interactionSource = null, indication = null, role = Role.Tab, onClick = onEnter)
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(item.icon, null, tint = ink, modifier = Modifier.size(24.dp))
        Text(
            item.label, color = ink, style = MaterialTheme.typography.titleSmall, maxLines = 1, softWrap = false,
            modifier = Modifier.padding(start = 16.dp).graphicsLayer { alpha = shown.value },
        )
    }
}

@Composable
private fun Clock() {
    val format = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(60_000 - value % 60_000) // tick on the minute
        }
    }
    Text(format.format(Date(now)), style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = TABULAR), color = FerryColors.Muted)
}

@Composable
private fun ChannelRow(
    channel: ChannelEntity,
    nowMs: Long,
    playing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
) {
    val graph = LocalContext.current.graph
    // Per-row lookup is indexed and cheap; swap for a windowed query when the grid view lands.
    // Reloaded every minute: a list left open across a programme change used to keep the old one.
    val programmes by produceState<List<dev.sysmoon.ferry.data.ProgrammeEntity>>(emptyList(), channel.epgKey, nowMs / 60_000) {
        value = runCatching { graph.db.programmes().upcoming(channel.epgKey, nowMs, 2) }.getOrDefault(value)
    }
    val now = programmes.firstOrNull()?.takeIf { it.start <= nowMs }
    val next = if (now != null) programmes.getOrNull(1) else programmes.firstOrNull()
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }

    FerryRow(
        selected = playing,
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier,
        leading = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${channel.shownNumber}",
                    style = MaterialTheme.typography.labelMedium,
                    color = FerryColors.Muted,
                    modifier = Modifier.width(44.dp),
                )
                LogoChip(channel.logo, channel.name, width = 64.dp, height = 40.dp)
            }
        },
        headline = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (channel.favourite) {
                    Icon(FerryIcons.Star, null, tint = FerryColors.Text, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(channel.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f, fill = false))
                if (channel.streamCount > 1) {
                    Spacer(Modifier.width(10.dp))
                    Text("${channel.streamCount} streams", color = FerryColors.Muted, style = MaterialTheme.typography.labelMedium)
                }
                if (playing) {
                    Spacer(Modifier.width(10.dp))
                    Tag("Watching", FerryColors.Text)
                }
            }
        },
        supporting = {
            Column {
                Text(
                    now?.title ?: "No guide data",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (now != null) FerryColors.Muted else FerryColors.Muted,
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 5.dp)) {
                    if (now != null) {
                        ProgressLine(((nowMs - now.start).toFloat() / (now.stop - now.start).coerceAtLeast(1)), Modifier.width(160.dp))
                        Spacer(Modifier.width(14.dp))
                    }
                    next?.let {
                        Text(
                            "Next ${time.format(Date(it.start))}  ${it.title}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = FerryColors.Muted,
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = TABULAR),
                        )
                    }
                }
            }
        },
    )
}

@Composable
fun ProgressBar(start: Long, stop: Long, modifier: Modifier = Modifier) {
    val fraction = ((System.currentTimeMillis() - start).toFloat() / (stop - start).coerceAtLeast(1)).coerceIn(0f, 1f)
    ProgressLine(fraction, modifier)
}
