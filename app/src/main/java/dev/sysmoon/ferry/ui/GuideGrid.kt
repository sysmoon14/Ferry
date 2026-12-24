package dev.sysmoon.ferry.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListPrefetchScope
import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.layout.LazyLayoutPrefetchState
import androidx.compose.foundation.lazy.layout.NestedPrefetchScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.VectorPainter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.ProgrammeEntity
import dev.sysmoon.ferry.data.archiveDays
import dev.sysmoon.ferry.data.displayName
import dev.sysmoon.ferry.data.epgKey
import dev.sysmoon.ferry.data.shownNumber
import dev.sysmoon.ferry.graph
import dev.sysmoon.ferry.player.ZapScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val SLOT_MS = 30 * 60_000L
private const val WINDOW_MS = 2 * 3_600_000L        // visible span: 2 hours
private const val LOAD_BUCKET_MS = 3 * 3_600_000L   // programmes are loaded in 3h buckets
private const val DAY_MS = 86_400_000L
private const val FUTURE_LIMIT_MS = 7 * DAY_MS       // how far ahead the grid goes, if the listings do
private const val NO_ARCHIVE_BACK_MS = 2 * 3_600_000L // how far back rows without catch-up go
private const val LOAD_MARGIN = 30                    // rows either side of the screen to load programmes for
/** Shorter programmes than this don't have room for a title of their own. */
private const val READABLE_MS = 13 * 60_000L
/** Short neighbours are joined until they last this long. */
private const val JOINED_MS = 30 * 60_000L
/** Number, logo and star, and no more: what's left is the programmes'. A channel without a logo fades its name out here, and says it in full above. */
private fun channelCol(comfortable: Boolean): Dp = if (comfortable) 156.dp else 140.dp
private val ROW_COMPACT: Dp = 34.dp
private val ROW_COMFORTABLE: Dp = 44.dp
private val CELL_GAP = 3.dp
private val CELL_PAD = 8.dp
private val FADE = 18.dp

private fun floorSlot(t: Long) = t - Math.floorMod(t, SLOT_MS)

/**
 * Where the guide is and what its highlight is on. The rows are drawn, not built from focusable
 * cells: the grid as a whole has focus and moves [row] and [time] itself. A move redraws the row
 * left and the row reached, nothing else, and there is no cell to lose focus when its programmes
 * are replaced.
 */
@Stable
private class GridState(val list: LazyListState, start: Long) {
    var windowStart by mutableLongStateOf(floorSlot(start))
    val windowEnd: Long get() = windowStart + WINDOW_MS
    /** The highlighted row, and the time its highlight stays at while moving up and down. */
    var row by mutableIntStateOf(0)
    var time by mutableLongStateOf(start)
    var focused by mutableStateOf(false)
    var programmes by mutableStateOf(emptyMap<String, List<ProgrammeEntity>>())

    var rowPx = 1f
    var viewPx by mutableIntStateOf(0)
    /** What's left over under a screenful of whole rows. */
    val tail: Float get() = if (viewPx == 0) 0f else viewPx - page * rowPx
    /** The first row showing. Always a whole one, so names and times never sit cut in half under the ruler. */
    private var top = 0
    val page: Int get() = (viewPx / rowPx).toInt().coerceAtLeast(1)

    fun at(channel: ChannelEntity): ProgrammeEntity? = programmeAt(programmes[channel.epgKey].orEmpty(), time, windowStart, windowEnd)

    /** Highlights row [target], scrolling just enough to show all of it. */
    fun goTo(target: Int, size: Int, first: Int? = null) {
        if (size == 0) return
        row = target.coerceIn(0, size - 1)
        val wanted = (first ?: top).coerceIn((row - page + 1).coerceAtLeast(0), row).coerceAtMost((size - page).coerceAtLeast(0))
        if (wanted != top || first != null) { top = wanted; list.requestScrollToItem(top) }
    }
}

/** Has the rows just off the screen built in the time left over between frames, so moving on to one costs a draw. */
@OptIn(ExperimentalFoundationApi::class)
private class NextRows : LazyListPrefetchStrategy {
    private val asked = HashMap<Int, LazyLayoutPrefetchState.PrefetchHandle>()

    override fun LazyListPrefetchScope.onScroll(delta: Float, layoutInfo: LazyListLayoutInfo) = Unit

    override fun LazyListPrefetchScope.onVisibleItemsUpdated(layoutInfo: LazyListLayoutInfo) {
        val shown = layoutInfo.visibleItemsInfo
        if (shown.isEmpty()) return
        val wanted = listOf(shown.last().index + 1, shown.first().index - 1, shown.last().index + 2)
            .filter { it in 0 until layoutInfo.totalItemsCount }
        asked.keys.filter { it !in wanted }.forEach { asked.remove(it)?.cancel() }
        wanted.forEach { i -> asked.getOrPut(i) { schedulePrefetch(i) } }
    }

    override fun NestedPrefetchScope.onNestedPrefetch(firstVisibleItemIndex: Int) = Unit
}

/**
 * Titles, measured once and kept. A title is measured at its full length and faded where its cell
 * ends, so moving through time doesn't measure it again for every new width.
 */
private class Labels(private val measurer: TextMeasurer, private val style: TextStyle) {
    private val bold = style.copy(fontWeight = FontWeight.Medium)
    private val strong = style.copy(fontWeight = FontWeight.SemiBold)
    private val kept = object : LinkedHashMap<String, TextLayoutResult>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TextLayoutResult>) = size > 800
    }

    /**
     * [weight]: 0 as it is, 1 for what's on now, 2 for the highlighted channel. Rows about to be needed
     * are measured ahead from another thread, so the lock is only held to look and to keep, never to measure.
     */
    fun of(text: String, weight: Int = 0): TextLayoutResult {
        val key = "$weight$text"
        synchronized(kept) { kept[key] }?.let { return it }
        val made = measurer.measure(text, if (weight == 0) style else if (weight == 1) bold else strong, softWrap = false, maxLines = 1)
        synchronized(kept) { kept[key] = made }
        return made
    }
}

/** A block of a row and what it says: the same whether it's being drawn or got ready to be. */
private class Labelled(val block: CellBlock, val on: Boolean, val past: Boolean, val text: String) {
    val weight get() = if (on) 1 else 0
}

/** The blocks of a row showing from [start], with half an hour either side for the slide to bring in. */
private fun labelled(programmes: List<ProgrammeEntity>, start: Long, now: Long): List<Labelled> =
    guideBlocks(programmes.filter { it.stop > start - SLOT_MS && it.start < start + WINDOW_MS + SLOT_MS }, READABLE_MS, JOINED_MS).map { b ->
        val on = b.start <= now && b.stop > now
        val past = b.stop <= now
        // Several in one: from the one on now, which is what they'll be looking for.
        val named = if (on) b.programmes.filter { it.stop > maxOf(now, start) }.ifEmpty { b.programmes } else b.programmes
        Labelled(b, on, past, blockLabel(named.map { it.title }))
    }

/** The small marks drawn in rows, shared by all of them. */
private class Marks(val star: VectorPainter, val bell: VectorPainter, val replay: VectorPainter)

private fun DrawScope.mark(p: VectorPainter, x: Float, size: Float, tint: Color) =
    translate(x, (this.size.height - size) / 2) { with(p) { draw(Size(size, size), colorFilter = ColorFilter.tint(tint)) } }

/**
 * TiviMate-style timeline guide. Rows are the channels of the selected list; the time window
 * moves in 30-minute steps when the highlight is pushed past either edge, and to the next morning,
 * midday or evening with fast-forward and rewind. OK on a programme that's on now plays live; OK on
 * a past programme plays it from the provider's archive when the channel has catch-up. Long-press
 * OK opens the channel menu. Channel +/− page a screenful of rows at a time, a typed number goes to
 * that channel, and Play/Pause jumps back to now.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GuideGrid(
    channels: List<ChannelEntity>,
    zap: ZapScope,
    active: Boolean,
    /** A stream is on in the corner: leave its place clear. */
    miniShowing: Boolean,
    /** Where to put focus when it moves into the grid (top, or a channel); each request is distinct. */
    focusRequest: FocusRequest?,
    /** The group this grid shows: requests for another group are not ours. */
    groupKey: String,
    /** The request couldn't be met (empty list, channel not in it). */
    onFocusFailed: (FocusRequest) -> Unit,
    onOpenPlayer: () -> Unit,
    /** Long press: open the channel menu (favourite, stream picker), with the evenings to jump to. */
    onMenu: (ChannelEntity, List<Pair<String, () -> Unit>>) -> Unit,
    /** OK on a programme that's still to come. */
    onRemind: (ChannelEntity, ProgrammeEntity) -> Unit,
    /** Back: return to now and hand focus to the group list. */
    onBackToGroups: () -> Unit,
    modifier: Modifier = Modifier,
    /** How visible the details are: they make way for the group list. */
    detailAlpha: () -> Float = { 1f },
) {
    val graph = LocalContext.current.graph

    // Ticks every minute: the now line, what's live and what's past.
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(60_000 - System.currentTimeMillis() % 60_000)
            value = System.currentTimeMillis()
        }
    }
    val nowSlot = floorSlot(now)
    val listState = rememberLazyListState(prefetchStrategy = remember { NextRows() })
    val grid = remember { GridState(listState, System.currentTimeMillis()) }
    val rows by rememberUpdatedState(channels)
    val comfortable by remember { graph.settings.guideComfortable }.collectAsState(initial = false)
    val rowHeight = if (comfortable) ROW_COMFORTABLE else ROW_COMPACT
    grid.rowPx = with(LocalDensity.current) { rowHeight.toPx() }

    // Reload when guide data changes (a refresh replaces it), not just on a timer.
    val epgVersion by remember { graph.db.programmes().observeCount().catch { emit(-1) } }.collectAsState(initial = 0)
    val until by produceState(now + DAY_MS, epgVersion) { value = runCatching { graph.db.programmes().lastStop() }.getOrNull() ?: value }
    val lastStart = floorSlot((until - WINDOW_MS).coerceIn(nowSlot, nowSlot + FUTURE_LIMIT_MS))

    // Programmes are loaded for the rows on screen plus a margin either side, as the list scrolls
    // (a 1000-channel list no longer pulls every programme of the next 12 hours at once). The map
    // starts again when the list, the time bucket or the guide data changes.
    val bucket by remember { derivedStateOf { Math.floorDiv(grid.windowStart, LOAD_BUCKET_MS) } }
    LaunchedEffect(channels, bucket, epgVersion) {
        // The cells already on screen stay until their replacements are loaded: emptying the map
        // first made every row flash "No guide data" on each reload.
        var firstLoad = true
        val loaded = HashSet<String>()
        val from = bucket * LOAD_BUCKET_MS - LOAD_BUCKET_MS
        val to = bucket * LOAD_BUCKET_MS + 3 * LOAD_BUCKET_MS
        snapshotFlow { listState.firstVisibleItemIndex to listState.layoutInfo.visibleItemsInfo.size }
            .collectLatest { (first, count) ->
                val lo = (first - LOAD_MARGIN).coerceAtLeast(0)
                val hi = (first + count.coerceAtLeast(25) + LOAD_MARGIN).coerceAtMost(channels.size)
                if (lo >= hi) return@collectLatest
                // Read a batch when the list comes within half a margin of rows it hasn't got, not one more with every row.
                val soon = channels.subList((first - LOAD_MARGIN / 2).coerceIn(0, hi), (first + count + LOAD_MARGIN / 2).coerceIn(0, channels.size).coerceAtLeast(first.coerceIn(0, hi)))
                if (!firstLoad && soon.all { it.epgKey in loaded }) return@collectLatest
                val keys = channels.subList(lo, hi).map { it.epgKey }.distinct().filter { it !in loaded }
                val read = try { graph.db.programmes().window(keys, from, to).groupBy { it.channelKey } } catch (e: CancellationException) {
                    // The list moved on (a jump to a channel far down it): these rows haven't been read, so they
                    // mustn't count as having nothing on.
                    throw e
                } catch (e: Exception) { emptyMap() }
                loaded += keys
                val fresh = keys.associateWith { read[it].orEmpty() }
                // The first load of a new list / time block replaces everything (rows off screen
                // load when they scroll into view); later ones add to it.
                grid.programmes = if (firstLoad) fresh else grid.programmes + fresh
                firstLoad = false
            }
    }

    // The timeline slides when the window moves instead of jumping: the cells are drawn at their
    // new places straight away and offset by however far the animation still has to go. A jump
    // of hours only slides the last stretch.
    val slideBase = remember { grid.windowStart }
    val windowMinutes = ((grid.windowStart - slideBase) / 60_000L).toFloat()
    val animatedMinutes = animateFloatAsState(windowMinutes, tween(180), label = "guide-window")
    val slide: () -> Float = remember { { ((((grid.windowStart - slideBase) / 60_000L).toFloat() - animatedMinutes.value) / (WINDOW_MS / 60_000f)).coerceIn(-0.25f, 0.25f) } }

    val reminderList by graph.reminders.reminders.collectAsState()
    val reminded = remember(reminderList) { reminderList.map { it.key }.toSet() }

    val focus = remember { FocusRequester() }
    fun toNow() {
        grid.windowStart = floorSlot(System.currentTimeMillis())
        grid.time = System.currentTimeMillis()
    }
    // Back: jump back to now and go to the group list in one press (no scrolling back through
    // catch-up to reach the groups).
    BackHandler(enabled = active && grid.focused) { toNow(); onBackToGroups() }
    // Outside the grid (group list, player) the guide follows the clock, so Back in the group
    // list is free to leave the app and the grid is current when you come back to it.
    LaunchedEffect(grid.focused, nowSlot) { if (!grid.focused) toNow() }

    // The list changed under the highlight (a refresh, a channel hidden): stay on the same channel,
    // or, if that's the one that went, on the one that took its place.
    var on by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(channels) {
        val i = channels.indexOfFirst { it.id == on }
        grid.goTo(if (i >= 0) i else grid.row, channels.size)
        snapshotFlow { grid.row }.collect { on = channels.getOrNull(it)?.id }
    }

    // A focus request: the row it asks for, at the time it is now.
    var doneRequest by remember { mutableIntStateOf(0) }
    LaunchedEffect(focusRequest, channels.isEmpty()) {
        val r = focusRequest ?: return@LaunchedEffect
        if (r.n == doneRequest || r.group != groupKey) return@LaunchedEffect
        // The list may still be loading: wait for it (the effect runs again when rows arrive).
        if (channels.isEmpty()) { delay(1_500); if (rows.isEmpty()) { doneRequest = r.n; onFocusFailed(r) }; return@LaunchedEffect }
        doneRequest = r.n
        val index = when (val t = r.target) {
            GuideFocus.Top -> 0
            GuideFocus.Stay -> grid.row
            is GuideFocus.Channel -> channels.indexOfFirst { it.id == t.id }
            is GuideFocus.Near -> channels.indexOfFirst { it.id == t.id }.coerceAtLeast(0)
        }
        // Back from the player with the channel not in this list: the group list is the place.
        if (index < 0) { onBackToGroups(); return@LaunchedEffect }
        for (attempt in 0 until 20) if (grid.viewPx == 0) withFrameNanos { } // how much fits isn't known yet
        toNow()
        grid.goTo(index, channels.size, first = when (r.target) { GuideFocus.Top -> 0; GuideFocus.Stay -> null; else -> (index - 2).coerceAtLeast(0) })
        for (attempt in 0 until 20) {
            if (runCatching { focus.requestFocus() }.isSuccess) break
            withFrameNanos { }
        }
    }

    // A typed channel number goes to that channel in this list, after a short pause for more digits.
    var digits by remember { mutableStateOf("") }
    var noChannel by remember { mutableStateOf("") }
    LaunchedEffect(digits) {
        if (digits.isEmpty()) return@LaunchedEffect
        delay(if (digits.length >= 3) 700 else 1_400)
        val n = digits.toInt()
        val i = rows.indexOfFirst { it.shownNumber == n }
        if (i >= 0) grid.goTo(i, rows.size) else noChannel = "No channel $n in this list"
        digits = ""
    }
    LaunchedEffect(noChannel) { if (noChannel.isNotEmpty()) { delay(2_000); noChannel = "" } }

    fun select() {
        val channel = rows.getOrNull(grid.row) ?: return
        val p = grid.at(channel)
        val t = System.currentTimeMillis()
        when {
            p == null || (p.start <= t && p.stop > t) -> { graph.player.start(channel, zap); onOpenPlayer() }
            p.stop <= t && graph.player.canCatchUp(channel, p, t) -> { graph.player.startCatchUp(channel, p, zap); onOpenPlayer() }
            // Coming up: OK sets (or clears) a reminder.
            p.start > t -> onRemind(channel, p)
            // Past without an archive: nothing to play.
        }
    }
    /** How far back this row goes: as far as its archive, or a couple of hours. */
    fun firstStart(channel: ChannelEntity) =
        nowSlot - if (channel.archiveDays > 0) channel.archiveDays.coerceAtMost(7) * DAY_MS else NO_ARCHIVE_BACK_MS

    fun shift(to: Long, time: Long) { grid.windowStart = to; grid.time = time }
    fun sideways(by: Int): Boolean {
        val channel = rows.getOrNull(grid.row) ?: return true
        val to = guideSideways(grid.programmes[channel.epgKey].orEmpty(), by, grid.time, grid.windowStart, WINDOW_MS, SLOT_MS)
        // Only the end being moved towards counts: another row (or "Go to an evening") may have gone past the other one.
        val within = to.windowStart == grid.windowStart || if (by > 0) to.windowStart <= lastStart else to.windowStart >= firstStart(channel)
        if (within) shift(to.windowStart, to.time)
        else if (by > 0) Unit
        else onBackToGroups() // as far back as it goes: the group list is that way too
        return true
    }
    fun jump(by: Int) {
        val channel = rows.getOrNull(grid.row) ?: return
        val t = System.currentTimeMillis()
        val to = guideJump(grid.windowStart, by, floorSlot(t), firstStart(channel), lastStart)
        shift(to, if (to == floorSlot(t)) t else to)
    }

    var armed by remember { mutableStateOf(false) }
    fun onKey(e: KeyEvent): Boolean {
        val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
        if (ok) {
            // OK acts on release, so holding it can open the channel menu instead. A release whose
            // press was somewhere else (the group list) isn't ours.
            if (e.type == KeyEventType.KeyUp) { if (armed) { armed = false; select() } }
            else if (e.nativeKeyEvent.repeatCount == 0) armed = true
            else if (armed) {
                armed = false
                rows.getOrNull(grid.row)?.let { ch ->
                    onMenu(ch, guideEvenings(System.currentTimeMillis(), until).map { (name, at) -> name to { shift(floorSlot(at), at) } })
                }
            }
            return true
        }
        if (e.type != KeyEventType.KeyDown) return false
        e.key.digit()?.let { d -> noChannel = ""; if (digits.length < 4) digits += d; return true }
        when (e.key) {
            Key.DirectionUp -> grid.goTo(grid.row - 1, rows.size)
            Key.DirectionDown -> grid.goTo(grid.row + 1, rows.size)
            Key.DirectionLeft -> return sideways(-1)
            Key.DirectionRight -> return sideways(1)
            // A screenful at a time, like a set-top box's page keys.
            Key.ChannelUp, Key.PageUp -> grid.goTo(grid.row - grid.page, rows.size, first = (grid.row - grid.page).coerceAtLeast(0))
            Key.ChannelDown, Key.PageDown -> (grid.row + grid.page).coerceAtMost(rows.lastIndex).let { grid.goTo(it, rows.size, first = it) }
            Key.MediaFastForward -> jump(1)
            Key.MediaRewind -> jump(-1)
            // Jump back to what's on now, from wherever in time the grid has been scrolled to.
            Key.MediaPlayPause, Key.MediaPlay -> toNow()
            else -> return false
        }
        return true
    }

    // Screen readers hear what the highlight is on; the drawn rows have nothing for them.
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val spoken by remember {
        derivedStateOf {
            val ch = rows.getOrNull(grid.row)
            val p = ch?.let(grid::at)
            if (ch == null) "" else listOfNotNull(ch.displayName, p?.title ?: "No guide data", p?.let { time.format(Date(it.start)) }).joinToString(", ")
        }
    }

    Box(modifier) {
        Column(
            Modifier.fillMaxSize()
                .focusRequester(focus)
                .onFocusChanged { grid.focused = it.isFocused; if (!it.isFocused) armed = false }
                .onKeyEvent(::onKey)
                .focusable()
                .semantics { contentDescription = spoken; liveRegion = LiveRegionMode.Polite },
        ) {
            DetailPanel(grid, { rows }, now, reminded, miniShowing, detailAlpha)
            TimeRuler(grid, now, comfortable, slide)
            val measurer = rememberTextMeasurer(0)
            val style = if (comfortable) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall
            val labels = remember(measurer, style) { Labels(measurer, style) }
            val numbers = MaterialTheme.typography.labelMedium.let { remember(measurer, it) { Labels(measurer, it) } }
            val marks = Marks(rememberVectorPainter(FerryIcons.Star), rememberVectorPainter(FerryIcons.Bell), rememberVectorPainter(FerryIcons.Replay))
                .let { m -> remember(m.star, m.bell, m.replay) { m } }
            // Titles take longest of all in a new row, so those of the next screenful each way are measured
            // before they're wanted, somewhere that doesn't hold up the picture.
            val rowsNow by rememberUpdatedState(now)
            LaunchedEffect(labels, channels) {
                snapshotFlow { Triple(listState.firstVisibleItemIndex, grid.windowStart, grid.programmes) }.collectLatest { (first, start, programmes) ->
                    val near = (first until first + 2 * grid.page) + (first - grid.page until first)
                    withContext(Dispatchers.Default) {
                        for (i in near) {
                            val ch = channels.getOrNull(i) ?: continue
                            ensureActive()
                            for (l in labelled(programmes[ch.epgKey].orEmpty(), start, rowsNow)) {
                                labels.of(l.text, l.weight)
                                if (l.block.programmes.size > 1) l.block.programmes.forEach { p -> labels.of(p.title, if (p.start <= rowsNow && p.stop > rowsNow) 1 else 0) }
                            }
                            numbers.of("${ch.shownNumber}")
                        }
                    }
                }
            }
            // Fill the rest of the screen; the last row may be partly visible.
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().onSizeChanged { grid.viewPx = it.height },
                state = listState,
                userScrollEnabled = false,
                contentPadding = PaddingValues(bottom = with(LocalDensity.current) { grid.tail.toDp() }),
            ) {
                itemsIndexed(channels, key = { _, ch -> ch.id }) { index, channel ->
                    GridRow(grid, index, channel, now, rowHeight, comfortable, reminded, labels, numbers, marks, slide)
                }
            }
        }
        NumberBox(digits, noChannel, Modifier.align(Alignment.BottomEnd).padding(16.dp))
    }
}

@Composable
private fun DetailPanel(
    grid: GridState, channels: () -> List<ChannelEntity>, now: Long, reminded: Set<String>, miniShowing: Boolean, alpha: () -> Float,
) {
    val graph = LocalContext.current.graph
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val day = remember { SimpleDateFormat("EEE d MMM", Locale.getDefault()) }
    // A frame behind the highlight, so a press only has to draw that, and this next.
    var shown by remember { mutableStateOf<Pair<ChannelEntity, ProgrammeEntity?>?>(null) }
    LaunchedEffect(Unit) {
        snapshotFlow { if (grid.focused) channels().getOrNull(grid.row)?.takeIf { it.epgKey in grid.programmes }?.let { it to grid.at(it) } else null }
            .collectLatest { if (it != null) { withFrameNanos { }; shown = it } }
    }
    // Keep clear of the corner mini player while a stream is playing; tall enough that the
    // time ruler below starts under it.
    Column(
        Modifier.graphicsLayer { this.alpha = alpha() }.fillMaxWidth().height(92.dp)
            .padding(start = 4.dp, bottom = 6.dp, end = if (miniShowing) MINI_CLEARANCE else 0.dp)
    ) {
        val (channel, p) = shown ?: return@Column
        val live = p != null && p.start <= now && p.stop > now
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                p?.title ?: channel.displayName,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(12.dp))
            when {
                live -> Tag("Live", FerryColors.Live, dot = true)
                p != null && p.stop <= now && graph.player.canCatchUp(channel, p, now) -> Tag("Catch-up", FerryColors.Sea)
                p != null && p.start > now && "${channel.epgKey}@${p.start}" in reminded -> Tag("Reminder set", FerryColors.Sea)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 3.dp)) {
            val bits = buildList {
                if (p != null) {
                    val dayText = if (floorDay(p.start) == floorDay(now)) "Today" else day.format(Date(p.start))
                    add("$dayText ${time.format(Date(p.start))}–${time.format(Date(p.stop))}")
                }
                if (live && p != null) add("${((p.stop - now) / 60_000).coerceAtLeast(1)} min left")
                add(channel.displayName)
                if (channel.streamCount > 1) add("${channel.streamCount} streams")
                if (p != null && p.start > now && "${channel.epgKey}@${p.start}" !in reminded) add("OK to set a reminder")
                if (p != null && p.stop <= now && !graph.player.canCatchUp(channel, p, now)) add("No catch-up")
            }
            if (channel.favourite) {
                androidx.tv.material3.Icon(FerryIcons.Star, null, tint = FerryColors.Text, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
            }
            // The same elapsed bar the live cell carries in the grid.
            if (live && p != null) {
                ProgressLine((now - p.start).toFloat() / (p.stop - p.start).coerceAtLeast(1), Modifier.width(96.dp))
                Spacer(Modifier.width(10.dp))
            }
            Text(bits.joinToString("  ·  "), color = FerryColors.Muted, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = TABULAR),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            p?.description ?: if (p == null) "No guide data for this channel" else "",
            color = FerryColors.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 3.dp),
        )
    }
}

private fun floorDay(t: Long): Long {
    val z = java.time.ZoneId.systemDefault()
    return java.time.Instant.ofEpochMilli(t).atZone(z).toLocalDate().toEpochDay()
}

private val PILL_WIDTH: Dp = 64.dp

/**
 * The half-hour marks, with the current time as a gold pill sitting on the ruler. Nothing is
 * drawn over the grid: the pill's tick and the tinted part of each live cell line up instead.
 */
@Composable
private fun TimeRuler(grid: GridState, now: Long, comfortable: Boolean, slide: () -> Float) {
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val dayFormat = remember { SimpleDateFormat("EEE d MMM", Locale.getDefault()) }
    val measurer = rememberTextMeasurer(24)
    val style = MaterialTheme.typography.labelMedium
    Row(Modifier.fillMaxWidth().height(26.dp)) {
        Box(Modifier.width(channelCol(comfortable)).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
            val label = if (floorDay(grid.windowStart) == floorDay(now)) "Today" else dayFormat.format(Date(grid.windowStart))
            Text(label.uppercase(), color = FerryColors.Muted, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(start = 2.dp))
        }
        Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
            Box(
                Modifier.fillMaxSize().graphicsLayer { translationX = slide() * size.width }.drawWithCache {
                    val start = grid.windowStart
                    val perMs = size.width / WINDOW_MS
                    val nowShowing = now >= start && now < start + WINDOW_MS
                    // A mark the pill would sit on is left out; the pill says the time itself.
                    val marks = (-1..4).map { start + it * SLOT_MS }
                        .filterNot { nowShowing && it > now - 15 * 60_000L && it < now + 7 * 60_000L }
                        .map { it to measurer.measure(time.format(Date(it)), style, softWrap = false, maxLines = 1) }
                    onDrawBehind {
                        marks.forEach { (t, l) -> drawText(l, FerryColors.Muted, Offset(perMs * (t - start) + 6.dp.toPx(), (size.height - l.size.height) / 2)) }
                    }
                }
            )
            Box(
                Modifier.fillMaxSize().drawWithCache {
                    val start = grid.windowStart
                    val l = if (now >= start && now < start + WINDOW_MS) measurer.measure(time.format(Date(now)), style, softWrap = false, maxLines = 1) else null
                    // Wider for a 12-hour clock.
                    val pill = maxOf(PILL_WIDTH.toPx(), (l?.size?.width ?: 0) + 14.dp.toPx())
                    onDrawBehind {
                        if (l == null) return@onDrawBehind
                        val x = size.width / WINDOW_MS * (now - start)
                        val left = (x - pill / 2).coerceIn(0f, size.width - pill)
                        val h = 19.dp.toPx()
                        drawRoundRect(FerryColors.Gold, Offset(left, 0f), Size(pill, h), CornerRadius(h / 2))
                        drawRect(FerryColors.Gold, Offset(left + pill / 2 - 1.dp.toPx(), h), Size(2.dp.toPx(), size.height - h))
                        drawText(l, FerryColors.Deep, Offset(left + (pill - l.size.width) / 2, (h - l.size.height) / 2))
                    }
                }
            )
        }
    }
}

/** One channel: its number, logo (or name) and star, then its programmes. Everything but the logo is drawn. */
@Composable
private fun GridRow(
    grid: GridState, index: Int, channel: ChannelEntity, now: Long, rowHeight: Dp, comfortable: Boolean, reminded: Set<String>,
    labels: Labels, numbers: Labels, marks: Marks,
    /** How far the timeline is from its resting place while the window slides (fraction of its width). */
    slide: () -> Float,
) {
    // Only the row left and the row reached see this change.
    val here by remember(index) { derivedStateOf { grid.focused && grid.row == index } }
    // Null until they've been read, when the row stays bare: it isn't known yet that there's nothing to show.
    val programmes by remember(channel.epgKey) { derivedStateOf { grid.programmes[channel.epgKey] } }
    var logoFailed by remember(channel.logo) { mutableStateOf(false) }
    val hasLogo = channel.logo != null && !logoFailed
    Row(Modifier.fillMaxWidth().height(rowHeight).padding(vertical = 2.dp)) {
        Box(
            Modifier.width(channelCol(comfortable)).fillMaxHeight().drawWithCache {
                val number = numbers.of("${channel.shownNumber}")
                val name = if (hasLogo) null else channel.displayName
                val plain = name?.let { labels.of(it, 1) }
                val strong = name?.let { labels.of(it, 2) }
                val star = 12.dp.toPx()
                val right = size.width - 8.dp.toPx() - if (channel.favourite) star + 6.dp.toPx() else 0f
                onDrawBehind {
                    val ink = if (here) FerryColors.Text else FerryColors.Muted
                    drawText(number, ink, Offset(0f, (size.height - number.size.height) / 2))
                    val text = if (here) strong else plain
                    if (text != null) faded(text, ink, 38.dp.toPx(), right, FerryColors.Deep)
                    if (channel.favourite) mark(marks.star, size.width - 8.dp.toPx() - star, star, FerryColors.Muted)
                }
            },
            contentAlignment = Alignment.CenterStart,
        ) {
            if (hasLogo) Box(
                Modifier.padding(start = 38.dp).size(if (comfortable) 92.dp else 76.dp, if (comfortable) 34.dp else 26.dp)
                    .clip(RoundedCornerShape(6.dp)).background(if (here) FerryColors.FocusFill else FerryColors.Raised),
                contentAlignment = Alignment.Center,
            ) {
                AsyncImage(
                    model = channel.logo, contentDescription = null,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                    onError = { logoFailed = true },
                )
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
            Box(
                Modifier.fillMaxSize().graphicsLayer { translationX = slide() * size.width }
                    .drawWithCache { cells(grid, channel, programmes, now, reminded, labels, marks) }
            )
            // In a layer of its own: a press draws this again in two rows, and none of their cells.
            Box(
                Modifier.fillMaxSize().graphicsLayer { translationX = slide() * size.width }
                    .drawWithCache { highlight(grid, channel, programmes, now, reminded, labels, marks) { here } }
            )
        }
    }
}

/** A cell as it will be drawn: worked out when the row or the window changes, not on every draw. */
private class Cell(val left: Float, val width: Float, val fill: Color, val elapsed: Float, val ink: Color, val icon: VectorPainter?, val label: TextLayoutResult?, val ticks: List<Float>)

/** Where times fall across a row, shared by its cells and the highlight over them. */
private class Scale(scope: CacheDrawScope, val start: Long) {
    val perMs = scope.size.width / WINDOW_MS
    val gap = with(scope) { CELL_GAP.toPx() }
    val pad = with(scope) { CELL_PAD.toPx() }
    val round = CornerRadius(with(scope) { 6.dp.toPx() })
    fun x(t: Long) = perMs * (t.coerceIn(start - SLOT_MS, start + WINDOW_MS + SLOT_MS) - start)
}

private fun Marks.of(p: ProgrammeEntity, channel: ChannelEntity, now: Long, reminded: Set<String>) = when {
    "${channel.epgKey}@${p.start}" in reminded -> bell
    p.stop <= now && channel.archiveDays > 0 && p.start > now - channel.archiveDays * DAY_MS -> replay
    else -> null
}

private fun CacheDrawScope.cells(
    grid: GridState, channel: ChannelEntity, programmes: List<ProgrammeEntity>?, now: Long, reminded: Set<String>, labels: Labels, marks: Marks,
): DrawResult {
    if (programmes == null) return onDrawBehind { }
    val at = Scale(this, grid.windowStart)
    val cells = labelled(programmes, at.start, now).map { l ->
        val b = l.block
        val left = at.x(b.start)
        val width = (at.x(b.stop) - left - at.gap).coerceAtLeast(at.gap)
        val room = left + width - maxOf(left, 0f) > 40.dp.toPx()
        Cell(
            left, width,
            fill = if (l.past) FerryColors.CellPast else if (l.on) FerryColors.CellLive else FerryColors.Navy,
            elapsed = if (l.on) (at.perMs * (now - at.start) - left).coerceIn(0f, width) else 0f,
            ink = if (l.past) FerryColors.Dim else FerryColors.Text,
            icon = if (b.programmes.size == 1) marks.of(b.programmes[0], channel, now, reminded)
            else marks.bell.takeIf { b.programmes.any { p -> marks.of(p, channel, now, reminded) === marks.bell } },
            label = if (room) labels.of(l.text, l.weight) else null,
            ticks = b.programmes.drop(1).map { at.x(it.start) },
        )
    }
    return onDrawBehind {
        // No listings: an empty outlined track, not a cell full of "No guide data".
        if (cells.isEmpty()) {
            drawRoundRect(FerryColors.Line, Offset(0.5.dp.toPx(), 0.5.dp.toPx()), Size(size.width - at.gap - 1.dp.toPx(), size.height - 1.dp.toPx()), at.round, Stroke(1.dp.toPx()))
        }
        for (c in cells) {
            drawRoundRect(c.fill, Offset(c.left, 0f), Size(c.width, size.height), at.round)
            // What has already aired of the programme that's on: its right edge is "now".
            if (c.elapsed > 0f) clipRect(right = c.left + c.elapsed) { drawRoundRect(FerryColors.CellElapsed, Offset(c.left, 0f), Size(c.width, size.height), at.round) }
            for (t in c.ticks) drawRect(FerryColors.Deep, Offset(t - at.gap / 2, size.height - 6.dp.toPx()), Size(1.5.dp.toPx(), 6.dp.toPx()))
            title(c.label, c.icon, marks, c.ink, maxOf(c.left, 0f) + at.pad, c.left + c.width - at.pad / 2, if (c.elapsed >= c.width - at.pad) FerryColors.CellElapsed else c.fill)
        }
    }
}

/** The highlight, over the cells of the row it's on. [here]: whether that's this row. */
private fun CacheDrawScope.highlight(
    grid: GridState, channel: ChannelEntity, programmes: List<ProgrammeEntity>?, now: Long, reminded: Set<String>, labels: Labels, marks: Marks, here: () -> Boolean,
): DrawResult {
    if (programmes == null) return onDrawBehind { }
    val at = Scale(this, grid.windowStart)
    return onDrawBehind {
        if (!here()) return@onDrawBehind
        val p = programmeAt(programmes, grid.time, at.start, at.start + WINDOW_MS)
        if (p == null) { outlined(0f, size.width - at.gap, at.round); return@onDrawBehind }
        val live = p.start <= now && p.stop > now
        val icon = marks.of(p, channel, now, reminded)
        val label = labels.of(p.title, if (live) 1 else 0)
        var left = maxOf(at.x(p.start), 0f)
        var right = minOf(at.x(p.stop), size.width) - at.gap
        // A short one opens out over its neighbours, so what's highlighted can always be read.
        if (p.stop - p.start < READABLE_MS) {
            val wide = label.size.width + 2 * at.pad + if (icon != null) 18.dp.toPx() else 0f
            if (right - left < wide) right = left + wide
            if (right > size.width - at.gap) { left = (left - (right - size.width + at.gap)).coerceAtLeast(0f); right = size.width - at.gap }
        }
        outlined(left, right - left, at.round)
        val done = if (live && p.stop - p.start >= READABLE_MS) (at.perMs * (now - at.start)).coerceIn(left, right) else left
        val edge = 2.dp.toPx()
        if (done > left + edge) clipRect(left + edge, edge, minOf(done, right - edge), size.height - edge) {
            drawRoundRect(FerryColors.CellElapsedFocused, Offset(left, 0f), Size(right - left, size.height), at.round)
        }
        if (right - left > 24.dp.toPx()) title(label, icon, marks, FerryColors.Text, left + at.pad, right - at.pad / 2, if (done >= right - at.pad) FerryColors.CellElapsedFocused else FerryColors.FocusFill)
    }
}

/** The highlight: filled, with a gold edge. */
private fun DrawScope.outlined(left: Float, width: Float, round: CornerRadius) {
    drawRoundRect(FerryColors.FocusFill, Offset(left, 0f), Size(width, size.height), round)
    val w = 2.dp.toPx()
    drawRoundRect(FerryColors.Gold, Offset(left + w / 2, w / 2), Size(width - w, size.height - w), round, Stroke(w))
}

private fun DrawScope.title(label: TextLayoutResult?, icon: VectorPainter?, marks: Marks, ink: Color, left: Float, right: Float, over: Color) {
    if (label == null) return
    var x = left
    if (icon != null) {
        val s = 13.dp.toPx()
        mark(icon, x, s, if (icon === marks.bell) FerryColors.Sea else FerryColors.Muted)
        x += s + 5.dp.toPx()
    }
    faded(label, ink, x, right, over)
}

/** [text] from [left], fading into [over] (what it is drawn on) if it would run past [right]. */
private fun DrawScope.faded(text: TextLayoutResult, ink: Color, left: Float, right: Float, over: Color) {
    if (right <= left) return
    val y = (size.height - text.size.height) / 2
    if (left + text.size.width <= right) { drawText(text, ink, Offset(left, y)); return }
    clipRect(left, 0f, right, size.height) { drawText(text, ink, Offset(left, y)) }
    val fade = minOf(FADE.toPx(), right - left)
    drawRect(Brush.horizontalGradient(listOf(over.copy(alpha = 0f), over), right - fade, right), Offset(right - fade, 3.dp.toPx()), Size(fade, size.height - 6.dp.toPx()))
}
