package dev.sysmoon.ferry.server

import dev.sysmoon.ferry.AppGraph
import dev.sysmoon.ferry.CommandResult
import dev.sysmoon.ferry.data.BbcIplayer
import dev.sysmoon.ferry.data.Competition
import dev.sysmoon.ferry.data.Fixture
import dev.sysmoon.ferry.data.FootballData
import dev.sysmoon.ferry.data.MatchState
import dev.sysmoon.ferry.data.MqttConfig
import dev.sysmoon.ferry.data.PopularNow
import dev.sysmoon.ferry.data.SkyLineup
import dev.sysmoon.ferry.data.SourceType
import dev.sysmoon.ferry.data.epgKey
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.parseAuthorizationHeader
import io.ktor.server.response.respond
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.time.Instant
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** A request for something that isn't there: answered with 404. */
class NotFound(message: String) : RuntimeException(message)

/** What every group of routes needs: the app graph and the helpers several of them share. */
internal class ApiContext(val g: AppGraph) {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    val background = BackgroundResults(g.scope)

    suspend fun options() = OptionsDto(
        mergeDuplicates = g.settings.mergeDuplicates(),
        resumeLastChannel = g.settings.resumeLastChannel(),
        backupEpgUrls = g.settings.backupEpgUrls(),
        sportsGuides = g.settings.sportsGuides(),
        idleStopHours = g.settings.idleStopHours(),
        competitions = g.settings.competitions().toList(),
        allCompetitions = Competition.entries.map { CompetitionDto(it.name, it.label) },
        guideGaps = g.repository.gapReport?.let { GuideGapsDto(it.missing, it.fromSky, it.fromBackup, it.errors, it.at, it.fromSportsGuides) },
    )

    suspend fun skyStatus(): SkyStatusDto {
        val report = g.repository.skyReport
        return SkyStatusDto(
            enabled = g.settings.skyLayout(),
            region = g.settings.skyRegion(),
            regions = SkyLineup.REGIONS.map { (id, name) -> SkyRegionDto(id, name) },
            extraGroups = g.settings.skyExtraGroups().toList(),
            matched = report?.matched ?: 0,
            total = report?.total ?: 0,
            unmatched = report?.unmatched.orEmpty().map { SkyChannelDto(it.number, it.title, it.section) },
            error = report?.error,
            notes = report?.notes.orEmpty().map { SkyNoteDto(it.number, it.title, it.channel, it.how) },
        )
    }

    /**
     * Programmes whose title or description contains [q], airing between [from] and [to] (epoch ms;
     * default now to +12h), with the channels that carry that guide.
     */
    suspend fun guideSearch(q: String, from: Long?, to: Long?): JsonElement {
        val now = System.currentTimeMillis()
        val start = from ?: now
        val end = to ?: (now + 12 * 3_600_000L)
        val rows = g.db.channels().allPrimaries().groupBy { it.epgKey }
        val hits = g.db.programmes().spanning(end, start, end + 12 * 3_600_000L) // start <= end AND stop >= start
            .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.description.orEmpty().lowercase().contains(q) }
            .take(300)
        return buildJsonArray {
            hits.forEach { p ->
                add(buildJsonObject {
                    put("title", JsonPrimitive(p.title))
                    put("start", JsonPrimitive(Instant.ofEpochMilli(p.start).toString()))
                    put("guide", JsonPrimitive(p.channelKey))
                    put("channels", JsonArray(rows[p.channelKey].orEmpty().take(6).map {
                        JsonPrimitive((if (it.hidden) "[hidden] " else "") + it.name + " — " + it.groupTitle)
                    }))
                })
            }
        }
    }

    /** What most people are likely to be watching at [now]: see [PopularNow]. */
    suspend fun popularNow(now: Long): List<PopularDto> {
        val dao = g.db.channels()
        val rows = (dao.favourites() + dao.skyAll().ifEmpty { dao.allPrimaries() }).filter { !it.hidden }.distinctBy { it.id }
        val big = PopularNow.channels(rows)
        val live = liveMatches(now)
        val sports = if (live.isEmpty()) emptyList() else PopularNow.sports(rows)
        val asked = (big + sports).distinctBy { it.id }
        val listings = asked.map { it.epgKey }.distinct().chunked(500).flatMap { g.db.programmes().window(it, now, now + 6 * 3_600_000L) }
        val byKey = listings.groupBy { it.channelKey }
        val on = asked.mapNotNull { c -> onAir(byKey[c.epgKey].orEmpty(), now)?.let { c.id to it } }.toMap()
        val picks = PopularNow.pick(PopularNow.matches(sports, on, live), big, on, 16)
        val shown = nowOn(picks.map { it.channel }, listings, now).associateBy { it.id }
        return picks.mapNotNull { p -> shown[p.channel.id]?.let { PopularDto(p.channel.toDto(), it, p.fixture?.title, p.fixture?.competition?.label) } }
    }

    /** Matches being played, from the scores Ferry already follows. A slow scores site is left behind: the channels matter more. */
    private suspend fun liveMatches(now: Long): List<Fixture> {
        val asking = g.scope.async {
            Competition.enabled(g.settings.competitions()).flatMap { runCatching { g.football.fixtures(it, FootballData.today(), 0) }.getOrDefault(emptyList()) }
        }
        return withTimeoutOrNull(4_000) { asking.await() }.orEmpty().filter { it.state == MatchState.LIVE && now - it.kickoff in 0..4 * 3_600_000L }
    }

    /** The streams that might show fixture [id], best first; null when there's no such fixture. */
    suspend fun candidates(id: String): JsonElement? {
        val all = Competition.enabled(g.settings.competitions()).flatMap {
            runCatching { g.football.fixtures(it, FootballData.today(), 7) }.getOrDefault(emptyList())
        }
        val f = all.firstOrNull { it.id == id } ?: return null
        val sameSlot = all.count { it.competition == f.competition && kotlin.math.abs(it.kickoff - f.kickoff) <= 30 * 60_000L }
        val found = g.matchFinder.find(f, sameSlot).last()
        return buildJsonArray {
            found.forEach { c ->
                add(buildJsonObject {
                    put("score", JsonPrimitive(c.score))
                    put("name", JsonPrimitive(c.channel.name))
                    put("group", JsonPrimitive(c.channel.groupTitle))
                    put("hidden", JsonPrimitive(c.channel.hidden))
                    put("reason", JsonPrimitive(c.reason))
                })
            }
        }
    }
}

/**
 * Slow answers computed in the background: the first request starts the work and gets nothing;
 * later requests with the same key get the result once it's ready. Results are kept for
 * [ttlMs], then dropped, so the map can't grow without limit.
 */
internal class BackgroundResults(private val scope: CoroutineScope, private val ttlMs: Long = 120_000L) {
    private class Entry(val at: Long, val value: JsonElement)
    private val done = ConcurrentHashMap<String, Entry>()
    private val running: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    fun get(key: String, work: suspend () -> JsonElement): JsonElement? {
        val now = System.currentTimeMillis()
        done.entries.removeIf { now - it.value.at > ttlMs }
        done[key]?.let { return it.value }
        if (running.add(key)) scope.launch {
            try {
                val value = runCatching { work() }
                    .getOrElse { e -> buildJsonObject { put("error", JsonPrimitive(e.message ?: e.javaClass.simpleName)) } }
                done[key] = Entry(System.currentTimeMillis(), value)
            } finally {
                running.remove(key)
            }
        }
        return null
    }
}

/** The bearer token of this call: the Authorization header, or ?token= (the WebSocket can't set headers). */
internal fun ApplicationCall.bearerToken(): String? =
    request.queryParameters["token"]
        ?: (request.parseAuthorizationHeader() as? HttpAuthHeader.Single)?.takeIf { it.authScheme.equals("Bearer", ignoreCase = true) }?.blob

/** Says what came of a play or key command. */
internal suspend fun ApplicationCall.respondTo(result: CommandResult) = when (result) {
    CommandResult.DONE -> respond(OkDto())
    CommandResult.UNKNOWN -> respond(HttpStatusCode.BadRequest, OkDto(false))
    CommandResult.BLOCKED -> respond(
        HttpStatusCode.Conflict,
        ErrorDto("Ferry isn't open on the TV and isn't allowed to open itself. Open it there, or turn on \"Display over other apps\" for Ferry in the TV's settings"),
    )
}

internal fun ApplicationCall.longParam(name: String): Long =
    parameters[name]?.toLongOrNull() ?: throw IllegalArgumentException("Bad $name")

internal fun SourceInput.validated(): SourceInput {
    require(name.isNotBlank()) { "Name is required" }
    if (type == SourceType.BBC) {
        // url carries the BBC One region; no credentials or EPG URL needed.
        val region = url.trim().takeIf { it in BbcIplayer.REGIONS } ?: BbcIplayer.DEFAULT_REGION
        return copy(name = name.trim(), url = region, username = null, password = null, epgUrl = null,
            refreshHours = refreshHours.coerceIn(1, 168))
    }
    // Trimmed first: a URL pasted with a space in front of it used to be turned away.
    val address = url.trim()
    require(address.startsWith("http://") || address.startsWith("https://")) { "URL must start with http:// or https://" }
    require(refreshHours in 1..168) { "Refresh must be 1–168 hours" }
    return copy(name = name.trim(), url = address, epgUrl = epgUrl?.trim()?.ifBlank { null })
}

internal fun MqttInput.toConfig(existingPassword: String) = MqttConfig(
    enabled = enabled,
    host = host.trim(),
    port = port,
    username = username.trim(),
    password = password ?: existingPassword,
    discoveryPrefix = discoveryPrefix.trim(),
    baseTopic = baseTopic.trim().trim('/'),
    tls = tls,
)
