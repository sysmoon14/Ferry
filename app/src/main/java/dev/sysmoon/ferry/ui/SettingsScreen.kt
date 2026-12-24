package dev.sysmoon.ferry.ui

import android.graphics.Bitmap
import android.graphics.Color as AColor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.ListItem
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import dev.sysmoon.ferry.FerryService
import dev.sysmoon.ferry.GuideWork
import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.Competition
import dev.sysmoon.ferry.data.Reminder
import dev.sysmoon.ferry.data.ReminderRule
import dev.sysmoon.ferry.data.Settings
import dev.sysmoon.ferry.graph
import dev.sysmoon.ferry.net.Network
import dev.sysmoon.ferry.update.UpdateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.heightIn
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/**
 * Settings: a short list of things you can do from the TV, and the pairing card for everything
 * else (sources, groups, Sky layout, MQTT… all live on the phone/web page).
 */
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val graph = LocalContext.current.graph
    val scope = rememberCoroutineScope()
    val pin by graph.settings.pin.collectAsState(initial = null)
    // Creates the PIN if this screen is reached before the service has (first launch race).
    LaunchedEffect(Unit) { graph.settings.pin() }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.requestWhenReady() }
    val name by graph.settings.deviceName.collectAsState(initial = "")
    val sources by graph.db.sources().observeAll().collectAsState(initial = emptyList())
    val update by graph.updater.state.collectAsState()
    val ip = remember { Network.localIpv4() }
    val base = ip?.let { "http://$it:${FerryService.PORT}" }
    // QR carries the PIN so scanning pairs in one step; the URL alone still asks for it.
    // Drawn off the main thread: it's a quarter of a million dots, and this screen used to wait for it.
    val qr by produceState<ImageBitmap?>(null, base, pin) {
        value = if (base == null || pin == null) null else withContext(Dispatchers.Default) { qrBitmap("$base/?pin=$pin").asImageBitmap() }
    }
    // Short confirmation under the row that was just used.
    var flash by remember { mutableStateOf<Pair<String, String>?>(null) }
    LaunchedEffect(flash) { if (flash != null) { delay(3_000); flash = null } }
    fun note(row: String, text: String) { flash = row to text }
    val comfortable by remember { graph.settings.guideComfortable }.collectAsState(initial = false)
    val goalAlerts by remember { graph.settings.goalAlerts }.collectAsState(initial = false)
    val noTeams by remember { graph.settings.myTeams.map { it.isEmpty() } }.collectAsState(initial = false)
    val hidden by remember { graph.db.channels().observeHiddenChannels().catch { emit(emptyList()) } }.collectAsState(initial = emptyList())
    val resume by remember { graph.settings.resumesLastChannel }.collectAsState(initial = true)
    val idleHours by remember { graph.settings.idleStopHours }.collectAsState(initial = Settings.DEFAULT_IDLE_STOP_HOURS)
    val competitionNames by remember { graph.settings.competitions }.collectAsState(initial = Competition.DEFAULT)
    val competitions = remember(competitionNames) { Competition.enabled(competitionNames) }
    val reminders by graph.reminders.reminders.collectAsState()
    val rules by graph.reminderRules.rules.collectAsState()
    // "pin" / "unpair": asked before it happens (they used to fire on one press).
    var confirm by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<SettingsDialog?>(null) }

    Row(
        Modifier.fillMaxSize().background(FerryColors.Deep).padding(horizontal = 56.dp, vertical = 40.dp),
        horizontalArrangement = Arrangement.spacedBy(56.dp),
    ) {
        Column(Modifier.weight(1f)) {
            ScreenTitle("Settings", FerryIcons.Settings)
            Spacer(Modifier.height(6.dp))
            Text(
                "$name  ·  ${sources.size} source${if (sources.size == 1) "" else "s"}  ·  ${"%,d".format(sources.sumOf { it.channelCount })} channels",
                color = FerryColors.Muted, style = MaterialTheme.typography.bodyMedium,
            )
            sources.filter { it.lastError != null }.forEach {
                Row(modifier = Modifier.padding(top = 4.dp)) {
                    Icon(FerryIcons.Warning, null, tint = FerryColors.Gold, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("${it.name}: ${it.lastError}", color = FerryColors.Gold, style = MaterialTheme.typography.bodySmall, maxLines = 6, overflow = TextOverflow.Ellipsis)
                }
            }
            if (sources.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "No playlists yet. Scan the code with your phone, then add one under Sources.",
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            Spacer(Modifier.height(18.dp))

            val available = update as? UpdateState.Available
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SettingRow(
                    icon = FerryIcons.Download,
                    title = if (available != null) "Update to Ferry ${available.release.version}" else "Check for updates",
                    detail = flash?.takeIf { it.first == "update" }?.second ?: ("Ferry ${graph.updater.installedVersion}  ·  " + updateStatus(update)),
                    highlight = available != null,
                    modifier = Modifier.focusRequester(first),
                ) {
                    if (available != null) graph.updater.install(available.release)
                    else { graph.updater.check(); note("update", "Checking GitHub for a newer release…") }
                }
                SettingRow(
                    icon = FerryIcons.Refresh,
                    title = "Refresh playlists and guide",
                    detail = flash?.takeIf { it.first == "refresh" }?.second ?: "Reload every source and its listings now",
                ) {
                    scope.launch { graph.guideWork.start(GuideWork.everything(graph.db.sources().all())) }
                    note("refresh", "Refreshing — listings update as they arrive")
                }
                SettingRow(
                    icon = FerryIcons.Bell,
                    title = "Reminders",
                    detail = remindersLine(reminders, rules),
                ) { if (reminders.isNotEmpty() || rules.isNotEmpty()) dialog = SettingsDialog.REMINDERS }
                SettingRow(
                    icon = FerryIcons.Football,
                    title = "Sports competitions",
                    detail = competitions.joinToString(", ") { it.label },
                ) { dialog = SettingsDialog.COMPETITIONS }
                SettingRow(
                    icon = FerryIcons.Football,
                    title = "Goal alerts: ${if (goalAlerts) "On" else "Off"}",
                    detail = if (noTeams) "For My teams: choose your clubs in Sports first" else "A small note when there's a goal in a My teams match you're not watching",
                ) { scope.launch { graph.settings.setGoalAlerts(!goalAlerts) } }
                SettingRow(
                    icon = FerryIcons.Play,
                    title = "Start on the last channel: ${if (resume) "On" else "Off"}",
                    detail = if (resume) "Ferry opens on what you were watching" else "Ferry opens on the guide",
                ) { scope.launch { graph.settings.setResumeLastChannel(!resume) } }
                SettingRow(
                    icon = FerryIcons.Clock,
                    title = "Ask if you're still watching",
                    detail = if (idleHours == 0) "Never" else "After ${hoursText(idleHours)} without the remote",
                ) { dialog = SettingsDialog.STILL_WATCHING }
                SettingRow(
                    icon = FerryIcons.Grid,
                    title = "Guide rows: ${if (comfortable) "Comfortable" else "Compact"}",
                    detail = if (comfortable) "Bigger rows and text, for watching from further away" else "About ten channels on screen",
                ) {
                    scope.launch { graph.settings.setGuideComfortable(!comfortable) }
                }
                SettingRow(
                    icon = FerryIcons.Hide,
                    title = "Hidden channels",
                    detail = if (hidden.isEmpty()) "None hidden one at a time" else "${hidden.size} hidden  ·  OK to bring one back",
                ) {
                    if (hidden.isNotEmpty()) dialog = SettingsDialog.HIDDEN
                }
                SettingRow(
                    icon = FerryIcons.Key,
                    title = "New pairing PIN",
                    detail = flash?.takeIf { it.first == "pin" }?.second ?: "Phones already paired stay paired",
                ) { confirm = "pin" }
                SettingRow(
                    icon = FerryIcons.LockOpen,
                    title = "Unpair everything",
                    detail = flash?.takeIf { it.first == "unpair" }?.second ?: "Phones and Home Assistant must pair again",
                ) { confirm = "unpair" }
            }
            Spacer(Modifier.height(8.dp))
            Hint("Back  guide")
        }

        // Pairing card
        Column(
            Modifier.width(380.dp).clip(RoundedCornerShape(20.dp)).background(FerryColors.Navy).padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(FerryIcons.Phone, null, tint = FerryColors.Gold, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("Set up from your phone", style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "Sources, groups, favourites, Sky layout and Home Assistant all live on Ferry's settings page.",
                color = FerryColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(14.dp))
            Box(Modifier.size(212.dp).clip(RoundedCornerShape(14.dp)).background(Color.White), contentAlignment = Alignment.Center) {
                qr?.let { Image(bitmap = it, contentDescription = "Pairing QR code", modifier = Modifier.size(200.dp)) }
                if (base == null) Text("No network", color = FerryColors.Deep)
            }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("OR OPEN", color = FerryColors.Muted, style = MaterialTheme.typography.labelSmall)
                    Text(base ?: "No network", style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = TABULAR), maxLines = 1)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("PIN", color = FerryColors.Muted, style = MaterialTheme.typography.labelSmall)
                    Text(pin?.chunked(3)?.joinToString(" ") ?: "…", style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = TABULAR), color = FerryColors.Gold)
                }
            }
        }
    }

    when (confirm) {
        "pin" -> ConfirmDialog(
            title = "Make a new pairing PIN?",
            body = "The PIN on this screen changes. Phones already paired stay paired.",
            confirm = "New PIN",
            onConfirm = {
                confirm = null
                scope.launch { graph.settings.regeneratePin() }
                note("pin", "New PIN made — it's on the card")
            },
            onDismiss = { confirm = null },
        )
        "unpair" -> ConfirmDialog(
            title = "Unpair everything?",
            body = "Every phone, Home Assistant and any Ferry that follows this one must pair again with the PIN.",
            confirm = "Unpair everything",
            onConfirm = {
                confirm = null
                scope.launch { graph.settings.revokeAllTokens() }
                note("unpair", "Done — nothing is paired with this TV now")
            },
            onDismiss = { confirm = null },
        )
    }
    val close = { dialog = null }
    when (dialog) {
        // Each closes by itself with its last row.
        SettingsDialog.HIDDEN -> if (hidden.isEmpty()) LaunchedEffect(Unit) { close() } else HiddenChannelsDialog(
            hidden,
            onShow = { ch -> scope.launch { graph.db.channels().setHidden(ch.id, false) } },
            onDismiss = close,
        )
        SettingsDialog.REMINDERS -> if (reminders.isEmpty() && rules.isEmpty()) LaunchedEffect(Unit) { close() } else RemindersDialog(reminders, rules, close)
        SettingsDialog.COMPETITIONS -> CompetitionsDialog(
            competitions.toSet(),
            onSet = { scope.launch { graph.settings.setCompetitions(it.map { c -> c.name }.toSet()) } },
            onDismiss = close,
        )
        SettingsDialog.STILL_WATCHING -> StillWatchingDialog(
            idleHours,
            onSet = { scope.launch { graph.settings.setIdleStopHours(it) }; close() },
            onDismiss = close,
        )
        null -> Unit
    }
}

private enum class SettingsDialog { HIDDEN, REMINDERS, COMPETITIONS, STILL_WATCHING }

private fun hoursText(hours: Int) = if (hours == 1) "an hour" else "$hours hours"

private fun remindersLine(reminders: List<Reminder>, rules: List<ReminderRule>): String {
    val next = reminders.minByOrNull { it.start } ?: return if (rules.isEmpty()) "None set" else "Nothing coming up yet"
    return "${reminders.size} set  ·  next ${reminderTime(next.start)}, ${next.title}"
}

/** "21:00" today, "Sat 21:00" on another day. */
private fun reminderTime(ms: Long): String {
    val zone = java.time.ZoneId.systemDefault()
    val at = java.time.Instant.ofEpochMilli(ms).atZone(zone)
    val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(ms))
    if (at.toLocalDate() == java.time.LocalDate.now(zone)) return time
    // A week off or more, the day's name alone would be this week's.
    val far = at.toLocalDate() >= java.time.LocalDate.now(zone).plusDays(7)
    return "${java.text.SimpleDateFormat(if (far) "EEE d MMM" else "EEE", java.util.Locale.getDefault()).format(java.util.Date(ms))} $time"
}

/**
 * A list where OK takes a row away, or ticks it. The highlight stays in its place: when a row
 * goes, on the one that has moved up into it.
 */
@Composable
private fun <T> ListDialog(
    eyebrow: String, icon: ImageVector, subtitle: String, hint: String,
    rows: List<T>, key: (T) -> String, start: Int = 0, onDismiss: () -> Unit,
    row: @Composable (T, Modifier) -> Unit,
) {
    val focus = remember { FocusRequester() }
    var at by remember { mutableIntStateOf(start) }
    // Settled as the list changes, before the row that's going takes the highlight with it.
    val target = remember(rows.size) { at }
    val list = rememberLazyListState((start - 2).coerceAtLeast(0))
    LaunchedEffect(rows.size) { focus.requestWhenReady() }
    FerryDialog(onDismiss = onDismiss, eyebrow = eyebrow, eyebrowIcon = icon, subtitle = subtitle, width = 640.dp) {
        Spacer(Modifier.height(12.dp))
        LazyColumn(
            Modifier.heightIn(max = 360.dp), state = list,
            verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(4.dp),
        ) {
            itemsIndexed(rows, key = { _, it -> key(it) }) { i, item ->
                row(item, Modifier.onFocusChanged { if (it.isFocused) at = i }
                    .then(if (i == target.coerceAtMost(rows.lastIndex)) Modifier.focusRequester(focus) else Modifier))
            }
        }
        Spacer(Modifier.height(8.dp))
        Hint(hint)
    }
}

@Composable
private fun DialogRow(title: String, detail: String?, modifier: Modifier, trailing: (@Composable () -> Unit)? = null, leading: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    ListItem(
        selected = false, onClick = onClick, modifier = modifier,
        colors = ferryListItemColors(), border = ferryListItemBorder(), shape = ferryListItemShape(), scale = ferryListItemScale(),
        leadingContent = leading?.let { { it() } },
        headlineContent = { Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = detail?.let { { Text(it, color = FerryColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        trailingContent = trailing,
    )
}

/** Channels hidden one at a time: OK on one brings it back. */
@Composable
private fun HiddenChannelsDialog(channels: List<ChannelEntity>, onShow: (ChannelEntity) -> Unit, onDismiss: () -> Unit) = ListDialog(
    "Hidden channels", FerryIcons.Hide, "OK brings a channel back to the guide.", "OK  show again   ·   Back  close",
    channels, key = { it.id }, onDismiss = onDismiss,
) { ch, modifier ->
    DialogRow(ch.name, ch.groupTitle, modifier, leading = { LogoChip(ch.logo, ch.name, width = 58.dp, height = 36.dp) }) { onShow(ch) }
}

/** What Ferry is going to remind about: the "every" ones first, then each that's coming up. OK cancels. */
@Composable
private fun RemindersDialog(reminders: List<Reminder>, rules: List<ReminderRule>, onDismiss: () -> Unit) {
    val graph = LocalContext.current.graph
    val rows: List<Any> = remember(reminders, rules) { rules + reminders }
    ListDialog(
        "Reminders", FerryIcons.Bell, "Ferry says two minutes before a programme, and five before a match.", "OK  cancel it   ·   Back  close",
        rows, key = { if (it is ReminderRule) "r${it.key}" else "o${(it as Reminder).key}" }, onDismiss = onDismiss,
    ) { row, modifier ->
        when (row) {
            is ReminderRule -> DialogRow(
                if (row.teams) "Every My teams match" else "Every episode of ${row.title}",
                if (row.teams) "Cancels all of them" else "${row.channelName}  ·  cancels all of them", modifier,
                leading = { Icon(if (row.teams) FerryIcons.Star else FerryIcons.Refresh, null, tint = FerryColors.Gold, modifier = Modifier.size(20.dp)) },
            ) { graph.scope.launch { graph.reminderRules.remove(row) } }
            is Reminder -> DialogRow(
                row.title, "${reminderTime(row.start)}  ·  ${row.channelName}", modifier,
                leading = { Icon(if (row.fixtureId != null) FerryIcons.Football else FerryIcons.Bell, null, modifier = Modifier.size(20.dp)) },
                trailing = if (row.rule == null) null else ({ Tag(if (row.rule == ReminderRule.TEAMS) "My teams" else "Every episode", FerryColors.Muted, filled = false) }),
            ) { graph.scope.launch { graph.reminders.cancel(row) } }
        }
    }
}

/** The competitions Sports shows. At least one stays on. */
@Composable
private fun CompetitionsDialog(saved: Set<Competition>, onSet: (Set<Competition>) -> Unit, onDismiss: () -> Unit) {
    // Kept here while it's open: two quick presses mustn't each start from what was saved before them.
    var on by remember { mutableStateOf(saved) }
    ListDialog(
        "Sports competitions", FerryIcons.Football, "The ones that are ticked have a tab in Sports, and count for My teams.", "OK  on or off   ·   Back  close",
        Competition.entries, key = { it.name }, onDismiss = onDismiss,
    ) { c, modifier ->
        val only = on.singleOrNull() == c
        Column {
            if (Competition.entries.first { it.area == c.area } == c) SectionLabel(c.area.label)
            DialogRow(c.label, if (only) "At least one has to stay on" else null, modifier, trailing = if (c in on) ({ Ticked() }) else null) {
                if (!only) { on = if (c in on) on - c else on + c; onSet(on) }
            }
        }
    }
}

@Composable
private fun StillWatchingDialog(hours: Int, onSet: (Int) -> Unit, onDismiss: () -> Unit) {
    // The same choices as on the phone page.
    val choices = listOf(0, 2, 3, 4, 6, 8, 12)
    ListDialog(
        "Still watching?", FerryIcons.Clock,
        "Ferry asks, waits a minute for any button, then stops the stream, so a TV left on all night isn't streaming to nobody.",
        "OK  choose   ·   Back  close",
        choices, key = { "$it" }, start = choices.indexOf(hours).coerceAtLeast(0), onDismiss = onDismiss,
    ) { h, modifier ->
        DialogRow(if (h == 0) "Never ask" else "After ${hoursText(h)}", null, modifier, trailing = if (h == hours) ({ Ticked() }) else null) { onSet(h) }
    }
}

@Composable
private fun Ticked() { Icon(FerryIcons.Check, "On", tint = FerryColors.Gold, modifier = Modifier.size(20.dp)) }

@Composable
private fun SettingRow(
    icon: ImageVector,
    title: String,
    detail: String,
    highlight: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    ListItem(
        selected = false,
        onClick = onClick,
        modifier = modifier,
        colors = ferryListItemColors(),
        border = ferryListItemBorder(),
        shape = ferryListItemShape(),
        scale = ferryListItemScale(),
        leadingContent = {
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(if (highlight) FerryColors.Gold else FerryColors.Raised),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, null, tint = if (highlight) FerryColors.Deep else FerryColors.Text, modifier = Modifier.size(22.dp)) }
        },
        headlineContent = { Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(detail, color = FerryColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingContent = { Icon(FerryIcons.ChevronRight, null, tint = FerryColors.Faint, modifier = Modifier.size(22.dp)) },
    )
}

private fun qrBitmap(text: String, size: Int = 512): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
    val pixels = IntArray(size * size) { i -> if (matrix[i % size, i / size]) AColor.BLACK else AColor.WHITE }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}

private fun updateStatus(s: UpdateState): String = when (s) {
    UpdateState.Idle -> "updates from GitHub releases"
    UpdateState.Checking -> "checking for updates…"
    UpdateState.UpToDate -> "up to date"
    is UpdateState.Available -> "version ${s.release.version} is available"
    is UpdateState.Downloading -> "downloading ${s.release.version}… ${s.percent}%"
    is UpdateState.Installing -> "installing ${s.release.version}…"
    is UpdateState.Failed -> "update: ${s.message}"
}
