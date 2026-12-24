@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.sysmoon.ferry.ui

import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.ListItem
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import dev.sysmoon.ferry.Logs
import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.ProgrammeEntity
import dev.sysmoon.ferry.data.displayName
import dev.sysmoon.ferry.data.epgKey
import dev.sysmoon.ferry.data.shownNumber
import dev.sysmoon.ferry.graph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The headings results come under, in the order they're shown: whatever arrives later joins at the end, so the list never moves under the highlight. */
internal enum class Kind(val label: String, val most: Int) {
    CHANNEL("Channels", 20), NOW("On now", 40), LATER("Coming up", 60), PAST("Catch-up", 40),
    /** A stream from the provider list: plays that stream only. */
    RAW("Provider lists", 100),
}

/** One result, with everything its row says already worked out. */
internal data class Hit(
    val key: String, val kind: Kind, val channel: ChannelEntity, val programme: ProgrammeEntity?,
    val title: String, val line: String, val number: String,
)

/** What was found for [words]: they may already have been typed over. */
internal data class Results(val words: String, val hits: List<Hit>)

/**
 * What Search was last asked and what it found. Kept by MainActivity, so Back from something that
 * was played comes back to the same results, on the same row.
 */
class SearchState {
    var query by mutableStateOf("")
        private set
    internal var raw by mutableStateOf(false)
    internal var results by mutableStateOf(Results("", emptyList()))
    internal var searching by mutableStateOf(false)
    /** Something couldn't be read, so an empty list doesn't mean there's nothing to find. */
    internal var failed by mutableStateOf(false)
    /** The words are final (said, picked, or sent with the keyboard's Search key): the highlight goes to the results when they come. */
    internal var finished by mutableStateOf(false)
    /** Picked from the recent searches, which stay up until the results replace them. */
    internal var picked by mutableStateOf(false)
    /** Goes up to ask the same thing again. */
    internal var again by mutableIntStateOf(0)
    /** The row that was opened last, and the one the highlight was on last. */
    internal var opened by mutableStateOf<String?>(null)
    internal var at: String? = null
    internal var searchedAt = 0L
    internal var list = LazyListState()

    internal fun type(words: String) { query = words; finished = false; picked = false; opened = null }
    internal fun ask(words: String, recent: Boolean = false) { type(words); finished = true; picked = recent }

    /** Opened from the menu: a new search, not the last one. */
    fun clear() {
        type(""); raw = false; results = Results("", emptyList()); searching = false; failed = false; at = null
        list = LazyListState()
    }
}

/**
 * Search channels and programmes (catch-up, on now, and coming up). OK on a channel or a
 * programme that's on plays it, on a past one plays catch-up, on a future one offers a reminder.
 * Results are grouped under headings; before anything is typed the screen offers recent searches.
 * The microphone button (or the remote's search key) takes the query by voice where the TV can.
 * "Provider lists" adds every matching stream as the provider lists it (backups and hidden
 * channels too), each playing on its own with no fallback.
 */
@Composable
fun SearchScreen(state: SearchState, active: Boolean, onOpenPlayer: () -> Unit) {
    val graph = LocalContext.current.graph
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var fieldFocused by remember { mutableStateOf(false) }
    var listFocused by remember { mutableStateOf(false) }
    val field = remember { FocusRequester() }
    // The first result (or recent search), and the one that was opened last.
    val firstRow = remember { FocusRequester() }
    val openedRow = remember { FocusRequester() }
    val playing = graph.player.state.collectAsState()
    val miniShowing by remember { derivedStateOf { playing.value.channel != null } }
    val reminders by graph.reminders.reminders.collectAsState()
    val reminded = remember(reminders) { reminders.mapTo(HashSet()) { it.key } }
    val recent by remember { graph.settings.recentSearches }.collectAsState(initial = emptyList())
    // A short confirmation in the hint line ("Reminder set for 21:00").
    var flash by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(flash) { if (flash != null) { delay(3_500); flash = null } }
    // The programme someone is choosing a reminder for.
    var asking by remember { mutableStateOf<Hit?>(null) }

    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        graph.awaitingResult = false
        val said = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!said.isNullOrBlank()) state.ask(said)
    }
    fun speak() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Programme or channel name")
        graph.awaitingResult = true
        runCatching { voice.launch(intent) }.onFailure {
            graph.awaitingResult = false
            flash = "Voice search isn't available on this TV"
        }
    }

    val words = state.query.trim()
    val typed = words.length >= 2
    val results = state.results
    val hits = results.hits
    val current = results.words == words

    // Opened: the box and the keyboard. Back from something that was played: the row it came from.
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        if (state.opened != null && openedRow.requestWhenReady()) {
            // Gone for a while: what was on then may have finished since.
            if (System.currentTimeMillis() - state.searchedAt > STALE_MS) state.again++
            return@LaunchedEffect
        }
        if (field.requestWhenReady() && state.query.isEmpty()) keyboard?.show()
    }

    LaunchedEffect(words, state.raw, state.again) {
        if (!typed) { state.results = Results("", emptyList()); state.searching = false; state.failed = false; return@LaunchedEffect }
        // The same words again (Provider lists switched on, or the list was old): what's up stays
        // until all of it can be replaced at once.
        val same = state.results.let { it.words == words && it.hits.isNotEmpty() }
        state.searching = true
        state.failed = false
        fun show(list: List<Hit>) {
            if (!same && state.results.words != words) state.list.requestScrollToItem(0)
            val lost = same && listFocused && list.none { it.key == state.at }
            state.results = Results(words, list)
            if (lost) state.finished = true // the highlighted row has gone: on to the first
        }
        try {
            // Someone is still typing: wait for a pause. What the last words found stays up meanwhile.
            if (!same && !state.finished) delay(TYPING_MS)
            val found = search(graph, words, state.raw)
            if (same) show(found.last()) else found.collect { show(it) }
            state.searchedAt = System.currentTimeMillis()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w("Search", "Search failed", e)
            state.failed = true
            if (state.results.words != words) state.results = Results(words, emptyList())
        }
        state.searching = false
    }
    // The words are final: on to the results as soon as there are any, or back to the box if there aren't.
    LaunchedEffect(state.finished, results, state.searching, state.failed) {
        if (!state.finished || !active) return@LaunchedEffect
        when {
            !typed -> state.finished = false
            !current -> Unit
            hits.isNotEmpty() -> { firstRow.requestWhenReady(); state.finished = false }
            !state.searching -> { if (!fieldFocused) field.requestWhenReady(); state.finished = false }
        }
    }

    Column(
        Modifier.fillMaxSize().background(FerryColors.Deep).padding(horizontal = 56.dp, vertical = 40.dp)
            .onPreviewKeyEvent { e ->
                // The remote's search / microphone key: say it instead of typing it.
                if (e.key == Key.Search || e.key == Key.VoiceAssist) {
                    if (e.type == KeyEventType.KeyUp) speak()
                    true
                } else false
            }
            // Under the player this stays as it was, but the highlight can't wander into it.
            .focusProperties { enter = { if (active) FocusRequester.Default else FocusRequester.Cancel } }
            .focusGroup()
    ) {
        ScreenTitle("Search", FerryIcons.Search)
        Spacer(Modifier.height(18.dp))
        // Clear of the small player, which sits over this corner.
        Row(Modifier.fillMaxWidth().padding(end = if (miniShowing) MINI_CLEARANCE else 0.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                    .background(if (fieldFocused) FerryColors.FocusFill else FerryColors.Navy)
                    .border(2.dp, if (fieldFocused) FerryColors.Gold else FerryColors.Line, RoundedCornerShape(14.dp))
                    .padding(horizontal = 18.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.tv.material3.Icon(FerryIcons.Search, null, tint = if (fieldFocused) FerryColors.Gold else FerryColors.Muted, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Box(Modifier.weight(1f)) {
                    if (state.query.isEmpty()) Text("Programme or channel name", color = FerryColors.Muted, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BasicTextField(
                        value = state.query,
                        onValueChange = { if (it != state.query) state.type(it) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = FerryColors.Text, fontSize = 19.sp),
                        cursorBrush = SolidColor(FerryColors.Gold),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {
                            keyboard?.hide()
                            if (state.failed) state.again++
                            state.finished = true
                        }),
                        modifier = Modifier.fillMaxWidth().focusRequester(field).onFocusChanged { fieldFocused = it.isFocused }
                            // The text box only lets Down out for a real remote's D-pad, not for a
                            // phone app or anything else that sends the key: take it here for all of them.
                            .onPreviewKeyEvent { e ->
                                if (e.key != Key.DirectionDown) return@onPreviewKeyEvent false
                                if (e.type == KeyEventType.KeyDown) {
                                    if (typed && !current) state.finished = true else focusManager.moveFocus(FocusDirection.Down)
                                }
                                true
                            },
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Button(onClick = { speak() }, colors = ferryButtonColors()) {
                androidx.tv.material3.Icon(FerryIcons.Mic, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Speak", maxLines = 1)
            }
            Spacer(Modifier.width(12.dp))
            Button(onClick = { state.raw = !state.raw }, colors = ferryButtonColors()) {
                androidx.tv.material3.Icon(if (state.raw) FerryIcons.Check else FerryIcons.Layers, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Provider lists", maxLines = 1)
            }
        }
        Spacer(Modifier.height(12.dp))
        Hint(
            flash ?: when {
                !typed -> "Type at least two letters, or press Speak"
                !current || (state.searching && hits.isEmpty()) -> "Searching…"
                state.failed && hits.isNotEmpty() -> "${hits.size} results   ·   some of the guide couldn't be searched"
                state.failed -> "Couldn't search just now"
                hits.isEmpty() -> "Nothing found"
                state.searching -> "${hits.size} results so far"
                else -> "${hits.size} results   ·   OK  watch, catch up or set a reminder"
            },
            color = if (flash != null) FerryColors.Sea else FerryColors.Muted,
            icon = if (flash?.startsWith("Reminder") == true) FerryIcons.Bell else null,
        )
        Spacer(Modifier.height(10.dp))

        when {
            // Nothing typed yet: recent searches, or what Search can do.
            recent.isNotEmpty() && (!typed || (state.picked && !current)) -> LazyColumn(
                Modifier.weight(1f).focusRestorer(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp),
            ) {
                item(key = "recent") { SectionLabel("Recent searches") }
                itemsIndexed(recent, key = { _, q -> "r$q" }) { i, q ->
                    ListItem(
                        selected = false,
                        onClick = { keyboard?.hide(); state.ask(q, recent = true) },
                        modifier = if (i == 0) Modifier.focusRequester(firstRow) else Modifier,
                        colors = ferryListItemColors(), border = ferryListItemBorder(), shape = ferryListItemShape(), scale = ferryListItemScale(),
                        leadingContent = { androidx.tv.material3.Icon(FerryIcons.History, null, modifier = Modifier.size(20.dp)) },
                        headlineContent = { Text(q, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall) },
                    )
                }
            }
            !typed -> EmptyMessage(
                FerryIcons.Search, "Find a programme or a channel",
                "Search covers what's on now, what's coming up, and the last week of catch-up.",
                Modifier.weight(1f).fillMaxWidth(),
            )
            hits.isNotEmpty() -> ResultList(state, hits, reminded, firstRow, openedRow, Modifier.weight(1f).onFocusChanged { listFocused = it.hasFocus }) { hit ->
                val t = System.currentTimeMillis()
                val ch = hit.channel
                val p = hit.programme
                state.opened = hit.key
                scope.launch { graph.settings.pushRecentSearch(state.query) }
                when {
                    hit.kind == Kind.RAW -> { graph.player.startExact(ch); onOpenPlayer() }
                    p == null || (p.start <= t && p.stop > t) -> { graph.player.start(ch); onOpenPlayer() }
                    p.start > t -> asking = hit
                    graph.player.canCatchUp(ch, p, t) -> { graph.player.startCatchUp(ch, p); onOpenPlayer() }
                    // It was on when it was found.
                    else -> flash = "That has finished, and this channel has no catch-up"
                }
            }
            !current || state.searching -> SkeletonRows(5, Modifier.weight(1f))
            state.failed -> Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                EmptyMessage(FerryIcons.Warning, "Couldn't search just now", "Ferry couldn't read its channels and guide. They may be being updated.")
                Spacer(Modifier.height(16.dp))
                Button(onClick = { state.again++; state.finished = true }, colors = ferryButtonColors()) { Text("Try again") }
            }
            else -> EmptyMessage(
                FerryIcons.Search, "Nothing found",
                if (state.raw) "Nothing in your channels or the provider lists matches “$words”."
                else "No channel or programme matches “$words”. Hidden channels aren't searched; turn on Provider lists to search every stream.",
                Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
    asking?.let { hit ->
        ReminderDialog(hit.channel, hit.programme ?: return@let) { said -> asking = null; if (said != null) flash = said }
    }
}

@Composable
private fun ResultList(
    state: SearchState, hits: List<Hit>, reminded: Set<String>, firstRow: FocusRequester, openedRow: FocusRequester,
    modifier: Modifier, onPick: (Hit) -> Unit,
) {
    val sections = remember(hits) { hits.groupBy { it.kind }.toSortedMap() }
    val first = hits.first().key
    LazyColumn(
        modifier.focusRestorer(),
        state = state.list,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp),
    ) {
        sections.forEach { (kind, list) ->
            item(key = "h$kind", contentType = "heading") { SectionLabel("${kind.label}  ·  ${list.size}") }
            items(list, key = { it.key }, contentType = { "result" }) { h ->
                val ch = h.channel
                ListItem(
                    selected = false,
                    onClick = { onPick(h) },
                    modifier = Modifier.onFocusChanged { if (it.isFocused) state.at = h.key }
                        .then(if (h.key == first) Modifier.focusRequester(firstRow) else Modifier)
                        .then(if (h.key == state.opened) Modifier.focusRequester(openedRow) else Modifier),
                    colors = ferryListItemColors(),
                    border = ferryListItemBorder(),
                    shape = ferryListItemShape(),
                    scale = ferryListItemScale(),
                    leadingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(h.number, color = FerryColors.Muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(44.dp), maxLines = 1)
                            LogoChip(ch.logo, ch.name, width = 58.dp, height = 36.dp)
                        }
                    },
                    headlineContent = { Text(h.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall) },
                    supportingContent = {
                        Text(h.line, color = FerryColors.Muted, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = TABULAR), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    trailingContent = when (kind) {
                        Kind.CHANNEL -> null
                        Kind.NOW -> ({ Tag("Live", FerryColors.Live, dot = true) })
                        Kind.PAST -> ({ Tag("Catch-up", FerryColors.Sea, filled = false) })
                        Kind.LATER -> if (h.programme?.let { "${ch.epgKey}@${it.start}" } in reminded) ({ Tag("Reminder set", FerryColors.Sea) })
                            else ({ Tag("Later", FerryColors.Muted, filled = false) })
                        Kind.RAW -> when {
                            ch.primaryId != null -> ({ Tag("Backup", FerryColors.Muted, filled = false) })
                            ch.hidden -> ({ Tag("Hidden", FerryColors.Muted, filled = false) })
                            else -> null
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text.uppercase(), color = FerryColors.Muted, style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp, start = 12.dp))
}

/** How long typing has to pause before it's searched for. */
private const val TYPING_MS = 250L
/** Results older than this are looked for again on coming back to them. */
private const val STALE_MS = 10 * 60_000L

/** [q] with SQLite's LIKE wildcards taken literally, so "100%" isn't "100 and anything". */
internal fun likeText(q: String): String = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

/** On now (the latest to start first), then coming up soonest first, then the most recently shown; so many of each. */
internal fun rankProgrammes(programmes: List<ProgrammeEntity>, now: Long): List<Pair<Kind, ProgrammeEntity>> {
    fun kind(p: ProgrammeEntity) = when { p.stop <= now -> Kind.PAST; p.start > now -> Kind.LATER; else -> Kind.NOW }
    val by = programmes.groupBy(::kind)
    return listOf(Kind.NOW, Kind.LATER, Kind.PAST).flatMap { kind ->
        by[kind].orEmpty().sortedBy { if (kind == Kind.LATER) it.start else -it.start }.take(kind.most).map { kind to it }
    }
}

/**
 * Everything matching [words], growing: channels first (they take no time), then what's on and
 * coming up, then catch-up, then the provider lists. Nothing is sent before there's something to
 * show, except at the very end.
 */
private fun search(graph: dev.sysmoon.ferry.AppGraph, words: String, raw: Boolean): Flow<List<Hit>> = flow {
    val now = System.currentTimeMillis()
    val time = DateFormat.getTimeInstance(DateFormat.SHORT)
    val day = SimpleDateFormat("EEE d MMM", Locale.getDefault())
    val zone = java.time.ZoneId.systemDefault()
    val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    var hits = graph.db.channels().searchVisible(words, Kind.CHANNEL.most).map {
        Hit("c${it.id}", Kind.CHANNEL, it, null, it.displayName, "Channel" + (it.groupTitle?.let { g -> "  ·  $g" } ?: ""), "${it.shownNumber}")
    }
    if (hits.isNotEmpty()) emit(hits)

    suspend fun programmes(list: List<ProgrammeEntity>): List<Hit> {
        // Two rows can share a guide: the one that would come first in the guide speaks for it.
        val byKey = list.map { it.channelKey }.distinct().chunked(400)
            .flatMap { graph.db.channels().visibleByEpgKeys(it) }
            .groupBy { it.epgKey }
            .mapValues { (_, rows) -> rows.minWith(compareBy({ it.skyNumber == null }, { it.skyNumber ?: 0 }, { it.position })) }
        // Past programmes only when they can actually be watched again.
        val watchable = list.filter { p -> byKey[p.channelKey]?.let { p.stop > now || graph.player.canCatchUp(it, p, now) } == true }
        return rankProgrammes(watchable, now).map { (kind, p) ->
            val ch = byKey.getValue(p.channelKey)
            val date = java.time.Instant.ofEpochMilli(p.start).atZone(zone).toLocalDate()
            val on = if (date == today) "Today" else day.format(Date(p.start))
            Hit("p${ch.id}@${p.start}", kind, ch, p, p.title, "$on ${time.format(Date(p.start))}–${time.format(Date(p.stop))}  ·  ${ch.displayName}", "${ch.shownNumber}")
        }
    }
    val like = likeText(words)
    hits = hits + programmes(graph.db.programmes().search(like, now, 200))
    if (hits.isNotEmpty()) emit(hits)
    hits = hits + programmes(graph.db.programmes().searchPast(like, now - 7 * 86_400_000L, now, 120))
    if (raw) {
        if (hits.isNotEmpty()) emit(hits)
        hits = hits + graph.db.channels().searchAll(words, Kind.RAW.most).map {
            val line = listOfNotNull("Provider stream", graph.repository.providerList.groupOf(it), dev.sysmoon.ferry.data.StreamQuality.parse(it.name).label)
            Hit("x${it.id}", Kind.RAW, it, null, it.name, line.joinToString("  ·  "), it.number?.toString().orEmpty())
        }
    }
    emit(hits)
}.flowOn(Dispatchers.Default)
