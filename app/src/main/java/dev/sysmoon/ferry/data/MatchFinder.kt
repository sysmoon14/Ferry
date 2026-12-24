package dev.sysmoon.ferry.data

import dev.sysmoon.ferry.Logs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A stream that might show a match, with why Ferry thinks so. */
data class StreamCandidate(
    val channel: ChannelEntity, val score: Int, val reason: String, val group: Group = Group.OTHER,
    /** What a list shows about it, worked out here once rather than each time a row is drawn. */
    val name: String = channel.name, val quality: String? = null, val country: String? = null,
) {
    enum class Group(val label: String) { UK("Your UK channels"), OTHER("Other countries"), EVENT("Club & event channels") }
    val strength: String get() = when {
        score >= 85 -> "Best match"
        score >= 60 -> "Likely"
        else -> "Possible"
    }
}

/**
 * Finds streams in the playlist that are likely to show a match, strongest evidence first, in
 * passes that each emit the list so far (the quick ones show at once):
 *  1. channel names (providers rename event channels on match day), channels dedicated to the
 *     competition, and the broadcasters ESPN lists — all from the channel list alone;
 *  2. Sky's own 7-day guide for the UK sports channels the Sky layout matched: it names the
 *     match a week out, long before most providers' guides reach the day;
 *  3. at the same time, the playlist guides around kick-off: both teams in a title/description
 *     (any country), or one team plus the competition.
 * Channels that showed the competition before (watched for ten minutes from this screen) are
 * boosted. Hidden groups are searched too: foreign sports channels are usually hidden.
 *
 * It goes through tens of thousands of names and listings, so every loop asks the cheap question
 * (is either team, or the competition, in there at all?) before any of the careful ones.
 */
class MatchFinder(
    private val db: FerryDatabase,
    private val settings: Settings,
    private val sky: SkyLineup,
    private val picks: FootballPicks,
) {
    private data class Cached(val at: Long, val list: List<StreamCandidate>)
    private val cache = HashMap<String, Cached>()

    /** The last complete result for [f], if found in the last few minutes. */
    @Synchronized fun cached(f: Fixture): List<StreamCandidate>? =
        cache[f.id]?.takeIf { System.currentTimeMillis() - it.at < CACHE_MS }?.list

    @Synchronized private fun remember(f: Fixture, list: List<StreamCandidate>) {
        val now = System.currentTimeMillis()
        cache.values.removeAll { now - it.at >= CACHE_MS }
        cache[f.id] = Cached(now, list)
    }

    /** The streams found so far, best evidence for each. Two passes add to it at once. */
    private inner class Found(private val f: Fixture, private val theirs: Set<String>, private val any: Set<String>) {
        private val byId = HashMap<String, StreamCandidate>()

        @Synchronized operator fun contains(id: String) = id in byId

        @Synchronized fun add(ch: ChannelEntity, score: Int, reason: String) {
            var boosted = score + bonus(ch)
            var why = reason
            when {
                FootballPicks.known(ch, theirs) -> { boosted += 12; why += " · showed ${f.competition.short} before" }
                FootballPicks.known(ch, any) -> { boosted += 5; why += " · showed football before" }
            }
            val prev = byId[ch.id]
            if (prev == null || prev.score < boosted) byId[ch.id] =
                prev?.copy(score = boosted, reason = why, group = groupOf(ch, why)) ?: StreamCandidate(ch, boosted, why, groupOf(ch, why))
        }

        /** The best sixty so far. Quality and country are worked out here, for those only, and kept. */
        @Synchronized fun best(): List<StreamCandidate> = byId.values
            .sortedWith(compareByDescending<StreamCandidate> { it.score }.thenByDescending { it.channel.quality }.thenBy { it.channel.position })
            .take(60)
            .map { c -> described[c.channel.id]?.let { d -> c.copy(name = d.name, quality = d.quality, country = d.country) } ?: describe(c) }

        private val described = HashMap<String, StreamCandidate>()
        private fun describe(c: StreamCandidate): StreamCandidate = c.copy(
            name = c.channel.displayName,
            quality = StreamQuality.parse(c.channel.name).label,
            country = SportsGuides.country(c.channel.name, c.channel.groupTitle, c.channel.tvgId),
        ).also { described[c.channel.id] = it }
    }

    /**
     * [sameSlot]: how many matches in this competition kick off at about the same time. A guide
     * that just says "Premier League" can't be pinned to one of several.
     */
    fun find(f: Fixture, sameSlot: Int = 1): Flow<List<StreamCandidate>> = channelFlow {
        cached(f)?.let { send(it); return@channelFlow }
        val t0 = System.currentTimeMillis()
        val rows = rows()
        val tRows = System.currentTimeMillis() - t0
        val sides = TeamNames.Sides(TeamNames.aliases(f.home), TeamNames.aliases(f.away))
        val found = Found(f, picks.picks(f.competition), picks.allPicks())

        namesPass(f, rows, sides, sameSlot, found)
        val tNames = System.currentTimeMillis() - t0
        send(found.best())

        // Sky's answer comes over the network and the guides come off the disk: neither waits for the other.
        var tSky = 0L
        var tGuide = 0L
        var skyAnswered = true
        coroutineScope {
            launch {
                val from = System.currentTimeMillis()
                try {
                    skyPass(f, rows, sides, found)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    skyAnswered = false
                    Logs.w(TAG, "Sky guide pass failed", e)
                }
                tSky = System.currentTimeMillis() - from
                send(found.best())
            }
            launch {
                val from = System.currentTimeMillis()
                guidePass(f, rows, sides, sameSlot, found)
                tGuide = System.currentTimeMillis() - from
                send(found.best())
            }
        }
        val result = found.best()
        // Without Sky's answer it's only half the story: ask again next time.
        if (skyAnswered) remember(f, result)
        Logs.i(TAG, "Finder: ${result.size} streams for ${f.title} in ${System.currentTimeMillis() - t0} ms (channels $tRows ms, names ${tNames - tRows} ms, Sky $tSky ms, guide $tGuide ms)")
        send(result)
    }.flowOn(Dispatchers.Default)

    /** The channel list alone. */
    private suspend fun namesPass(f: Fixture, rows: Rows, sides: TeamNames.Sides, sameSlot: Int, found: Found) {
        val list = rows.list
        val c = f.competition
        val koDate = java.time.Instant.ofEpochMilli(f.kickoff).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        for (i in rows.having(sides.words)) {
            nameScore(f, list[i], rows.name(i), sides, koDate)?.let { (score, reason) -> found.add(list[i], score, reason) }
        }
        currentCoroutineContext().ensureActive()
        // Channels dedicated to the competition ("SuperSport Premier League", "Hub Premier 1",
        // "V Sport Premier League", "Optus Sport"): rights holders that show one match at a time,
        // so when this is the only game on they're almost certainly showing it, even with no guide.
        for (i in rows.having(c.channelWords.map { " $it " })) {
            val ch = list[i]
            val name = rows.name(i)
            if (ch.id in found) continue
            if (name.contains(" premier sports ")) continue // a broadcaster, not the league
            if (TeamNames.otherSportNorm(name, c) || TeamNames.notFirstTeam(name, c) || TeamNames.otherLeague(name, c)) continue
            if (c.women && !TeamNames.isWomens(name)) continue
            if (TeamNames.isReplay(ch)) continue
            if (TeamNames.isMultiView(name)) { found.add(ch, 40, "${c.label} multi-view"); continue }
            // Numbered feeds ("Optus Sport 1…12", "Hub Premier 1…11"): with one game on, it's on the
            // first one or two; the rest are spare.
            val n = TeamNames.feedNumber(name)
            if (n != null && n > 2) continue
            val base = if (n == 2) 52 else 64
            if (sameSlot <= 1) found.add(ch, base, "${c.label} channel (only game on)")
            else found.add(ch, base - 26, "${c.label} channel ($sameSlot games at this time)")
        }
        // Broadcasters ESPN lists (mostly US: NBC, Peacock, USA Network, CBS, Paramount+…)
        for (b in f.broadcasts) {
            val key = TeamNames.normalise(b).trim()
            if (key.length < 3) continue
            // The network itself ("USA Network", "NBC HD", "Peacock 1"), not everything with its name in.
            val hits = rows.having(listOf(" $key "))
            hits.asSequence().filter { TeamNames.isNetwork(list[it].name, key) }.take(4).forEach { found.add(list[it], 55, "Listed broadcaster: $b") }
            // Streaming services as numbered event channels ("Peacock | Event 1"): the match is on
            // one of the first few.
            hits.filter { TeamNames.isEventChannelOfNorm(rows.name(it), key) }
                .sortedBy { TeamNames.feedNumber(rows.name(it)) ?: 99 }.take(3)
                .forEach { found.add(list[it], 46, "Listed broadcaster: $b (event channel)") }
        }
    }

    /** The playlist guides around kick-off, for every channel with a guide (hidden ones included). */
    private suspend fun guidePass(f: Fixture, rows: Rows, sides: TeamNames.Sides, sameSlot: Int, found: Found) {
        val time = SimpleDateFormat("HH:mm", Locale.getDefault())
        val programmes = withContext(Dispatchers.IO) {
            db.programmes().spanning(f.kickoff + 20 * 60_000L, f.kickoff + 30 * 60_000L, f.kickoff + 6 * 3_600_000L)
        }
        var competitionOnly = 0
        for ((i, p) in programmes.withIndex()) {
            if (i % 500 == 0) currentCoroutineContext().ensureActive()
            val channels = rows.byKey[p.channelKey] ?: continue
            val score = listingScore(f, p, sides, onlyGame = sameSlot <= 1)
            if (score == 0) continue
            val label = "Guide: ${p.title} (${time.format(Date(p.start))})"
            for (ch in channels) {
                // Another club's own channel (MUTV, LFC TV) shows its own club, whatever its guide says.
                if (score != BOTH_TEAMS && score != BOTH_TEAMS_SHOW && TeamNames.isOtherClubChannel(ch, sides)) continue
                if (score == COMPETITION_ONLY && (competitionOnly++ >= 25 || !TeamNames.isSportsChannel(ch))) continue
                found.add(ch, score, label)
            }
        }
    }

    /** Every primary channel, with its normalised name and by guide key. */
    internal class Rows(val at: Long, val list: List<ChannelEntity>) {
        // The names are one long text, a line each: going through that is many times quicker than through 20k short ones.
        private val starts = IntArray(list.size + 1)
        private val text = buildString(list.size * 28) {
            list.forEachIndexed { i, ch -> starts[i] = length; append(TeamNames.normalise(ch.name)).append('\n') }
            starts[list.size] = length
        }
        fun name(i: Int): String = text.substring(starts[i], starts[i + 1] - 1)

        /** The rows with any of [words] in their name, in order. */
        fun having(words: List<String>): List<Int> {
            val hits = java.util.TreeSet<Int>()
            for (w in words) {
                var at = text.indexOf(w)
                while (at >= 0) {
                    val i = starts.binarySearch(at).let { if (it >= 0) it else -it - 2 }
                    hits += i
                    at = text.indexOf(w, starts[i + 1])
                }
            }
            return hits.toList()
        }

        val byKey: Map<String, List<ChannelEntity>> by lazy { list.groupBy { it.epgKey } }
    }
    private val rowsLock = Mutex()
    @Volatile private var rowsCache: Rows? = null

    /** Reads the channel list ahead of the first search (called when the Sports screen opens). */
    suspend fun warm() {
        try { rows() } catch (e: CancellationException) { throw e } catch (e: Exception) { Logs.w(TAG, "Couldn't read the channels", e) }
    }

    /** Sports has closed: thousands of channels needn't stay in memory for it. */
    fun release() { rowsCache = null }

    /**
     * Reading 20k rows and simplifying their names takes a while on a TV, so it's kept for a few
     * minutes (channels rarely change). Whoever asks while it's being read waits for that one.
     */
    private suspend fun rows(): Rows = rowsLock.withLock {
        rowsCache?.takeIf { System.currentTimeMillis() - it.at < ROWS_CACHE_MS } ?: withContext(Dispatchers.IO) {
            val list = db.channels().allPrimaries()
            Rows(System.currentTimeMillis(), list).also { rowsCache = it }
        }
    }

    /** Sky's schedule for a day, kept a quarter of an hour: going down a day's matches asks once, and then only for channels it hasn't had. */
    private class SkyDay(val at: Long, val events: Map<String, List<SkyLineup.SkyEvent>>)
    private val skyDays = HashMap<java.time.LocalDate, SkyDay>()
    private val skyLock = Mutex()

    private suspend fun skyDay(day: java.time.LocalDate, sids: Set<String>): Map<String, List<SkyLineup.SkyEvent>> = skyLock.withLock {
        val now = System.currentTimeMillis()
        skyDays.values.removeAll { now - it.at >= SKY_CACHE_MS }
        val had = skyDays[day]
        val wanted = sids - had?.events?.keys.orEmpty()
        if (had != null && wanted.isEmpty()) return@withLock had.events
        val new = withContext(Dispatchers.IO) { wanted.chunked(20).map { async { sky.schedules(it, day) } }.awaitAll() }
        // An empty answer is a failed one: Sky always has something on.
        if (had == null && new.all { it.isEmpty() }) error("no answer from Sky's guide")
        val events = had?.events.orEmpty() + new.flatMap { it.entries }.associate { it.key to it.value } +
            // One that Sky has nothing for isn't asked about again, unless its whole batch failed.
            wanted.chunked(20).zip(new).filter { it.second.isNotEmpty() }.flatMap { (asked, got) -> asked - got.keys }.associateWith { emptyList() }
        events.also { skyDays[day] = SkyDay(had?.at ?: now, it) }
    }

    /**
     * Sky's schedule for the day, for the sports channels the Sky layout matched (Sky Sports,
     * TNT Sports, Premier Sports…). Titles are "Live UEFA Champions League" with the teams in
     * the synopsis, or "Live MNF: Newcastle v Everton".
     */
    private suspend fun skyPass(f: Fixture, rows: Rows, sides: TeamNames.Sides, found: Found) {
        if (!settings.skyLayout()) { Logs.i(TAG, "Sky pass: Sky layout off"); return }
        val day = java.time.Instant.ofEpochMilli(f.kickoff).atZone(LONDON).toLocalDate()
        if (day > java.time.LocalDate.now(LONDON).plusDays(7)) { Logs.i(TAG, "Sky pass: $day is beyond Sky's guide"); return }
        val lineup = withContext(Dispatchers.IO) { sky.channels(settings.skyRegion()) }
        // The cups and internationals are as likely to be on BBC One or ITV1 as on a sports channel.
        val free = !f.competition.payTv
        val sportsSids = lineup.filter { (it.genre == 7 || free && FREE_TO_AIR.containsMatchIn(it.title)) && it.sid.isNotBlank() }.associate { it.number to it.sid }
        val bySid = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in rows.list) ch.skyNumber?.let { sportsSids[it] }?.let { bySid.getOrPut(it) { ArrayList() } += ch }
        if (bySid.isEmpty()) { Logs.i(TAG, "Sky pass: no Sky-matched sports channels"); return }
        val schedules = skyDay(day, bySid.keys.toSet())
        val time = SimpleDateFormat("HH:mm", Locale.getDefault())
        var hits = 0
        val near = mutableListOf<String>()
        for ((sid, channels) in bySid) {
            val events = schedules[sid] ?: continue
            for (e in events) {
                val stop = if (e.durationMs > 0) e.start + e.durationMs else e.start + 2 * 3_600_000L
                // On air twenty minutes after kick-off.
                if (e.start > f.kickoff + 20 * 60_000L || stop < f.kickoff + 20 * 60_000L) continue
                if (near.size < 6) near += "${channels.first().name}: ${e.title}"
                val listing = ProgrammeEntity(channelKey = sid, start = e.start, stop = stop, title = e.title, description = e.synopsis, sourceId = 0)
                val score = when (listingScore(f, listing, sides, onlyGame = false)) {
                    BOTH_TEAMS -> 96
                    // "Matchday Live" on a club channel names both teams but is the studio show.
                    BOTH_TEAMS_SHOW -> BOTH_TEAMS_SHOW
                    ONE_TEAM -> 74
                    else -> continue
                }
                val label = "Sky guide: ${e.title} (${time.format(Date(e.start))})"
                hits++
                channels.forEach { found.add(it, score, label) }
            }
        }
        Logs.i(TAG, "Sky pass: ${bySid.size} sports channels, ${bySid.keys.sumOf { schedules[it].orEmpty().size }} listings on $day, $hits hits; around kick-off: ${near.joinToString(" | ")}")
    }

    private fun groupOf(ch: ChannelEntity, reason: String): StreamCandidate.Group = when {
        reason.startsWith("Event channel") || reason.startsWith("Club channel") || reason.contains("event channel") ||
            reason.contains("multi-view") -> StreamCandidate.Group.EVENT
        isUk(ch) -> StreamCandidate.Group.UK
        else -> StreamCandidate.Group.OTHER
    }

    private fun isUk(ch: ChannelEntity) =
        ch.tvgId?.lowercase()?.endsWith(".uk") == true || ch.groupTitle?.startsWith("UK", ignoreCase = true) == true || ch.skyNumber != null

    /** UK streams first, then better quality. */
    private fun bonus(ch: ChannelEntity): Int {
        var b = 0
        if (isUk(ch)) b += 6
        if (ch.hidden) b -= 1
        return b + (ch.quality / 1000).coerceIn(0, 3)
    }

    internal companion object {
        private const val TAG = "Football"
        private const val CACHE_MS = 3 * 60_000L
        private const val ROWS_CACHE_MS = 10 * 60_000L
        private const val SKY_CACHE_MS = 15 * 60_000L
        private val LONDON: java.time.ZoneId = java.time.ZoneId.of("Europe/London")

        const val BOTH_TEAMS = 90
        const val ONE_TEAM = 72
        const val BOTH_TEAMS_SHOW = 50
        const val COMPETITION_ONLY = 42

        /** Channels anyone can watch, by Sky's names for them. */
        private val FREE_TO_AIR = Regex("""^(BBC (One|Two|Three|Scotland|ALBA)|ITV1?|ITV4|STV|UTV|S4C|Channel [45]|5|TG4|RT\u00c9? ?(One|2)|Virgin Media (One|Two))( HD|\b)""", RegexOption.IGNORE_CASE)

        /**
         * What a channel's own name says about [f], and why: providers rename event channels on match
         * day. Null for nothing. [text] is the name, normalised; [day] the day of the match here.
         */
        fun nameScore(f: Fixture, ch: ChannelEntity, text: String, sides: TeamNames.Sides, day: java.time.LocalDate): Pair<Int, String>? {
            val c = f.competition
            val who = sides.named(text) { c.isNamed(text) }
            if (who == TeamNames.Sides.NONE) return null
            val group = TeamNames.normalise(ch.groupTitle.orEmpty())
            if (TeamNames.otherSportNorm(text, c) || TeamNames.otherSportNorm(group, c)) return null
            if (TeamNames.notFirstTeam(text, c) || TeamNames.notFirstTeam(group, c)) return null
            // Event channels usually carry a date ("31/10"); one for another day is a different
            // match (or an old one the provider never renamed).
            val dated = TeamNames.dateIn(ch.name, day.year)
            if (dated != null && dated != day) return null
            val versus = TeamNames.hasVersus(text)
            val eventish = group.contains("event") || group.contains("ppv") || versus
            return when {
                who == TeamNames.Sides.BOTH -> when {
                    TeamNames.isReplay(ch) || TeamNames.isOld(text, day.year) -> null
                    c.women && !TeamNames.isWomens(text + group) -> 62 to "Channel name: ${ch.name}"
                    else -> 100 to "Channel name: ${ch.name}"
                }
                // One of our teams against someone else ("Man City vs Arsenal") is another match.
                versus -> null
                eventish && dated == day -> 66 to "Event channel: ${ch.name}"
                !eventish && !c.international && (group.contains("team") || group.contains("club")) -> 58 to "Club channel: ${ch.name}"
                else -> null
            }
        }

        /**
         * How surely the listing [p] is the match [f] being shown, 0 for not at all. [onlyGame] when no
         * other of its competition's matches kicks off then.
         */
        fun listingScore(f: Fixture, p: ProgrammeEntity, sides: TeamNames.Sides, onlyGame: Boolean): Int {
            val c = f.competition
            val title = TeamNames.normalise(p.title)
            val text = if (p.description.isNullOrEmpty()) title else title + TeamNames.normalise(p.description)
            val named = c.isNamed(text)
            val who = sides.named(text) { named }
            // Nearly every listing is out here: neither the teams nor the competition.
            if (who == TeamNames.Sides.NONE && !named) return 0
            // Same names, different game: basketball's El Cl\u00e1sico, darts' "Premier League", youth leagues, last year's final.
            if (TeamNames.otherSportNorm(title, c) || (!named && TeamNames.otherSportNorm(text, c)) || TeamNames.notFirstTeam(text, c)) return 0
            if (TeamNames.isOld(title, java.time.Instant.ofEpochMilli(f.kickoff).atZone(LONDON).year)) return 0
            val hinted = named || c.isHinted(text)
            // "Premier League Preview Show", "UCL Highlights"\u2026 aren't the match.
            val show = TeamNames.isMagazineShow(title)
            if (who == TeamNames.Sides.BOTH) return when {
                // Two countries in the same breath is usually the news.
                c.international && !hinted && !TeamNames.isPairing(p.title) && !TeamNames.isPairing(p.description.orEmpty()) -> 0
                show || (c.women && !named && !TeamNames.isWomens(text)) -> BOTH_TEAMS_SHOW
                else -> BOTH_TEAMS
            }
            // "Canadian Premier League", "2. Bundesliga" aren't this competition.
            if (show || !hinted || TeamNames.otherLeague(text, c)) return 0
            // A listing for this match starts around kick-off and lasts about a match, not a
            // four-hour "Premier League" block. Up to an hour and a half early: many broadcasters' match
            // block includes the build-up (Viaplay NL: "Premier League" 15:30 for a 16:30 kick-off).
            val matchShaped = p.start in (f.kickoff - 90 * 60_000L)..(f.kickoff + 15 * 60_000L) && p.stop - p.start <= 4 * 3_600_000L
            return when {
                !matchShaped -> 0
                // One of our teams against someone else is a different match (or a replay).
                who != TeamNames.Sides.NONE -> if (TeamNames.hasVersus(text)) 0 else ONE_TEAM
                else -> if (named && onlyGame) COMPETITION_ONLY else 0
            }
        }
    }
}
