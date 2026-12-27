package dev.sysmoon.ferry.server

import dev.sysmoon.ferry.GuideWork
import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.displayName
import dev.sysmoon.ferry.data.archiveDays
import dev.sysmoon.ferry.data.MqttConfig
import dev.sysmoon.ferry.data.ProgrammeEntity
import dev.sysmoon.ferry.data.Reminder
import dev.sysmoon.ferry.data.ProviderList
import dev.sysmoon.ferry.data.StreamQuality
import dev.sysmoon.ferry.data.SourceEntity
import dev.sysmoon.ferry.data.SourceType
import dev.sysmoon.ferry.data.epgKey
import dev.sysmoon.ferry.mqtt.MqttStatus
import dev.sysmoon.ferry.needsLogin
import dev.sysmoon.ferry.player.NowPlaying
import kotlinx.serialization.Serializable

/** [label] names the device being paired ("Ferry: Kitchen TV"); the server falls back to the User-Agent. */
@Serializable data class PairRequest(val pin: String, val label: String? = null)
@Serializable data class PairedDeviceDto(val id: String, val label: String, val pairedAt: Long, val lastUsedAt: Long, val current: Boolean)
@Serializable data class PairResponse(val token: String)
@Serializable data class ErrorDto(val error: String)
@Serializable data class OkDto(val ok: Boolean = true)

/** Credentials are write-only: reads only say whether one is set. */
@Serializable
data class SourceDto(
    val id: Long,
    val name: String,
    val type: SourceType,
    val url: String,
    val username: String?,
    val hasPassword: Boolean,
    val epgUrl: String?,
    val refreshHours: Int,
    val lastRefreshed: Long,
    val lastError: String?,
    val channelCount: Int,
    /** Being downloaded, or next in line. */
    val refreshing: Boolean = false,
    /** To be downloaded once nothing is playing. */
    val waiting: Boolean = false,
    /** Came from a backup without passwords: it can't load until its link or login is entered. */
    val needsLogin: Boolean = false,
)

fun SourceEntity.toDto(work: GuideWork? = null) = SourceDto(
    id, name, type, url, username, !password.isNullOrEmpty(), epgUrl, refreshHours, lastRefreshed, lastError, channelCount,
    refreshing = work != null && id in work.underway().sources,
    waiting = work != null && id in work.waiting().sources,
    needsLogin = needsLogin,
)

@Serializable
data class SourceInput(
    val name: String,
    val type: SourceType = SourceType.M3U,
    val url: String,
    val username: String? = null,
    /** null on update = keep existing password */
    val password: String? = null,
    val epgUrl: String? = null,
    val refreshHours: Int = 12,
)

@Serializable
data class ChannelDto(
    val id: String,
    val name: String,
    val tvgId: String?,
    val logo: String?,
    val group: String?,
    val number: Int?,
    val favourite: Boolean,
    val hidden: Boolean,
    /** Streams folded into this row (1 = no duplicates). */
    val streams: Int = 1,
    val catchupDays: Int = 0,
)

fun ChannelEntity.toDto() = ChannelDto(id, displayName, tvgId, logo, groupTitle, number, favourite, hidden, streamCount, archiveDays)

/** What a channel is showing now, and what follows. Times are epoch milliseconds. */
@Serializable data class NowDto(
    val id: String,
    val title: String,
    val start: Long,
    val stop: Long,
    val next: String? = null,
    val nextStop: Long? = null,
)

/** One thing plenty of people are probably watching. [match] names it when that's why ("Leeds v Everton"), with its [competition]. */
@Serializable data class PopularDto(val channel: ChannelDto, val now: NowDto, val match: String? = null, val competition: String? = null)

/** What one channel's [listings] say is on at [now]. Where guides overlap, the latest to start wins. */
internal fun onAir(listings: List<ProgrammeEntity>, now: Long): ProgrammeEntity? = listings.filter { it.start <= now && it.stop > now }.maxByOrNull { it.start }

/** The programme on air at [now] for each of [channels] that has one. */
internal fun nowOn(channels: List<ChannelEntity>, listings: List<ProgrammeEntity>, now: Long): List<NowDto> {
    val byKey = listings.groupBy { it.channelKey }
    return channels.mapNotNull { c ->
        val shown = byKey[c.epgKey].orEmpty()
        val on = onAir(shown, now) ?: return@mapNotNull null
        // Only what follows straight on: a gap in the guide isn't "next".
        val next = shown.filter { it.start in on.stop - 60_000..on.stop + 300_000 && it.stop > on.stop }.minByOrNull { it.start }
        NowDto(c.id, on.title, on.start, on.stop, next?.title, next?.stop)
    }
}

/** A programme coming up on a channel. [reminder]: Ferry will say when it starts. */
@Serializable data class LaterDto(val title: String, val start: Long, val stop: Long, val reminder: Boolean = false)

/** What is on at [now] and what follows, in order. Where guides overlap, only one of them is listed. */
internal fun later(listings: List<ProgrammeEntity>, reminded: Set<Long>, now: Long, most: Int): List<LaterDto> {
    val first = onAir(listings, now)
    val out = ArrayList<ProgrammeEntity>()
    if (first != null) out += first
    for (p in listings.sortedBy { it.start }) {
        if (out.size >= most) break
        if (p.start > now && p.start >= (out.lastOrNull()?.stop ?: 0) - 60_000) out += p
    }
    return out.map { LaterDto(it.title, it.start, it.stop, it.start in reminded) }
}

/** A reminder that is set, or has just come due. [fixtureId] when it is for a match rather than a channel. */
@Serializable data class ReminderDto(val channelId: String, val channel: String, val title: String, val start: Long, val stop: Long, val fixtureId: String? = null)
internal fun Reminder.toDto() = ReminderDto(channelId, channelName, title, start, stop, fixtureId)

/** One programme found by its name, on the channel it would be watched on. */
@Serializable data class FoundDto(val channel: ChannelDto, val title: String, val start: Long, val stop: Long, val reminder: Boolean = false)

/** Letters, digits and single spaces, so how a title is punctuated doesn't matter. */
private fun plainTitle(s: String): String =
    java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
        .filterNot { it == '\'' || it == '\u2019' || Character.getType(it) == Character.NON_SPACING_MARK.toInt() }
        .replace("&", " and ").replace(NOT_WORD, " ").trim()
private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

/** What to ask the database for: the words in order with anything between them, and "hells" finding "Hell's". */
internal fun titlePattern(q: String): String = java.text.Normalizer.normalize(q.lowercase(), java.text.Normalizer.Form.NFC)
    // The database only knows capitals from small letters in plain English, so any other letter may be anything.
    .filterNot { it == '\'' || it == '\u2019' }.map { if (it in 'a'..'z' || it in '0'..'9') it else if (it.isLetterOrDigit()) '_' else ' ' }.joinToString("")
    .split(' ').filter { it.isNotEmpty() && it != "and" }
    .joinToString("%") { w -> if (w.length > 3 && w.last() in "st") w.dropLast(1) + "%" + w.last() else w }

/**
 * Those of [listings] with a word starting [q]: what's on now, then the soonest, and at any one time
 * the programme called exactly that before the rest and the first channels in the guide before
 * others. The same programme at the same time on several channels is one result, on the first of
 * [channels] to have it ("EastEnders" and "EastEnders: 25/12/2026" at the same minute are the same),
 * and one that's on every day doesn't push out the rest (less so when it's the very one asked for).
 */
internal fun found(q: String, listings: List<ProgrammeEntity>, channels: List<ChannelEntity>, reminded: Set<Pair<String, Long>>, now: Long, most: Int): List<FoundDto> {
    val asked = plainTitle(q)
    val rank = HashMap<String, Int>()
    val best = HashMap<String, ChannelEntity>()
    channels.sortedWith(compareBy({ it.skyNumber == null }, { it.skyNumber ?: 0 }, { it.position })).forEachIndexed { i, c -> if (best.putIfAbsent(c.epgKey, c) == null) rank[c.epgKey] = i }
    val onNow = HashSet<String>()
    val starting = HashMap<Long, MutableList<Pair<String, String>>>()
    fun again(p: ProgrammeEntity, title: String): Boolean {
        if (p.start <= now && !onNow.add(title)) return true
        val others = starting.getOrPut(p.start) { ArrayList() }
        val main = plainTitle(p.title.substringBefore(':').substringBefore(" - "))
        return others.any { (whole, start) -> whole == title || whole == main || start == title } || !others.add(title to main)
    }
    val showings = HashMap<String, Int>()
    return listings.asSequence().filter { it.stop > now && it.channelKey in best }
        .map { it to plainTitle(it.title) }.filter { (_, title) -> " $asked" in " $title" }
        // Some guides give a film's year and some don't.
        .map { (p, title) -> p to title.replace(YEAR_AT_END, "") }
        .sortedBy { (p, _) -> rank[p.channelKey] }.filterNot { (p, title) -> again(p, title) }
        .sortedWith(compareBy({ (p, _) -> if (p.start <= now) 0L else p.start }, { (_, title) -> title != asked }))
        .filter { (_, title) -> showings.merge(title, 1, Int::plus)!! <= if (title == asked) 6 else 3 }
        .take(most).map { (p, _) -> FoundDto(best.getValue(p.channelKey).toDto(), p.title, p.start, p.stop, (p.channelKey to p.start) in reminded) }.toList()
}
private val YEAR_AT_END = Regex("(?<=.) (?:19|20)\\d\\d$")

/** Turns the reminder for the programme starting at [start] on or off. */
@Serializable data class ReminderInput(val channelId: String, val start: Long, val on: Boolean = true)

/** Cancels a reminder exactly as [ReminderDto] lists it, whether or not its programme is still in the guide. */
@Serializable data class ReminderCancel(val channelId: String, val start: Long, val fixtureId: String? = null)

@Serializable data class OptionsDto(
    val mergeDuplicates: Boolean,
    val resumeLastChannel: Boolean = true,
    val backupEpgUrls: List<String> = emptyList(),
    val sportsGuides: Boolean = true,
    val guideGaps: GuideGapsDto? = null,
    /** Hours of playback with the remote untouched before "Still watching?" (0 = never). */
    val idleStopHours: Int = 4,
    /** Competitions on the Sports screen (names from [allCompetitions]). */
    val competitions: List<String> = emptyList(),
    val allCompetitions: List<CompetitionDto> = emptyList(),
    /** The clubs on My teams (ESPN ids, as /football/teams lists them). */
    val myTeams: List<String> = emptyList(),
    /** Bigger rows in the TV guide. */
    val guideComfortable: Boolean = false,
    val goalAlerts: Boolean = false,
    /** Listings are due to be filled in once nothing is playing, or are being filled in now. */
    val guideWaiting: Boolean = false,
    val guideWorking: Boolean = false,
)
/** A club in one of the chosen competitions. */
@Serializable data class TeamDto(val id: String, val name: String, val logo: String?)
@Serializable data class CompetitionDto(val name: String, val label: String, val area: String = "")
@Serializable data class GuideGapsDto(val missing: Int, val fromSky: Int, val fromBackup: Int, val errors: List<String>, val at: Long, val fromSportsGuides: Int = 0)
/** Partial update: only the fields sent are changed. */
@Serializable data class OptionsInput(
    val mergeDuplicates: Boolean? = null,
    val resumeLastChannel: Boolean? = null,
    val backupEpgUrls: List<String>? = null,
    val sportsGuides: Boolean? = null,
    val idleStopHours: Int? = null,
    val competitions: List<String>? = null,
    val myTeams: List<String>? = null,
    val guideComfortable: Boolean? = null,
    val goalAlerts: Boolean? = null,
)

@Serializable data class SkyRegionDto(val id: Int, val name: String)
@Serializable data class SkyChannelDto(val number: Int, val title: String, val section: String)
@Serializable data class SkyStatusDto(
    val enabled: Boolean,
    val region: Int,
    val regions: List<SkyRegionDto>,
    val extraGroups: List<String>,
    val matched: Int,
    val total: Int,
    val unmatched: List<SkyChannelDto>,
    val error: String?,
    val notes: List<SkyNoteDto> = emptyList(),
    /** The layout is to be worked out again once nothing is playing, or is being worked out now. */
    val waiting: Boolean = false,
    val working: Boolean = false,
)
@Serializable data class SkyNoteDto(val number: Int, val title: String, val channel: String, val how: String)
@Serializable data class SkyOverrideInput(val number: Int, val channelId: String? = null)
@Serializable data class SkyInput(val enabled: Boolean, val region: Int, val extraGroups: List<String> = emptyList())

@Serializable data class ChannelPage(val total: Int, val items: List<ChannelDto>)
@Serializable data class ChannelPatch(val favourite: Boolean? = null, val hidden: Boolean? = null)
@Serializable data class GroupPatch(val group: String, val hidden: Boolean)
@Serializable data class GroupDto(val name: String, val count: Int, val hidden: Boolean)
@Serializable data class VisibleGroupsRequest(val visible: List<String>)
@Serializable data class OrderRequest(val ids: List<String>)

@Serializable
data class MqttDto(
    val enabled: Boolean,
    val host: String,
    val port: Int,
    val username: String,
    val hasPassword: Boolean,
    val discoveryPrefix: String,
    val baseTopic: String,
    val tls: Boolean = false,
    /** Whether Ferry is connected to the broker now, since when, and why not if it isn't. */
    val connected: Boolean = false,
    val since: Long = 0,
    val lastError: String? = null,
)

fun MqttConfig.toDto(status: MqttStatus? = null) = MqttDto(
    enabled, host, port, username, password.isNotEmpty(), discoveryPrefix, baseTopic, tls,
    connected = status?.connected == true, since = status?.since ?: 0, lastError = status?.error,
)

@Serializable
data class MqttInput(
    val enabled: Boolean,
    val host: String,
    val port: Int = 1883,
    val username: String = "",
    /** null = keep existing */
    val password: String? = null,
    val discoveryPrefix: String = "homeassistant",
    val baseTopic: String = "ferry",
    val tls: Boolean = false,
)

/** Ferry's version and what the updater is doing: [state] is idle, checking, latest, available, downloading, installing or failed. */
@Serializable data class UpdateDto(val installed: String, val latest: String?, val newer: Boolean, val state: String, val percent: Int = 0, val error: String? = null)
@Serializable data class UpdateRequest(val install: Boolean = false)

@Serializable data class TestResult(val ok: Boolean, val message: String)

@Serializable data class PlayRequest(
    val channelId: String? = null,
    val tvgId: String? = null,
    val number: Int? = null,
    val name: String? = null,
)
@Serializable data class KeyRequest(val key: String)
@Serializable data class DeviceDto(val name: String)

@Serializable
data class StatusDto(
    val deviceName: String,
    val state: String,
    val channel: ChannelDto?,
    val programme: String?,
    val programmeStart: Long?,
    val programmeEnd: Long?,
    val next: String?,
    val nextStart: Long?,
    val error: String?,
    val catchup: Boolean = false,
    /** Which of the channel's streams is playing and how many it has. */
    val stream: String? = null,
    val streams: Int = 1,
    val hdr: Boolean = false,
    /** What the player reports about the stream (null when nothing is playing). */
    val playback: PlaybackDto? = null,
    /** False when Ferry isn't on screen and Android won't let it open itself, so Play can't work. */
    val canOpen: Boolean = true,
)

@Serializable
data class PlaybackDto(
    val resolution: String?,
    val frameRate: Float,
    val bitrate: Int,
    val videoCodec: String?,
    val audioCodec: String?,
    val audioChannels: Int,
    val decoder: String?,
    val droppedFrames: Int,
    val bufferedMs: Long,
    val tunnelled: Boolean,
)

fun dev.sysmoon.ferry.player.PlayerStats.toDto() = PlaybackDto(
    resolution, frameRate, bitrate, videoCodec, audioCodec, audioChannels, decoder, droppedFrames, bufferedMs, tunnelled,
)

fun NowPlaying.toStatus(deviceName: String, stats: dev.sysmoon.ferry.player.PlayerStats? = null, canOpen: Boolean = true) = StatusDto(
    deviceName = deviceName,
    state = state.name.lowercase(),
    channel = channel?.toDto(),
    programme = now?.title,
    programmeStart = now?.start,
    programmeEnd = now?.stop,
    next = next?.title,
    nextStart = next?.start,
    error = error,
    catchup = catchup,
    stream = stream?.name,
    streams = streamCount,
    hdr = hdr,
    playback = if (channel != null) stats?.toDto() else null,
    canOpen = canOpen,
)

// ---- A channel for Harbour to play itself
/**
 * One stream to play. Or, with none, [why]: "playing" when Ferry has a stream open itself, "full" when the TV account has
 * none to spare, and "none" when nothing this channel has will do.
 */
@Serializable data class LiveDto(val id: String? = null, val url: String? = null, val agent: String? = null, val why: String? = null)
@Serializable data class LiveFailedRequest(val stream: String)

@Serializable data class BbcRegionDto(val id: String, val label: String)
@Serializable data class BbcCheckDto(val channel: String, val ok: Boolean, val service: String?, val detail: String)

// ---- Provider list (every stream as the source sends it)
@Serializable data class ProviderCategoryDto(val sourceId: Long, val source: String, val name: String?, val count: Int)

@Serializable
data class ProviderStreamDto(
    val id: String,
    val name: String,
    val tvgId: String?,
    val logo: String?,
    /** The category the source put it in. */
    val group: String?,
    val number: Int?,
    /** "1080p", "HD"… from the name, if it says. */
    val quality: String?,
    /** Folded into another channel row as one of its streams. */
    val backup: Boolean,
    val hidden: Boolean,
)

fun ProviderList.Stream.toDto() = ProviderStreamDto(
    channel.id, channel.name, channel.tvgId, channel.logo, group, channel.number,
    StreamQuality.parse(channel.name).label, channel.primaryId != null, channel.hidden,
)

@Serializable data class ProviderPlayRequest(val id: String)
