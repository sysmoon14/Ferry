package dev.sysmoon.ferry.server

import dev.sysmoon.ferry.AppGraph
import dev.sysmoon.ferry.GuideJobs
import dev.sysmoon.ferry.Logs
import dev.sysmoon.ferry.data.BbcIplayer
import dev.sysmoon.ferry.data.ChannelChoice
import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.ChannelPrefs
import dev.sysmoon.ferry.data.ChannelRepository
import dev.sysmoon.ferry.data.MqttConfig
import dev.sysmoon.ferry.data.SourceEntity
import dev.sysmoon.ferry.data.SourceType
import dev.sysmoon.ferry.data.streamKey
import dev.sysmoon.ferry.data.streamOf
import dev.sysmoon.ferry.needsLogin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Everything needed to set up another Ferry the same way: playlists (with logins), options, Sky
 * layout, group visibility, My teams, and per-channel favourites / hidden / order / picked streams.
 * Device identity, pairing and the guide data itself are left out — the other box downloads its own guide.
 */
@Serializable
data class FerryExport(
    val ferryExport: Int = 1,
    /** False when playlist logins and the MQTT password were left out. */
    val includesPasswords: Boolean = true,
    val exportedAt: Long = 0,
    val from: String = "",
    val sources: List<ExportSource> = emptyList(),
    val settings: ExportSettings = ExportSettings(),
    val channels: List<ExportChannel> = emptyList(),
    /** Streams picked by hand. Null in files from before these were included: leave them alone. */
    val picks: List<ExportPick>? = null,
    /** What had to go because it is, or may carry, a login ("My provider: playlist link"). */
    val leftOut: List<String> = emptyList(),
)

@Serializable
data class ExportSource(
    /** This source's id on the exporting device; channels and Sky picks refer to it. */
    val ref: Long,
    val name: String,
    val type: SourceType,
    val url: String,
    val username: String? = null,
    val password: String? = null,
    val epgUrl: String? = null,
    val refreshHours: Int = 12,
)

@Serializable
data class ExportSettings(
    val hiddenGroups: List<String> = emptyList(),
    val mergeDuplicates: Boolean = true,
    val skyLayout: Boolean = false,
    val skyRegion: Int = 45,
    val skyExtraGroups: List<String> = emptyList(),
    /** Sky number → stream key ("<source ref>:x<stream id>"). */
    val skyOverrides: Map<String, String> = emptyMap(),
    val backupEpgUrls: List<String> = emptyList(),
    val resumeLastChannel: Boolean = true,
    val mqtt: MqttConfig? = null,
    // Null in files from before these were included: leave this box's own alone.
    val myTeams: List<String>? = null,
    val competitions: List<String>? = null,
    val sportsGuides: Boolean? = null,
    val idleStopHours: Int? = null,
    val guideComfortable: Boolean? = null,
    val goalAlerts: Boolean? = null,
)

@Serializable
data class ExportChannel(
    val source: Long,
    val name: String,
    val tvgId: String? = null,
    val streamUrl: String,
    val favourite: Boolean = false,
    val hidden: Boolean = false,
    val sortOrder: Int = Int.MAX_VALUE,
    /** Which of the playlist's channels with this name and guide ID it is, counting from 1. */
    val nth: Int = 1,
    /** False: hidden or shown because its group is, not by hand. */
    val own: Boolean = true,
    /** Set, with no name, for a channel its playlist doesn't have just now: its id on the box the file is from. */
    val id: String? = null,
)

/** A channel, in terms another box can find it by: ids are made from the source's own number, which differs. */
@Serializable
data class ExportRef(val source: Long, val name: String, val tvgId: String? = null, val nth: Int = 1, val id: String? = null)

/** [stream] is played first for [channel]. */
@Serializable
data class ExportPick(val channel: ExportRef, val stream: ExportRef)

@Serializable
data class ImportResult(
    val sources: Int, val channels: Int, val removedSources: Int,
    /** Playlists being downloaded; the others only had their choices changed. */
    val reloading: Int = 0,
    /** Playlists that can't load until their link or login is entered here. */
    val needLogin: List<String> = emptyList(),
)

/** The setup kept from before an import, for "Undo last import". [from]: where the import came from. */
@Serializable
data class UndoDto(val available: Boolean, val at: Long = 0, val from: String = "", val sources: Int = 0)

@Serializable
private data class BeforeImport(val at: Long, val from: String, val export: FerryExport)

object Backup {
    private const val TAG = "Backup"
    private const val KEPT = "before-import.json"
    private const val LOGINS_LEFT_OUT = 2
    private const val FEEDS = "backup guide links"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Mutex()

    /** [secrets]: include logins, and the links that carry them (a Ferry that follows this one needs them). */
    suspend fun export(g: AppGraph, secrets: Boolean): FerryExport {
        val s = g.settings
        val hiddenGroups = s.hiddenGroups()
        val choices = g.db.channels().allChoices()
        val named = choices.map { it.channelId }.distinct().chunked(500).flatMap { g.db.channels().byIds(it) }.associateBy { it.id }
        val channels = choices.map { exported(it, named[it.channelId], hiddenGroups) }
        val pins = s.pinnedStreams()
        val pinned = (pins.keys + pins.values).distinct().chunked(500).flatMap { g.db.channels().byIds(it) }
            .associate { it.id to ExportRef(it.sourceId, it.name, it.tvgId, nth(it.id)) }
        val all = FerryExport(
            exportedAt = System.currentTimeMillis(),
            from = s.deviceName(),
            sources = g.db.sources().all().map {
                ExportSource(it.id, it.name, it.type, it.url, it.username, it.password, it.epgUrl, it.refreshHours)
            },
            settings = ExportSettings(
                hiddenGroups = hiddenGroups.sorted(),
                mergeDuplicates = s.mergeDuplicates(),
                skyLayout = s.skyLayout(),
                skyRegion = s.skyRegion(),
                skyExtraGroups = s.skyExtraGroups().sorted(),
                skyOverrides = s.skyOverrides().mapKeys { it.key.toString() },
                backupEpgUrls = s.backupEpgUrls(),
                resumeLastChannel = s.resumeLastChannel(),
                mqtt = s.mqtt(),
                myTeams = s.myTeams.first().sorted(),
                competitions = s.competitions().sorted(),
                sportsGuides = s.sportsGuides(),
                idleStopHours = s.idleStopHours(),
                guideComfortable = s.guideComfortable.first(),
                goalAlerts = s.goalAlerts.first(),
            ),
            channels = channels,
            picks = pins.map { (row, stream) -> ExportPick(pinned[row] ?: ExportRef(0, "", id = row), pinned[stream] ?: ExportRef(0, "", id = stream)) }
                .sortedBy { "${it.channel.source}|${it.channel.name}|${it.channel.tvgId}|${it.channel.nth}|${it.channel.id}" },
        )
        return if (secrets) all else withoutLogins(all)
    }

    /** One stored choice, about [channel], or about one its playlist doesn't have just now: that one is told by its stream. */
    internal fun exported(c: ChannelChoice, channel: ChannelEntity?, hiddenGroups: Set<String>) = ExportChannel(
        source = c.sourceId, name = channel?.name.orEmpty(), tvgId = channel?.tvgId,
        streamUrl = if (channel?.streamKey == c.streamKey) channel.streamUrl else streamOf(c.streamKey),
        favourite = c.favourite, hidden = c.hidden ?: (channel?.groupTitle != null && channel.groupTitle in hiddenGroups),
        sortOrder = c.sortOrder, nth = nth(c.channelId), own = c.hidden != null, id = c.channelId.takeIf { channel == null },
    )

    // ---------- Leaving logins out

    /** [e] with no login in it anywhere, links that may carry one included. [FerryExport.leftOut] says what went. */
    internal fun withoutLogins(e: FerryExport): FerryExport {
        val leftOut = ArrayList<String>()
        val sources = e.sources.map { src ->
            var url = src.url
            if (src.type == SourceType.XTREAM) url = serverOnly(url)
            else if (src.type == SourceType.M3U && carriesLogin(url)) { url = ""; leftOut += "${src.name}: playlist link" }
            val guide = src.epgUrl?.takeIf { it.isNotBlank() }
            val guideLogin = guide != null && carriesLogin(guide)
            if (guideLogin) leftOut += "${src.name}: guide link"
            if (!src.username.isNullOrEmpty()) leftOut += "${src.name}: username and password"
            src.copy(url = url, username = null, password = null, epgUrl = guide.takeIf { !guideLogin })
        }
        val feeds = e.settings.backupEpgUrls.filterNot(::carriesLogin)
        if (feeds.size < e.settings.backupEpgUrls.size) leftOut += FEEDS
        // These name a stream by its number, or by its whole address when it has none.
        val overrides = e.settings.skyOverrides.filterValues { STREAM_NUMBER.matches(it) || BbcIplayer.isBbc(it.substringAfter(':')) }
        if (overrides.size < e.settings.skyOverrides.size) leftOut += "Sky channels picked from a link playlist"
        val mqtt = e.settings.mqtt
        if (mqtt != null && (mqtt.username.isNotEmpty() || mqtt.password.isNotEmpty())) leftOut += "MQTT username and password"
        return e.copy(
            // An older Ferry would take a source without its link for a different one and delete its own:
            // a version it doesn't know makes it refuse the file instead.
            ferryExport = LOGINS_LEFT_OUT,
            includesPasswords = false,
            sources = sources,
            settings = e.settings.copy(
                backupEpgUrls = feeds,
                mqtt = mqtt?.copy(username = "", password = ""),
                skyOverrides = overrides,
            ),
            channels = e.channels.map { it.copy(name = safeName(it.name), streamUrl = safeStreamUrl(it.streamUrl)) },
            picks = e.picks?.map { p -> p.copy(channel = p.channel.copy(name = safeName(p.channel.name)), stream = p.stream.copy(name = safeName(p.stream.name))) },
            leftOut = leftOut,
        )
    }

    /** Older versions called a channel with no name by its address. */
    private fun safeName(name: String) = name.takeUnless { "://" in it }.orEmpty()

    private val STREAM_NUMBER = Regex("""\d+:x\d+""")
    private val LIVE_STREAM = Regex("""/live/[^/]+/[^/]+/(\d+)(?![^/.?])""")

    /**
     * A stream's address with no login in it: its number, which is all [dev.sysmoon.ferry.data.streamKey]
     * needs to find it again, or nothing (it is then found by name and guide ID).
     */
    internal fun safeStreamUrl(url: String): String = when {
        BbcIplayer.isBbc(url) -> url
        else -> LIVE_STREAM.find(url)?.let { "/live/-/-/${it.groupValues[1]}" }.orEmpty()
    }

    /** Lists and guides published for everyone, whatever their paths look like. */
    private val PUBLIC_HOSTS = setOf("epgshare01.online", "raw.githubusercontent.com", "iptv-org.github.io", "i.mjh.nz")

    /**
     * True unless a link is plainly to a file anyone could fetch: "server/guide.xml.gz", or one inside
     * a folder with an everyday name. A login can sit in the query, in front of the host or anywhere in
     * the path, so any doubt leaves the link out: that is said on the page and easily put right, and a
     * login that has been passed on is not.
     */
    internal fun carriesLogin(url: String): Boolean {
        val rest = url.trim().substringAfter("://")
        val host = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if ('?' in rest || '#' in rest || '@' in host) return true
        if (host.lowercase() in PUBLIC_HOSTS) return false
        val path = rest.substringAfter('/', "").split('/').filter { it.isNotEmpty() }
        if (path.isEmpty()) return false
        return path.size > 2 || (path.size == 2 && path[0].lowercase() !in FOLDERS) || !FILE.containsMatchIn(path.last()) || path.any(::looksRandom)
    }
    private val FOLDERS = setOf("m3u", "epg", "xmltv", "guide", "guides", "playlist", "playlists", "iptv", "tv", "lists", "files", "output")
    private val FILE = Regex("""\.(m3u8?|xml|gz|xz|zip)$""", RegexOption.IGNORE_CASE)

    /** Letters and numbers in a jumble, or very long: a key rather than a name. "epg_uk1" and "guide" are names. */
    private fun looksRandom(part: String): Boolean = part.split('.', '-', '_', '=', '%').any { word ->
        word.length >= 14 || (word.length >= 6 && word.any(Char::isDigit) && !NAME_AND_NUMBER.matches(word))
    }
    private val NAME_AND_NUMBER = Regex("""[A-Za-z]+\d{1,2}""")

    private fun serverOnly(url: String): String {
        val rest = url.substringAfter("://").substringBefore('?').substringBefore('#')
        val server = url.substringBefore("://", "http") + "://" + rest.substringBefore('/').substringAfterLast('@')
        val whole = server + "/" + rest.substringAfter('/', "")
        return if (carriesLogin(whole)) server else whole.trimEnd('/')
    }

    // ---------- Making this box match a setup

    /** What an import does to the playlists. [ids]: the export's number for a source → the one here. */
    internal class Plan(
        val ids: Map<Long, SourceEntity>,
        val add: List<Pair<Long, SourceEntity>>,
        val remove: List<SourceEntity>,
        /** Already here, but the provider has to be asked again. */
        val reload: Set<Long>,
    )

    /**
     * Pairs the playlists of [e] with the [existing] ones: the same server and login, or, where those
     * were left out of the file (or that box doesn't have them either), the same name, or the only
     * one of its kind on both sides.
     */
    internal fun plan(existing: List<SourceEntity>, e: FerryExport, mergeChanged: Boolean): Plan {
        val left = existing.toMutableList()
        val found = HashMap<Long, SourceEntity>()
        fun take(src: ExportSource, match: SourceEntity?) { if (match != null) { found[src.ref] = match; left.remove(match) } }
        fun sameUrl(a: SourceEntity, b: ExportSource) = a.url.trimEnd('/') == b.url.trimEnd('/')
        for (src in e.sources) take(src, left.firstOrNull {
            it.type == src.type && src.url.isNotBlank() && sameUrl(it, src) && it.username.orEmpty() == src.username.orEmpty()
        })
        val open = { e.sources.filter { it.ref !in found } }
        for (src in open().filter { withoutLogin(e, it) }) take(src, left.firstOrNull { it.type == src.type && it.name.equals(src.name, ignoreCase = true) && fits(it, src) })
        for (src in open().filter { withoutLogin(e, it) }) if (open().count { it.type == src.type } == 1) take(src, left.singleOrNull { it.type == src.type && fits(it, src) })
        val ids = found.mapValues { (ref, old) -> e.sources.first { it.ref == ref }.let { updated(old, it, logins = !withoutLogin(e, it)) } }
        return Plan(
            ids = ids,
            add = e.sources.filter { it.ref !in found }.map { src ->
                val new = SourceEntity(
                    name = src.name, type = src.type, url = src.url, username = src.username,
                    password = src.password, epgUrl = src.epgUrl, refreshHours = src.refreshHours,
                )
                src.ref to if (new.needsLogin) new.copy(lastError = "Press Edit and enter its link or login (left out of the backup)") else new
            },
            remove = left,
            reload = ids.filter { (ref, new) -> mergeChanged || loadsDifferently(found.getValue(ref), new) }.values.map { it.id }.toSet(),
        )
    }

    /** Nobody has entered this one's login on the other box, or the file leaves them all out. Either way the one here stays. */
    private fun withoutLogin(e: FerryExport, src: ExportSource) = !e.includesPasswords || when (src.type) {
        SourceType.M3U -> src.url.isBlank()
        SourceType.XTREAM -> src.url.isBlank() || src.username.isNullOrBlank()
        SourceType.BBC -> false
    }

    /** A file without logins says nothing about this one's link, or says the same. */
    private fun fits(old: SourceEntity, src: ExportSource) = (src.username.isNullOrEmpty() || src.username == old.username) &&
        (src.url.isBlank() || (src.type == SourceType.XTREAM && serverOnly(old.url).trimEnd('/') == src.url.trimEnd('/')))

    private fun updated(old: SourceEntity, src: ExportSource, logins: Boolean) = old.copy(
        name = src.name, refreshHours = src.refreshHours,
        password = src.password ?: old.password,
        // Without logins, no guide link may only mean that it had to be left out.
        epgUrl = if (logins) src.epgUrl else src.epgUrl ?: old.epgUrl,
    )

    /** The provider would be asked for something else: a new name or refresh time isn't that. */
    internal fun loadsDifferently(a: SourceEntity, b: SourceEntity) =
        a.type != b.type || a.url != b.url || a.username.orEmpty() != b.username.orEmpty() ||
            a.password.orEmpty() != b.password.orEmpty() || a.epgUrl.orEmpty() != b.epgUrl.orEmpty()

    /** "<id>-2" is the playlist's second channel with that name and guide ID. */
    private fun nth(channelId: String) = channelId.substringAfter('-', "1").toIntOrNull() ?: 1
    private fun idOf(source: Long, tvgId: String?, name: String, nth: Int) =
        ChannelRepository.channelId(source, tvgId, name).let { if (nth > 1) "$it-$nth" else it }

    /** The choices for each source here, from the export's numbering ([ids]) to this box's. */
    internal fun prefs(e: FerryExport, ids: Map<Long, Long>): Map<Long, List<ChannelPrefs>> {
        val byRef = e.channels.groupBy { it.source }
        return ids.entries.associate { (ref, id) -> id to choices(id, byRef[ref].orEmpty()) }
    }
    private fun choices(id: Long, channels: List<ExportChannel>) =
        channels.map { ChannelPrefs(it.id ?: idOf(id, it.tvgId, it.name, it.nth), it.favourite, it.hidden.takeIf { _ -> it.own }, it.sortOrder, it.streamUrl) }

    internal fun pins(picks: List<ExportPick>, ids: Map<Long, Long>): Map<String, String> {
        fun id(r: ExportRef) = r.id ?: ids[r.source]?.let { idOf(it, r.tvgId, r.name, r.nth) }
        return picks.mapNotNull { p -> (id(p.channel) ?: return@mapNotNull null) to (id(p.stream) ?: return@mapNotNull null) }.toMap()
    }

    /**
     * Makes this device match [e]. Playlists already here are kept, and only downloaded again if the
     * provider has to be asked for something else: favourites and the like are applied where they are.
     * Somebody asked for it, so new playlists download straight away.
     */
    suspend fun import(g: AppGraph, e: FerryExport): ImportResult = lock.withLock {
        requireUsable(g, e)
        keep(g, e.from)
        adopt(g, e, pressed = true)
    }

    /**
     * Keep in sync picking up a change: downloads wait until nothing is playing. False, and nothing
     * changes, if this box is no longer [following]: that can stop (or an import be undone) while
     * the other box's setup is on its way.
     */
    suspend fun follow(g: AppGraph, e: FerryExport, following: suspend () -> Boolean): Boolean = lock.withLock {
        if (!following()) return@withLock false
        requireUsable(g, e)
        if (!file(g, KEPT).exists()) keep(g, e.from)
        adopt(g, e, pressed = false)
        true
    }

    private suspend fun requireUsable(g: AppGraph, e: FerryExport) {
        require(e.ferryExport in 1..LOGINS_LEFT_OUT) { "Unsupported export version ${e.ferryExport}" }
        val here = g.db.sources().all().size
        require(e.sources.isNotEmpty() || here == 0) { "That setup has no playlists, so it would remove ${if (here == 1) "the one" else "all $here"} on this box. Nothing was changed" }
    }

    private suspend fun adopt(g: AppGraph, e: FerryExport, pressed: Boolean): ImportResult {
        val s = g.settings
        val existing = g.db.sources().all()
        val plan = plan(existing, e, mergeChanged = e.settings.mergeDuplicates != s.mergeDuplicates())
        val ids = HashMap<Long, Long>()
        plan.ids.forEach { (ref, new) ->
            if (new !in existing) g.db.sources().update(new)
            ids[ref] = new.id
        }
        plan.add.forEach { (ref, new) -> ids[ref] = g.repository.addSource(new) }
        plan.remove.forEach { g.repository.deleteSource(it.id) }

        val groupsChanged = e.settings.hiddenGroups.toSet() != s.hiddenGroups()
        val guide = listOf(s.skyLayout(), s.skyRegion(), s.skyOverrides())
        val feeds = listOf(s.backupEpgUrls(), s.sportsGuides())
        with(e.settings) {
            s.setHiddenGroups(hiddenGroups.toSet())
            s.setMergeDuplicates(mergeDuplicates)
            s.setSky(skyLayout, skyRegion, skyExtraGroups.toSet())
            s.setSkyOverrides(skyOverrides.mapNotNull { (n, key) ->
                val number = n.toIntOrNull() ?: return@mapNotNull null
                val newId = ids[key.substringBefore(':').toLongOrNull()] ?: return@mapNotNull null
                number to "$newId:${key.substringAfter(':')}"
            }.toMap())
            s.setBackupEpgUrls(if (FEEDS in e.leftOut) (backupEpgUrls + s.backupEpgUrls().filter(::carriesLogin)).distinct() else backupEpgUrls)
            s.setResumeLastChannel(resumeLastChannel)
            // An export without passwords keeps the MQTT login already here.
            mqtt?.let { new ->
                val old = s.mqtt()
                s.setMqtt(new.copy(username = new.username.ifEmpty { if (e.includesPasswords) "" else old.username }, password = new.password.ifEmpty { old.password }))
            }
            myTeams?.let { s.setMyTeams(it.toSet()) }
            competitions?.let { s.setCompetitions(it.toSet()) }
            sportsGuides?.let { s.setSportsGuides(it) }
            idleStopHours?.let { s.setIdleStopHours(it) }
            guideComfortable?.let { s.setGuideComfortable(it) }
            goalAlerts?.let { s.setGoalAlerts(it) }
        }
        e.picks?.let { s.setPinnedStreams(pins(it, ids)) }

        val sources = g.db.sources().all()
        val empty = sources.filter { it.lastRefreshed == 0L }.map { it.id }.toSet() // nothing downloaded yet
        val reload = sources.filter { !it.needsLogin && (it.id in plan.reload || it.id in empty) }.map { it.id }.toSet()
        // Kept for a playlist that hasn't loaded yet too, however long that takes.
        prefs(e, ids).forEach { (id, prefs) -> g.repository.applyPrefsNow(id, prefs) }

        val skyChanged = groupsChanged || guide != listOf(s.skyLayout(), s.skyRegion(), s.skyOverrides())
        g.guideWork.later(
            GuideJobs(
                sources = if (pressed) emptySet() else reload,
                sky = skyChanged || plan.remove.isNotEmpty(),
                gaps = skyChanged || feeds != listOf(s.backupEpgUrls(), s.sportsGuides()),
            )
        )
        if (pressed) g.guideWork.start(GuideJobs(sources = reload))
        Logs.i(TAG, "Setup from ${e.from}: ${ids.size} playlists, ${reload.size} to download, ${plan.remove.size} removed")
        return ImportResult(
            sources = ids.size, channels = e.channels.size, removedSources = plan.remove.size,
            reloading = reload.size, needLogin = sources.filter { it.needsLogin }.map { it.name },
        )
    }

    // ---------- Undo

    private fun file(g: AppGraph, name: String) = File(g.context.filesDir, name)

    /**
     * Keeps this box's setup as it is now, before one [from] elsewhere takes its place. Logins
     * included: it stays in Ferry's own storage, like the database it came from.
     */
    suspend fun keep(g: AppGraph, from: String) {
        val now = BeforeImport(System.currentTimeMillis(), from, export(g, secrets = true))
        withContext(Dispatchers.IO) {
            val part = file(g, "$KEPT.part")
            part.writeText(json.encodeToString(BeforeImport.serializer(), now))
            check(part.renameTo(file(g, KEPT))) { "Couldn't keep a copy of this box's setup first, so nothing was changed" }
        }
    }

    private suspend fun kept(g: AppGraph): BeforeImport? = withContext(Dispatchers.IO) {
        file(g, KEPT).takeIf { it.exists() }?.let { f -> runCatching { json.decodeFromString(BeforeImport.serializer(), f.readText()) }.getOrNull() }
    }

    suspend fun undoable(g: AppGraph): UndoDto =
        kept(g)?.let { UndoDto(true, it.at, it.from, it.export.sources.size) } ?: UndoDto(false)

    /** Puts back the setup from before the last import, and stops following another Ferry: its next check would undo the undoing. */
    suspend fun undo(g: AppGraph): ImportResult {
        g.sync.stop()
        return lock.withLock {
            val before = kept(g) ?: throw NotFound("There is no import to undo")
            adopt(g, before.export, pressed = true).also { withContext(Dispatchers.IO) { file(g, KEPT).delete() } }
        }
    }
}
