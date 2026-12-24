package dev.sysmoon.ferry.data

import dev.sysmoon.ferry.Logs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import java.text.Normalizer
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
        val norm = rows.names
        val c = f.competition
        val koDate = java.time.Instant.ofEpochMilli(f.kickoff).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val words = c.channelWords.map { " $it " }
        val dedicated = ArrayList<Int>()
        for ((i, ch) in list.withIndex()) {
            if (i % 1_000 == 0) currentCoroutineContext().ensureActive()
            val text = norm[i]
            if (words.any { text.contains(it) }) dedicated += i
            val who = sides.named(text) { c.keywords.any { k -> text.contains(" $k ") } }
            if (who == TeamNames.Sides.NONE || TeamNames.otherSportNorm(text)) continue
            // Event channels usually carry a date ("31/10"); one for another day is a different
            // match (or an old one the provider never renamed).
            val dated = TeamNames.dateIn(ch.name, koDate.year)
            if (dated != null && dated != koDate) continue
            val group = TeamNames.normalise(ch.groupTitle.orEmpty())
            val versus = TeamNames.hasVersus(text)
            val eventish = group.contains("event") || group.contains("ppv") || versus
            when {
                who == TeamNames.Sides.BOTH -> found.add(ch, 100, "Channel name: ${ch.name}")
                // One of our teams against someone else ("Man City vs Arsenal") is another match.
                versus -> Unit
                eventish && dated == koDate -> found.add(ch, 66, "Event channel: ${ch.name}")
                !eventish && (group.contains("team") || group.contains("club")) -> found.add(ch, 58, "Club channel: ${ch.name}")
            }
        }
        // Channels dedicated to the competition ("SuperSport Premier League", "Hub Premier 1",
        // "V Sport Premier League", "Optus Sport"): rights holders that show one match at a time,
        // so when this is the only game on they're almost certainly showing it, even with no guide.
        for (i in dedicated) {
            val ch = list[i]
            val name = norm[i]
            if (ch.id in found) continue
            if (name.contains(" premier sports ")) continue // a broadcaster, not the league
            if (TeamNames.otherSportNorm(name) || TeamNames.notFirstTeam(name) || TeamNames.otherLeague(name, c)) continue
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
            val padded = " $key "
            // The network itself ("USA Network", "NBC HD", "Peacock 1"), not everything with its name in.
            val hits = list.indices.filter { norm[it].contains(padded) }
            hits.asSequence().filter { TeamNames.isNetwork(list[it].name, key) }.take(4).forEach { found.add(list[it], 55, "Listed broadcaster: $b") }
            // Streaming services as numbered event channels ("Peacock | Event 1"): the match is on
            // one of the first few.
            hits.filter { TeamNames.isEventChannelOfNorm(norm[it], key) }
                .sortedBy { TeamNames.feedNumber(norm[it]) ?: 99 }.take(3)
                .forEach { found.add(list[it], 46, "Listed broadcaster: $b (event channel)") }
        }
    }

    /** The playlist guides around kick-off, for every channel with a guide (hidden ones included). */
    private suspend fun guidePass(f: Fixture, rows: Rows, sides: TeamNames.Sides, sameSlot: Int, found: Found) {
        val keywords = f.competition.keywords.map { " $it " }
        val time = SimpleDateFormat("HH:mm", Locale.getDefault())
        val programmes = withContext(Dispatchers.IO) {
            db.programmes().spanning(f.kickoff + 20 * 60_000L, f.kickoff + 30 * 60_000L, f.kickoff + 6 * 3_600_000L)
        }
        var competitionOnly = 0
        for ((i, p) in programmes.withIndex()) {
            if (i % 500 == 0) currentCoroutineContext().ensureActive()
            val channels = rows.byKey[p.channelKey] ?: continue
            val score = listingScore(f, p, sides, keywords, onlyGame = sameSlot <= 1)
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
    private class Rows(val at: Long, val list: List<ChannelEntity>, val names: List<String>) {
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
            Rows(System.currentTimeMillis(), list, list.map { TeamNames.normalise(it.name) }).also { rowsCache = it }
        }
    }

    /** Sky's schedule for a day, kept a quarter of an hour: going down a day's matches asks once. */
    private class SkyDay(val at: Long, val sids: Set<String>, val events: Map<String, List<SkyLineup.SkyEvent>>)
    private val skyDays = HashMap<java.time.LocalDate, SkyDay>()
    private val skyLock = Mutex()

    private suspend fun skyDay(day: java.time.LocalDate, sids: Set<String>): Map<String, List<SkyLineup.SkyEvent>> = skyLock.withLock {
        val now = System.currentTimeMillis()
        skyDays.values.removeAll { now - it.at >= SKY_CACHE_MS }
        skyDays[day]?.takeIf { it.sids == sids }?.events ?: withContext(Dispatchers.IO) { sky.schedules(sids.toList(), day) }
            // An empty answer is a failed one: Sky always has something on.
            .also { if (it.isNotEmpty()) skyDays[day] = SkyDay(now, sids, it) else error("no answer from Sky's guide") }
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
        val sportsSids = lineup.filter { it.genre == 7 && it.sid.isNotBlank() }.associate { it.number to it.sid }
        val bySid = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in rows.list) ch.skyNumber?.let { sportsSids[it] }?.let { bySid.getOrPut(it) { ArrayList() } += ch }
        if (bySid.isEmpty()) { Logs.i(TAG, "Sky pass: no Sky-matched sports channels"); return }
        val schedules = skyDay(day, bySid.keys.toSet())
        val time = SimpleDateFormat("HH:mm", Locale.getDefault())
        var hits = 0
        val near = mutableListOf<String>()
        for ((sid, events) in schedules) {
            val channels = bySid[sid] ?: continue
            for (e in events) {
                val stop = if (e.durationMs > 0) e.start + e.durationMs else e.start + 2 * 3_600_000L
                // On air at kick-off + 20 min, having started no more than 90 min before kick-off.
                if (e.start > f.kickoff + 20 * 60_000L || stop < f.kickoff + 20 * 60_000L) continue
                if (e.start < f.kickoff - 90 * 60_000L) continue
                val title = TeamNames.normalise(e.title)
                val text = title + TeamNames.normalise(e.synopsis.orEmpty())
                if (TeamNames.otherSportNorm(title) || TeamNames.notFirstTeam(text)) continue
                val comp = f.competition.keywords.any { text.contains(" $it ") } && !TeamNames.otherLeague(text, f.competition)
                val who = sides.named(text) { comp }
                val label = "Sky guide: ${e.title} (${time.format(Date(e.start))})"
                if (near.size < 6) near += "${channels.first().name}: ${e.title}"
                // "Matchday Live" on a club channel names both teams but is the studio show.
                val show = TeamNames.isMagazineShow(title)
                val score = when {
                    who == TeamNames.Sides.BOTH -> if (show) 50 else 96
                    who != TeamNames.Sides.NONE && comp && !show && !TeamNames.hasVersus(text) -> 74
                    else -> continue
                }
                hits++
                channels.forEach { found.add(it, score, label) }
            }
        }
        Logs.i(TAG, "Sky pass: ${bySid.size} sports channels, ${schedules.values.sumOf { it.size }} listings on $day, $hits hits; around kick-off: ${near.joinToString(" | ")}")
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

        /**
         * How surely the listing [p] is the match [f] being shown, 0 for not at all. [keywords] are
         * the competition's, with a space either side; [onlyGame] when no other of its matches
         * kicks off then.
         */
        fun listingScore(f: Fixture, p: ProgrammeEntity, sides: TeamNames.Sides, keywords: List<String>, onlyGame: Boolean): Int {
            val title = TeamNames.normalise(p.title)
            val text = if (p.description.isNullOrEmpty()) title else title + TeamNames.normalise(p.description)
            val keyword = keywords.any { text.contains(it) }
            val who = sides.named(text) { keyword }
            // Nearly every listing is out here: neither the teams nor the competition.
            if (who == TeamNames.Sides.NONE && !keyword) return 0
            // Same competition name, different game: darts' "Premier League", youth and women's leagues.
            if (TeamNames.otherSportNorm(title) || TeamNames.notFirstTeam(text)) return 0
            // "Premier League Preview Show", "UCL Highlights"… aren't the match.
            val show = TeamNames.isMagazineShow(title)
            if (who == TeamNames.Sides.BOTH) return if (show) BOTH_TEAMS_SHOW else BOTH_TEAMS
            // "Canadian Premier League", "Scottish Premiership" aren't this competition.
            if (show || !keyword || TeamNames.otherLeague(text, f.competition)) return 0
            // A listing for this match starts around kick-off and lasts about a match, not a
            // four-hour "Premier League" block. Up to 75 minutes early: many broadcasters' match
            // block includes the build-up (Viaplay NL: "Premier League" 15:30 for a 16:30 kick-off).
            val matchShaped = p.start in (f.kickoff - 75 * 60_000L)..(f.kickoff + 15 * 60_000L) && p.stop - p.start <= 4 * 3_600_000L
            return when {
                !matchShaped -> 0
                // One of our teams against someone else is a different match (or a replay).
                who != TeamNames.Sides.NONE -> if (TeamNames.hasVersus(text)) 0 else ONE_TEAM
                else -> if (onlyGame) COMPETITION_ONLY else 0
            }
        }
    }
}

object TeamNames {
    /** Extra names guides use for clubs (keys: normalised ESPN display names). */
    private val EXTRA = mapOf(
        "manchester united" to listOf("man utd", "man united", "manchester utd", "man u"),
        "manchester city" to listOf("man city", "manchester c"),
        "tottenham hotspur" to listOf("tottenham", "spurs"),
        "wolverhampton wanderers" to listOf("wolves", "wolverhampton"),
        "brighton hove albion" to listOf("brighton"),
        "nottingham forest" to listOf("nottm forest", "nott m forest", "notts forest"),
        "newcastle united" to listOf("newcastle"),
        "west ham united" to listOf("west ham"),
        "afc bournemouth" to listOf("bournemouth"),
        "leeds united" to listOf("leeds"),
        "crystal palace" to listOf("palace"),
        "sheffield united" to listOf("sheff utd", "sheffield utd"),
        "bayern munich" to listOf("bayern", "bayern munchen", "fc bayern"),
        "internazionale" to listOf("inter", "inter milan", "inter milano"),
        "inter milan" to listOf("inter", "internazionale"),
        "ac milan" to listOf("milan"),
        "paris saint germain" to listOf("psg", "paris sg", "paris st germain", "paris"),
        "atletico madrid" to listOf("atletico", "atletico de madrid", "atleti"),
        "barcelona" to listOf("barca", "fc barcelona"),
        "real madrid" to listOf("real madrid cf"),
        "borussia dortmund" to listOf("dortmund", "bvb"),
        "bayer leverkusen" to listOf("leverkusen", "bayer 04"),
        "rb leipzig" to listOf("leipzig"),
        "eintracht frankfurt" to listOf("frankfurt"),
        "sporting cp" to listOf("sporting", "sporting lisbon", "sporting clube"),
        "psv eindhoven" to listOf("psv"),
        "club brugge" to listOf("brugge", "club bruges"),
        "olympique de marseille" to listOf("marseille", "om"),
        "marseille" to listOf("olympique de marseille"),
        "napoli" to listOf("ssc napoli"),
        "juventus" to listOf("juve"),
        "atalanta" to listOf("atalanta bc"),
        "benfica" to listOf("sl benfica"),
        "fc porto" to listOf("porto"),
        "galatasaray" to listOf("galatasaray sk"),
        "celtic" to listOf("celtic fc"),
        "ajax amsterdam" to listOf("ajax"),
        "slavia prague" to listOf("slavia praha"),
        "fc copenhagen" to listOf("copenhagen", "kobenhavn", "fc kobenhavn"),
        "bodo glimt" to listOf("bodo glimt", "bodoe glimt"),
    )
    private val DROP = setOf("fc", "afc", "cf", "sc", "the")
    /** Too generic to stand alone (would match unrelated programmes). */
    private val AMBIGUOUS = setOf("city", "united", "real", "inter", "paris", "om", "milan", "forest", "palace", "sporting")

    /**
     * Lower case, no accents or punctuation, one space between words and one at each end, so
     * " word " finds a whole word. Nearly every name is plain English letters, which needs none of
     * the Unicode work: those go through a single pass.
     */
    fun normalise(s: String): String {
        val out = StringBuilder(s.length + 8).append(' ')
        for (c in s) when {
            c in 'a'..'z' || c in '0'..'9' -> out.append(c)
            c in 'A'..'Z' -> out.append(c + 32)
            c.code >= 128 -> return normaliseAny(s)
            else -> {
                if (out.last() != ' ') out.append(' ')
                if (c == '+') out.append("plus ")
            }
        }
        if (out.last() != ' ' || out.length == 1) out.append(' ')
        return out.toString()
    }

    private val MARKS = Regex("\\p{M}+")
    private val NOT_WORD = Regex("[^a-z0-9]+")
    internal fun normaliseAny(s: String): String {
        val plain = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(MARKS, "")
            .replace("ø", "o").replace("æ", "ae").replace("ß", "ss").replace("&", " ").replace("+", " plus ")
        return " " + plain.replace(NOT_WORD, " ").trim() + " "
    }

    fun aliases(t: Team): Set<String> {
        val base = listOf(t.name, t.short).map { normalise(it).trim() }
        val set = LinkedHashSet<String>()
        for (b in base) {
            set += b
            set += b.split(' ').filterNot { it in DROP }.joinToString(" ")
            EXTRA[b]?.let { set += it }
        }
        return set.filter { it.length >= 4 || it == "psg" || it == "bvb" || it == "psv" }.toSet()
    }

    /** Whole-word match; generic one-word names ("Inter", "City") only count as part of longer names elsewhere. */
    fun mentions(normalisedText: String, aliases: Set<String>): Boolean =
        aliases.any { a -> a !in AMBIGUOUS && normalisedText.contains(" $a ") }

    /**
     * The two teams of a match, ready to look for in thousands of texts. A name that means other
     * things too ("Inter", "Milan", "Sporting", "Palace") only counts when something else in the
     * text says it's football: the other team, or the competition.
     */
    class Sides(home: Set<String>, away: Set<String>) {
        private class Side(aliases: Set<String>) {
            val sure = aliases.filter { it !in AMBIGUOUS }.map { " $it " }
            val loose = aliases.filter { it in AMBIGUOUS }.map { " $it " }
        }
        private val home = Side(home)
        private val away = Side(away)

        /** Which of the two [text] (normalised) names: [NONE], [HOME], [AWAY] or [BOTH]. [competition] is only asked when it matters. */
        inline fun named(text: String, competition: () -> Boolean): Int {
            val sure = sure(text)
            if (sure == BOTH) return BOTH
            val loose = loose(text, sure)
            if (loose == NONE) return sure
            return if (sure != NONE || competition()) sure or loose else NONE
        }

        @PublishedApi internal fun sure(text: String): Int =
            (if (home.sure.any { text.contains(it) }) HOME else NONE) or (if (away.sure.any { text.contains(it) }) AWAY else NONE)

        /** The sides named only by a common word, once the full name of the other is taken out: "Inter Milan" isn't AC Milan too. */
        @PublishedApi internal fun loose(text: String, sure: Int): Int {
            val h = sure and HOME == 0 && home.loose.isNotEmpty() && said(text, home, away, sure and AWAY != 0)
            val a = sure and AWAY == 0 && away.loose.isNotEmpty() && said(text, away, home, sure and HOME != 0)
            return (if (h) HOME else NONE) or (if (a) AWAY else NONE)
        }

        private fun said(text: String, side: Side, other: Side, otherSure: Boolean): Boolean {
            if (side.loose.none { text.contains(it) }) return false
            if (!otherSure) return true
            val rest = other.sure.sortedByDescending { it.length }.fold(text) { t, name -> t.replace(name, " | ") }
            return side.loose.any { rest.contains(it) }
        }

        /** Either team's name, common words included: for a club's own channel ("Inter TV"). */
        fun either(text: String): Boolean = sure(text) != NONE || (home.loose + away.loose).any { text.contains(it) }

        companion object {
            const val NONE = 0
            const val HOME = 1
            const val AWAY = 2
            const val BOTH = 3
        }
    }

    private val SPORT_WORDS = listOf("sport", "football", "soccer", "futbol", "fussball", "calcio", "bein", "dazn", "espn",
        "tnt", "sky sports", "canal", "eleven", "supersport", "arena", "premier", "laliga", "movistar", "ziggo", "viaplay",
        "nova sport", "polsat", "cosmote", "ssc", "astro", "optus", "stan", "fox", "tsn", "sportsnet", "usa network",
        "peacock", "paramount", "cbs", "nbc", "telemundo", "univision", "tudn", "rmc", "eurosport", "setanta", "match")

    private val OTHER_SPORTS = Regex("""\b(rugby|super league|rhinos|nrl|nfl|nba|nhl|mlb|cricket|darts|pdc|snooker|tennis|golf|boxing|ufc|wwe|f1|motogp|nascar|hockey|basketball|baseball|netball|kabaddi)\b""")
    fun otherSport(name: String) = OTHER_SPORTS.containsMatchIn(normalise(name))
    fun otherSportNorm(normalisedName: String) = OTHER_SPORTS.containsMatchIn(normalisedName)

    /** Other "Premier Leagues" and "premierships" that share a name with the English one. */
    private val OTHER_LEAGUE = Regex("""\b(canadian|scottish|irish|welsh|northern irish|indian|russian|ukrainian|hong kong|saudi|egyptian|nigerian|kenyan|ghana|south african|australian|malaysian|singapore|cypriot|israeli|belarus|kazakh|azerbaijan|armenian|georgian|icelandic|maltese) (premier|super|pro) ?(league|ship)?\b""")
    /** Another country's "Premier League"/"Premiership" — unless that's the competition being looked for. */
    fun otherLeague(normalisedText: String, c: Competition? = null): Boolean =
        OTHER_LEAGUE.findAll(normalisedText).any { m -> !(c == Competition.SCOTTISH_PREM && m.value.startsWith("scottish")) }

    private val MULTI_VIEW = Regex("""\b(multi view|multiview|goal rush|goal zone|goals show|golazo|red zone|redzone)\b""")
    fun isMultiView(normalisedName: String) = MULTI_VIEW.containsMatchIn(normalisedName)

    /** Club TV channels, which only ever show their own club. */
    private val CLUB_CHANNEL = Regex("""\b(mutv|lfc|lfctv|liverpool fc tv|chelsea tv|arsenal tv|spurs tv|tottenham tv|city tv|man city tv|rangers tv|celtic tv|barca tv|real madrid tv|psg tv|juventus tv|milan tv|inter tv|roma tv|lazio style|bayern tv|bvb tv|benfica tv|porto canal|sporting tv|olympique tv|ajax tv|villa tv|avtv|everton tv|newcastle tv|nufc tv|leeds tv|lutv|wolves tv|forest tv|palace tv|hammers tv|whu tv|saints tv|brighton tv|leicester tv|lcfc tv|fulham tv|brentford tv|bournemouth tv|afcb tv|sunderland tv|safc tv|ipswich tv|burnley tv)\b""")
    /** A club's own channel, and the club isn't in this match. */
    fun isOtherClubChannel(ch: ChannelEntity, sides: Sides): Boolean {
        val n = normalise(ch.name)
        val club = CLUB_CHANNEL.containsMatchIn(n) || normalise(ch.groupTitle.orEmpty()).let { it.contains(" team") || it.contains(" club") }
        return club && !sides.either(n)
    }

    private val NOT_FIRST_TEAM = Regex("""\b(u17|u18|u19|u21|u23|under 17|under 18|under 19|under 21|under 23|women|womens|wsl|premier league 2|pl2|youth|academy|futsal|legends|esports|efootball|fifa)\b""")
    /** Youth, women's, legends or e-sports versions of a competition aren't the first-team match. */
    fun notFirstTeam(normalisedText: String) = NOT_FIRST_TEAM.containsMatchIn(normalisedText)

    /** "X v Y", "X vs Y", "X - Y" in normalised text (the dash becomes a double space-free gap, so check the raw-ish forms). */
    fun hasVersus(normalisedText: String) =
        normalisedText.contains(" vs ") || normalisedText.contains(" v ") || normalisedText.contains(" versus ") || normalisedText.contains(" x ")

    private val SHOW_WORDS = Regex("""\b(preview|review|highlights|show|news|classic|classics|rewind|magazine|magazyn|talk|tonight|extra|goals|gameday|matchday live|reaction|countdown|build up|jej wysokosc|studio|resumen|resumo|zusammenfassung|le mag|podsumowanie|skrot|skroty|analisis|debate|el chiringuito)\b""")
    fun isMagazineShow(normalisedTitle: String) = SHOW_WORDS.containsMatchIn(normalisedTitle)

    private val REPLAY = Regex("""\b(replay|replays|vod|24 7|highlights|classic|classics|rewind)\b""")
    /** Replay / VOD / 24-7 loops: never the live match. */
    fun isReplay(ch: ChannelEntity) = REPLAY.containsMatchIn(normalise(ch.name + " " + ch.groupTitle.orEmpty()))

    private val FEED_NUMBER = Regex(""" (\d{1,2}) (?:uhd |fhd |hd |sd |4k |1080p |720p |50fps )*$""")
    /** The feed number in "optus sport 8 fhd", "hub premier 10", "peacock event 3". */
    fun feedNumber(normalisedName: String): Int? = FEED_NUMBER.find(normalisedName)?.groupValues?.get(1)?.toIntOrNull()

    /** "Peacock | Event 3" / "Peacock Event 3" for broadcaster [key]. */
    fun isEventChannelOf(name: String, key: String): Boolean = isEventChannelOfNorm(normalise(name), key)
    fun isEventChannelOfNorm(n: String, key: String): Boolean = n.contains(" $key ") && n.contains(" event ") && feedNumber(n) != null

    private val DATE = Regex("""(?<!\d)(\d{1,2})[/.](\d{1,2})(?![\d:])""")
    /** A date like "31/10" or "31.10" in a channel name. */
    fun dateIn(name: String, year: Int): java.time.LocalDate? {
        val m = DATE.find(name) ?: return null
        return runCatching { java.time.LocalDate.of(year, m.groupValues[2].toInt(), m.groupValues[1].toInt()) }.getOrNull()
    }

    private val NETWORK_SUFFIX = setOf("hd", "fhd", "uhd", "4k", "us", "usa", "east", "west", "sports", "network", "1", "2", "3", "4")
    /** [name] is the broadcaster [key] itself, maybe with a quality/region suffix. */
    fun isNetwork(name: String, key: String): Boolean {
        val n = normalise(name.substringAfterLast('|')).trim()
        if (!n.startsWith(key)) return false
        val rest = n.removePrefix(key).trim().split(' ').filter { it.isNotEmpty() }
        return rest.size <= 2 && rest.all { it in NETWORK_SUFFIX }
    }

    fun isSportsChannel(ch: ChannelEntity, lenient: Boolean = false): Boolean {
        val text = normalise(ch.name + " " + ch.groupTitle.orEmpty())
        return lenient || SPORT_WORDS.any { text.contains(it) }
    }
}
