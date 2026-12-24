package dev.sysmoon.ferry.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class Competition(
    val espn: String, val label: String, val short: String, val keywords: List<String>,
    /** Words in a channel's own name that make it a channel dedicated to this competition
     *  ("SuperSport Premier League", "Hub Premier 1", "V Sport Premier League"). */
    val channelWords: List<String>,
    /** On unless the user turns it off on the web page. */
    val default: Boolean = false,
) {
    PREMIER_LEAGUE("eng.1", "Premier League", "PL", listOf("premier league", "english premier", "epl"),
        listOf("premier league", "premier football", "hub premier", "optus sport", "epl"), default = true),
    CHAMPIONS_LEAGUE("uefa.champions", "Champions League", "UCL", listOf(
        "champions league", "uefa champions", "ucl", "liga de campeones", "ligue des champions",
        "liga dos campeoes", "champions league uefa", "lega dei campioni",
    ), listOf("champions league", "uefa champions"), default = true),
    EUROPA_LEAGUE("uefa.europa", "Europa League", "UEL", listOf("europa league", "uefa europa", "uel"), listOf("europa league")),
    CONFERENCE_LEAGUE("uefa.europa.conf", "Conference League", "UECL", listOf("conference league", "uefa conference", "uecl"), listOf("conference league")),
    FA_CUP("eng.fa", "FA Cup", "FAC", listOf("fa cup", "emirates fa cup"), emptyList()),
    EFL_CUP("eng.league_cup", "EFL Cup", "EFL Cup", listOf("efl cup", "carabao cup", "league cup"), emptyList()),
    CHAMPIONSHIP("eng.2", "Championship", "Champ", listOf("championship", "efl championship", "sky bet championship"), emptyList()),
    SCOTTISH_PREM("sco.1", "Scottish Premiership", "SPFL", listOf("scottish premiership", "spfl", "scottish premier"), emptyList()),
    LA_LIGA("esp.1", "La Liga", "LIGA", listOf("la liga", "laliga", "liga ea sports", "primera division"), listOf("laliga", "la liga")),
    BUNDESLIGA("ger.1", "Bundesliga", "BUND", listOf("bundesliga"), listOf("bundesliga")),
    SERIE_A("ita.1", "Serie A", "SA", listOf("serie a"), listOf("serie a")),
    LIGUE_1("fra.1", "Ligue 1", "L1", listOf("ligue 1", "ligue1"), listOf("ligue 1")),
    WC_QUALIFIERS("fifa.worldq.uefa", "World Cup qualifiers", "WCQ", listOf("world cup qualifier", "world cup qualifying", "wc qualifier", "fifa world cup qualif"), emptyList()),
    NATIONS_LEAGUE("uefa.nations", "Nations League", "UNL", listOf("nations league", "uefa nations"), emptyList()),
    ;

    /** Cups and internationals have no "league" word of their own: a guide saying just "football" won't pin them. */
    val international: Boolean get() = this == WC_QUALIFIERS || this == NATIONS_LEAGUE

    companion object {
        val DEFAULT: Set<String> = entries.filter { it.default }.map { it.name }.toSet()
        fun enabled(names: Set<String>): List<Competition> = entries.filter { it.name in names }.ifEmpty { entries.filter { it.default } }
    }
}

data class Team(val id: String, val name: String, val short: String, val abbr: String, val logo: String?) {
    /** Stable key across competitions (ESPN team ids are global). */
    val key: String get() = id
}

enum class MatchState {
    UPCOMING, LIVE, FINISHED,
    /** Postponed, abandoned or called off: there's nothing to watch or be reminded of. */
    OFF,
}

/** How a finished match was settled. */
enum class Finish { FULL_TIME, EXTRA_TIME, PENALTIES }

data class Fixture(
    val id: String,
    val competition: Competition,
    val kickoff: Long,
    val home: Team,
    val away: Team,
    val state: MatchState,
    /** "45'", "HT", "FT", or the kick-off detail; "Postponed" and the like when it's [MatchState.OFF]. */
    val detail: String,
    val homeScore: String?,
    val awayScore: String?,
    /** Broadcasters ESPN lists (mostly US networks). */
    val broadcasts: List<String>,
    val finish: Finish = Finish.FULL_TIME,
    /** The shoot-out score, when it went to penalties. */
    val homePens: String? = null,
    val awayPens: String? = null,
) {
    val title: String get() = "${home.short} v ${away.short}"

    /** On now or still to come, and going ahead: what "next match" and reminders go by. */
    fun isAhead(now: Long): Boolean = state == MatchState.LIVE || (state == MatchState.UPCOMING && kickoff + 2 * 3_600_000L > now)

    /** A word for a list: "FT", "AET", "Pens", "Off". */
    val badge: String get() = when (state) {
        MatchState.OFF -> "Off"
        else -> when (finish) { Finish.FULL_TIME -> "FT"; Finish.EXTRA_TIME -> "AET"; Finish.PENALTIES -> "Pens" }
    }

    /** What happened, in full, for the match's own page. */
    val outcome: String get() = when {
        state == MatchState.OFF -> detail
        finish == Finish.PENALTIES && homePens != null -> "$homeScore – $awayScore, then $homePens – $awayPens on penalties"
        finish == Finish.PENALTIES -> "$homeScore – $awayScore, settled on penalties"
        finish == Finish.EXTRA_TIME -> "After extra time $homeScore – $awayScore"
        else -> "Full time $homeScore – $awayScore"
    }
}

/**
 * How long until the scores are worth asking for again: a minute while a match is on or about to
 * be, otherwise five minutes to half an hour, depending on when the next one starts.
 */
fun nextScoresIn(fixtures: List<Fixture>, now: Long): Long {
    val near = fixtures.any {
        it.state == MatchState.LIVE || it.state == MatchState.UPCOMING && now in (it.kickoff - 10 * 60_000L)..(it.kickoff + 3 * 3_600_000L)
    }
    if (near) return 60_000L
    val next = fixtures.filter { it.state == MatchState.UPCOMING && it.kickoff > now }.minOfOrNull { it.kickoff - 10 * 60_000L - now }
    return (next ?: Long.MAX_VALUE).coerceIn(5 * 60_000L, 30 * 60_000L)
}

/**
 * Fixtures and clubs from ESPN's public site API (free, no key, unofficial). Cached on disk so the
 * screen opens instantly and works through brief outages.
 */
class FootballData(http: OkHttpClient, private val cacheDir: File) {
    /** Someone's waiting at the TV: a slow answer is no better than none, and the saved one is there. */
    private val http = http.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()

    /** Days already read from their file, so a refresh every minute only reads what changed. */
    private class Day(val savedAt: Long, val fixtures: List<Fixture>)
    private val read = ConcurrentHashMap<String, Day>()

    /** Two weeks of a dozen competitions is a lot of small requests: a few at a time. */
    private val slots = Semaphore(16)
    @Volatile private var answeredAt = 0L
    @Volatile private var failedAt = 0L

    /**
     * What Ferry knows about a competition's matches. [error] is set when some of it couldn't be
     * updated, and what's shown for that is from last time. [known] is false when there was nothing
     * saved either.
     */
    data class Answer(val fixtures: List<Fixture>, val error: Throwable?, val known: Boolean)

    /** The matches from last time, straight from disk however old. Null when there are none saved. */
    suspend fun saved(c: Competition, from: LocalDate, days: Int): List<Fixture>? = withContext(Dispatchers.IO) {
        (0..days).mapNotNull { readDay(c, from.plusDays(it.toLong())) }.takeIf { it.isNotEmpty() }?.flatMap { it.fixtures }?.distinctBy { it.id }
    }

    /**
     * The matches, asking for whatever is out of date. Today's scores change minute to minute
     * ([scoresMaxAge]); other days rarely. ESPN only accepts single dates (ranges get HTTP 400),
     * so days are fetched in parallel.
     */
    suspend fun refresh(c: Competition, from: LocalDate, days: Int, scoresMaxAge: Long = 2 * 60_000L): Answer = coroutineScope {
        val today = today()
        val results = (0..days).map { i ->
            val date = from.plusDays(i.toLong())
            async(Dispatchers.IO) {
                val maxAge = if (!date.isBefore(today.minusDays(1)) && !date.isAfter(today)) scoresMaxAge else 3 * 3_600_000L
                val saved = readDay(c, date)
                if (saved != null && System.currentTimeMillis() - saved.savedAt in 0 until maxAge) return@async saved to null
                try {
                    val body = fetch("$API/${c.espn}/scoreboard?dates=${date.format(DateTimeFormatter.BASIC_ISO_DATE)}")
                    // Read before it's kept: a hotel's sign-in page isn't a scoreboard.
                    val list = parseScoreboard(body, c)
                    val day = Day(keep(dayFile(c, date), body), list)
                    read[dayFile(c, date)] = day
                    day to null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    saved to e
                }
            }
        }.awaitAll()
        Answer(
            results.flatMap { it.first?.fixtures.orEmpty() }.distinctBy { it.id },
            results.firstNotNullOfOrNull { it.second },
            known = results.any { it.first != null },
        )
    }

    /** [refresh], for callers that don't mind old scores but need to know when there's nothing at all. */
    suspend fun fixtures(c: Competition, from: LocalDate, days: Int): List<Fixture> =
        refresh(c, from, days).also { if (!it.known) throw it.error ?: IOException("No fixtures") }.fixtures

    suspend fun teams(c: Competition): List<Team> = withContext(Dispatchers.IO) {
        val name = "football_${c.espn}_teams.json"
        val file = File(cacheDir, name)
        if (file.exists() && System.currentTimeMillis() - file.lastModified() in 0 until 3 * 86_400_000L) {
            runCatching { parseTeams(file.readText()) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return@withContext it }
        }
        try {
            val body = fetch("$API/${c.espn}/teams")
            parseTeams(body).also { if (it.isNotEmpty()) keep(name, body) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (file.exists()) parseTeams(file.readText()) else throw e
        }
    }

    private fun dayFile(c: Competition, date: LocalDate) = "football_${c.espn}_${date.format(DateTimeFormatter.BASIC_ISO_DATE)}.json"

    private fun readDay(c: Competition, date: LocalDate): Day? {
        val name = dayFile(c, date)
        val file = File(cacheDir, name)
        val savedAt = file.lastModified()
        if (savedAt == 0L) { read.remove(name); return null }
        read[name]?.takeIf { it.savedAt == savedAt }?.let { return it }
        return runCatching { Day(savedAt, parseScoreboard(file.readText(), c)) }.getOrNull()?.also { read[name] = it }
    }

    private suspend fun fetch(url: String): String {
        val asked = System.nanoTime()
        return slots.withPermit {
            // While this one queued, others failed and none got through: the service is out of reach,
            // so don't wait a turn at a time to find that out again.
            if (failedAt > asked && answeredAt < asked) throw IOException("the scores service isn't answering")
            try {
                http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    answeredAt = System.nanoTime()
                    check(r.isSuccessful) { "HTTP ${r.code}" }
                    r.body!!.string()
                }
            } catch (e: IOException) {
                failedAt = System.nanoTime()
                throw e
            }
        }
    }

    /** Saves [text] in one go, so a power cut can't leave half a file. Returns when it was saved. */
    private fun keep(name: String, text: String): Long {
        val file = File(cacheDir, name)
        val part = File(cacheDir, "$name.${System.nanoTime()}.tmp")
        runCatching { part.writeText(text); if (!part.renameTo(file)) part.delete() }.onFailure { part.delete() }
        tidy()
        return file.lastModified()
    }

    private var tidied = false
    /** Last month's scores are never asked for again: cleared once a launch. */
    private fun tidy() {
        if (tidied) return
        tidied = true
        val old = System.currentTimeMillis() - 14 * 86_400_000L
        cacheDir.listFiles { f -> f.name.startsWith("football_") && f.lastModified() < old }?.forEach { it.delete() }
    }

    companion object {
        private const val API = "https://site.api.espn.com/apis/site/v2/sports/soccer"
        /** ESPN's scoreboard abbreviations → the channel names playlists use. */
        private val BROADCAST_NAMES = mapOf(
            "Tele" to "Telemundo", "NBCSN" to "NBC Sports", "USA Net" to "USA Network", "CBSSN" to "CBS Sports Network",
            "Para+" to "Paramount+", "ESPN+" to "ESPN Plus", "UNIMAS" to "UniMas", "TUDN" to "TUDN",
        )
        private val json = Json { ignoreUnknownKeys = true }

        private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
        private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun team(o: JsonObject?): Team? {
            o ?: return null
            val id = o.str("id") ?: return null
            val name = o.str("displayName") ?: o.str("name") ?: return null
            val logo = o.str("logo") ?: o["logos"].arr()?.firstOrNull().obj()?.str("href")
            return Team(id, name, o.str("shortDisplayName") ?: name, o.str("abbreviation") ?: "", logo)
        }

        fun parseScoreboard(body: String, c: Competition): List<Fixture> {
            val root = json.parseToJsonElement(body).jsonObject
            return root["events"].arr().orEmpty().mapNotNull { e ->
                val ev = e.obj() ?: return@mapNotNull null
                val comp = ev["competitions"].arr()?.firstOrNull().obj() ?: return@mapNotNull null
                val sides = comp["competitors"].arr().orEmpty().mapNotNull { it.obj() }
                val home = sides.firstOrNull { it.str("homeAway") == "home" } ?: sides.getOrNull(0) ?: return@mapNotNull null
                val away = sides.firstOrNull { it.str("homeAway") == "away" } ?: sides.getOrNull(1) ?: return@mapNotNull null
                val status = (ev["status"].obj() ?: comp["status"].obj())
                val type = status?.get("type").obj()
                val off = whyOff(type)
                val state = when {
                    off != null -> MatchState.OFF
                    type?.str("state") == "in" -> MatchState.LIVE
                    type?.str("state") == "post" -> MatchState.FINISHED
                    else -> MatchState.UPCOMING
                }
                val homePens = home.str("shootoutScore")
                val awayPens = away.str("shootoutScore")
                val finish = if (state != MatchState.FINISHED) Finish.FULL_TIME
                    // A shoot-out can't end level, so "0" each is only a blank.
                    else finish(type, shootout = homePens != null && awayPens != null && homePens != awayPens)
                val kickoff = runCatching { Instant.parse(normaliseIso(ev.str("date") ?: comp.str("date")!!)).toEpochMilli() }
                    .getOrNull() ?: return@mapNotNull null
                val broadcasts = buildList {
                    comp["broadcasts"].arr().orEmpty().forEach { b ->
                        b.obj()?.get("names").arr()?.forEach { n -> (n as? JsonPrimitive)?.contentOrNull?.let(::add) }
                    }
                    comp["geoBroadcasts"].arr().orEmpty().forEach { b ->
                        b.obj()?.get("media").obj()?.let { m -> m.str("shortName")?.let(::add); m.str("name")?.let(::add) }
                    }
                }.flatMap { listOfNotNull(it, BROADCAST_NAMES[it]) }.distinct()
                Fixture(
                    id = ev.str("id") ?: return@mapNotNull null,
                    competition = c,
                    kickoff = kickoff,
                    home = team(home["team"].obj()) ?: return@mapNotNull null,
                    away = team(away["team"].obj()) ?: return@mapNotNull null,
                    state = state,
                    detail = off ?: type?.str("shortDetail") ?: type?.str("detail") ?: "",
                    // A postponed match comes with a "0" each, which isn't a score.
                    homeScore = home.str("score").takeIf { state == MatchState.LIVE || state == MatchState.FINISHED },
                    awayScore = away.str("score").takeIf { state == MatchState.LIVE || state == MatchState.FINISHED },
                    broadcasts = broadcasts,
                    finish = finish,
                    homePens = homePens.takeIf { finish == Finish.PENALTIES && homePens != awayPens },
                    awayPens = awayPens.takeIf { finish == Finish.PENALTIES && homePens != awayPens },
                )
            }
        }

        private val OFF_WORDS = listOf("postpone" to "Postponed", "abandon" to "Abandoned", "cancel" to "Cancelled", "suspend" to "Suspended")

        /** Why a match isn't being played, or null when it is (or was). ESPN files these under finished, but not completed. */
        private fun whyOff(type: JsonObject?): String? {
            type ?: return null
            val words = "${type.str("name")} ${type.str("description")} ${type.str("detail")} ${type.str("shortDetail")}".lowercase()
            return OFF_WORDS.firstOrNull { words.contains(it.first) }?.second
                ?: "Called off".takeIf { type.str("state") == "post" && type.str("completed") == "false" }
        }

        /** "STATUS_FINAL_AET" / "AET", "STATUS_FINAL_PEN" / "FT-Pens". */
        private fun finish(type: JsonObject?, shootout: Boolean): Finish {
            val name = type?.str("name").orEmpty().uppercase()
            val words = "${type?.str("detail")} ${type?.str("shortDetail")}".uppercase()
            return when {
                shootout || name.endsWith("_PEN") || words.contains("PEN") -> Finish.PENALTIES
                name.endsWith("_AET") || words.contains("AET") || words.contains("EXTRA TIME") -> Finish.EXTRA_TIME
                else -> Finish.FULL_TIME
            }
        }

        fun parseTeams(body: String): List<Team> {
            val root = json.parseToJsonElement(body).jsonObject
            val leagues = root["sports"].arr()?.firstOrNull().obj()?.get("leagues").arr()?.firstOrNull().obj()
            return leagues?.get("teams").arr().orEmpty().mapNotNull { team(it.obj()?.get("team").obj()) }
        }

        /** ESPN dates look like "2026-10-31T15:00Z" (no seconds), which Instant.parse rejects. */
        fun normaliseIso(s: String): String = s.replace(NO_SECONDS, "$1:00Z")
        private val NO_SECONDS = Regex("""(T\d{2}:\d{2})Z$""")

        fun today(): LocalDate = LocalDate.now(ZoneId.systemDefault())

        /** How far ahead matches are listed, and so reminded about. */
        const val DAYS_AHEAD = 13
    }
}

/**
 * Which streams have actually shown a competition's matches before. A stream only counts once it
 * has played for [WATCH_MS] during the match: trying one and moving on says nothing, ten minutes
 * on it says it was the right one, whichever of the list it turned out to be. Kept by [streamKey],
 * which stays the same when the provider renames the channel.
 */
class FootballPicks(
    private val settings: Settings,
    private val player: dev.sysmoon.ferry.player.PlayerController,
    private val scope: CoroutineScope,
) {
    private var job: Job? = null

    /** The user is watching [f] from the finder's list, [ids]: up and down moves through the rest of it. */
    fun started(f: Fixture, ids: Set<String>) {
        job?.cancel()
        job = scope.launch {
            // The build-up doesn't count: that could be any programme before the match.
            delay((f.kickoff - EARLY_MS - System.currentTimeMillis()).coerceAtLeast(0))
            withTimeoutOrNull((f.kickoff + 150 * 60_000L - System.currentTimeMillis()).coerceAtLeast(0)) {
                val on = player.state.map { s ->
                    // Buffering is part of watching; paused, stopped or somewhere else isn't.
                    val watching = s.state == dev.sysmoon.ferry.player.PlaybackState.PLAYING || s.state == dev.sysmoon.ferry.player.PlaybackState.BUFFERING
                    s.takeIf { watching && !it.catchup && (it.channel?.id in ids || it.stream?.id in ids) }
                        ?.let { listOfNotNull(it.stream?.key(), it.channel?.key()).distinct() }
                }
                watchedFor(WATCH_MS, on) { keys ->
                    settings.recordFootballPicks(f.competition.name, keys)
                    dev.sysmoon.ferry.Logs.i("Football", "Remembered the channel for ${f.competition.label} (${f.title})")
                }
            }
        }
    }

    /** Streams (and, from older versions, channel ids) that have shown this competition before, most recent first. */
    suspend fun picks(c: Competition): Set<String> = settings.footballPicks()[c.name].orEmpty().toSet()
    suspend fun allPicks(): Set<String> = settings.footballPicks().values.flatten().toSet()

    companion object {
        const val WATCH_MS = 10 * 60_000L
        private const val EARLY_MS = 15 * 60_000L

        private fun ChannelEntity.key() = streamKey(sourceId, streamUrl)

        /** True when [ch] is one of [picks]. */
        fun known(ch: ChannelEntity, picks: Set<String>): Boolean = picks.isNotEmpty() && (ch.id in picks || ch.key() in picks)
    }
}

/** Calls [then] for whatever has been [on] for [ms] without a break. A change starts the clock again. */
internal suspend fun <T : Any> watchedFor(ms: Long, on: Flow<T?>, then: suspend (T) -> Unit) =
    on.distinctUntilChanged().collectLatest { if (it != null) { delay(ms); then(it) } }
