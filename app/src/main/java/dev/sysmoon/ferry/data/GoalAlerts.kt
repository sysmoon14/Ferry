package dev.sysmoon.ferry.data

import dev.sysmoon.ferry.Logs
import dev.sysmoon.ferry.player.NowPlaying
import dev.sysmoon.ferry.player.PlayerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

/** A goal in a My teams match, or one that has been taken away again. [fixture] has the score as it now stands. */
data class Goal(
    val fixture: Fixture,
    /** One of My teams scored it (or, when it's [ruledOut], had scored it). */
    val ours: Boolean,
    val team: Team,
    val scorer: String? = null,
    val minute: String? = null,
    val ruledOut: Boolean = false,
) {
    val score: String get() = "${fixture.home.short} ${fixture.homeScore} – ${fixture.awayScore} ${fixture.away.short}"
}

/** What has happened in a match between two looks at it, or null when the score is the same. */
internal fun goalBetween(before: Fixture, after: Fixture, myTeams: Set<String>): Goal? {
    if (before.state != MatchState.LIVE && before.state != MatchState.UPCOMING) return null
    if (after.state != MatchState.LIVE && after.state != MatchState.FINISHED) return null
    val home = (after.homeScore?.toIntOrNull() ?: return null) - (before.homeScore?.toIntOrNull() ?: 0)
    val away = (after.awayScore?.toIntOrNull() ?: return null) - (before.awayScore?.toIntOrNull() ?: 0)
    if (home == 0 && away == 0) return null
    val ruledOut = home + away < 0 || (home <= 0 && away <= 0)
    // Both sides within a minute: the one the match report has last.
    val last = after.goals.lastOrNull()
    val team = when {
        ruledOut -> if (home < 0) after.home else after.away
        home > 0 && away > 0 -> if (last?.teamId == after.away.id) after.away else after.home
        else -> if (home > 0) after.home else after.away
    }
    val told = last?.takeIf { !ruledOut && it.teamId == team.id }
    return Goal(after, team.id in myTeams, team, told?.let { it.scorer + when { it.own -> " (own goal)"; it.penalty -> " (pen)"; else -> "" } }, told?.minute, ruledOut)
}

/** What a guide calls a match when it doesn't say which. */
private val VAGUE = Regex(" (?:football|soccer|futbol|fussball|calcio|live|match|matchday|super sunday|snf|mnf|fnf|derby|sport|sports) ")
private val NOTHING_KNOWN = Regex("^ (?:no|tba|tbc|to be|unknown|programme|program) ")

/**
 * Whether [f] could be what's on. The picture is usually a while behind the score, so a goal must
 * never be said over the match itself: only something that is clearly another programme counts as
 * not being it.
 */
internal fun mayBeWatching(f: Fixture, on: NowPlaying): Boolean {
    val channel = on.channel ?: return false
    val sides = TeamNames.Sides(TeamNames.aliases(f.home), TeamNames.aliases(f.away))
    val names = listOfNotNull(channel, on.stream).map { TeamNames.normalise(it.name) }
    if (names.any { sides.named(it) { true } != TeamNames.Sides.NONE }) return true
    val shown = listOfNotNull(channel, on.stream)
    val sports = shown.any { TeamNames.isSportsChannel(it) }
    // Matches are on these too, among everything else.
    val freeToAir = shown.any { MatchFinder.FREE_TO_AIR.containsMatchIn(it.name) || MatchFinder.FREE_TO_AIR.containsMatchIn(it.displayName) }
    val p = on.now ?: return sports || freeToAir
    if (MatchFinder.listingScore(f, p, sides, onlyGame = false) > 0) return true
    val c = f.competition
    val title = TeamNames.normalise(p.title)
    val text = title + TeamNames.normalise(p.description.orEmpty())
    if (TeamNames.otherSportNorm(title, c)) return false
    // Its opponents may go by a name that isn't known here.
    if (sides.named(title) { true } != TeamNames.Sides.NONE) return true
    val during = p.start <= f.kickoff + 15 * 60_000L && p.stop > f.kickoff
    val either = sides.named(text) { c.isNamed(text) }
    if (during && either != TeamNames.Sides.NONE) return true
    if (names.any { " news " in it || TeamNames.otherSportNorm(it, c) }) return false
    // Its times can be out, or it can run late.
    if (either == TeamNames.Sides.BOTH || sports && either != TeamNames.Sides.NONE) return true
    // Two other teams.
    if (TeamNames.hasVersus(text)) return false
    if (c.isNamed(text) || c.isHinted(title)) return true
    // A sports channel, and nothing says it's something else.
    if (sports) return true
    return freeToAir && !TeamNames.isMagazineShow(title) && (VAGUE.containsMatchIn(title) || NOTHING_KNOWN.containsMatchIn(title) || title in names)
}

/**
 * What has been on lately, a channel at a time. A match can run on after its slot (extra time, a
 * late start), when the guide has moved on to the news: while the channel stays the same, whatever
 * it was showing may still be on.
 */
internal class WatchedLately {
    private class Shown(val on: NowPlaying, var until: Long = Long.MAX_VALUE)
    private class Stay(val from: Long, var to: Long = Long.MAX_VALUE) { val shown = ArrayList<Shown>() }
    private val stays = ArrayDeque<Stay>()

    @Synchronized fun put(on: NowPlaying, now: Long) {
        val last = stays.lastOrNull()
        last?.shown?.lastOrNull()?.until = now
        val stay = if (last != null && last.shown.last().on.channel?.id == on.channel?.id) last else {
            last?.to = now
            Stay(now).also { stays += it }
        }
        stay.shown += Shown(on)
        stays.removeAll { now - it.to > LATELY_MS }
        stay.shown.removeAll { now - it.until > LONGEST_MS }
    }

    /** On now, or until a few minutes ago: whoever goes back to it hasn't seen what has happened since. */
    @Synchronized fun any(kickoff: Long, now: Long, watching: (NowPlaying) -> Boolean): Boolean = stays.any { stay ->
        // Passing it on the way through the channels isn't watching.
        (stay === stays.last() || now - stay.to in 0..LATELY_MS && stay.to - stay.from >= WATCHED_MS) &&
            stay.shown.any { it.until > kickoff && watching(it.on) }
    }

    private companion object {
        const val LATELY_MS = 5 * 60_000L
        const val WATCHED_MS = 20_000L
        const val LONGEST_MS = 4 * 3_600_000L
    }
}

/**
 * Says when there's a goal in one of My teams' matches while something else is on, and never when
 * that match is, or may be, what's being watched or was a few minutes ago. Off until it's
 * turned on, and nothing is asked for unless Ferry is on screen. Then each competition is looked at
 * once, and again every minute only while one of My teams is playing in it.
 */
class GoalAlerts(
    private val settings: Settings,
    private val football: FootballData,
    private val player: PlayerController,
    private val picks: FootballPicks,
    visible: StateFlow<Boolean>,
    private val scope: CoroutineScope,
) {
    private val _waiting = MutableStateFlow<List<Goal>>(emptyList())
    /** To be shown, one after another. */
    val waiting: StateFlow<List<Goal>> = _waiting.asStateFlow()
    fun shown(goal: Goal) = _waiting.update { list -> list.filterNot { it === goal } }

    private val watched = WatchedLately()

    private data class Wanted(val on: Boolean, val teams: Set<String>, val competitions: Set<String>)

    init {
        scope.launch {
            player.state.distinctUntilChangedBy { listOf(it.channel?.id, it.stream?.id, it.now?.start, it.now?.title) }.collect { on ->
                watched.put(on, System.currentTimeMillis())
                // Over to the match with the note still up: it goes before it's read.
                _waiting.update { list -> list.filterNot { isWatching(it.fixture, on) } }
            }
        }
        scope.launch {
            combine(settings.goalAlerts, settings.myTeams, settings.competitions, visible) { on, teams, comps, seen -> Wanted(on && seen && teams.isNotEmpty(), teams, comps) }
                .distinctUntilChanged().collectLatest { w ->
                    _waiting.value = emptyList()
                    if (!w.on) return@collectLatest
                    delay(START_MS) // the picture comes first
                    watch(w)
                }
        }
    }

    private class Seen(val at: Long, val fixture: Fixture)

    private suspend fun watch(w: Wanted) {
        val competitions = Competition.enabled(w.competitions)
        val known = HashMap<Competition, List<Fixture>>()
        val next = HashMap<Competition, Long>()
        val seen = HashMap<String, Seen>()
        while (true) {
            for (c in competitions) {
                val now = System.currentTimeMillis()
                if ((next[c] ?: 0) > now) continue
                // A match that goes past midnight is still yesterday's.
                val late = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).hour < 4
                val from = FootballData.today().minusDays(if (late) 1 else 0)
                val days = if (late) 1 else 0
                fun mine(all: List<Fixture>) = all.filter { it.home.id in w.teams || it.away.id in w.teams }
                try {
                    val before = known[c] ?: mine(football.saved(c, from, days).orEmpty())
                    val near = nextScoresIn(before, now) <= NEAR_MS
                    val answer = football.refresh(c, from, days, scoresMaxAge = if (near) 45_000L else 30 * 60_000L)
                    if (answer.known) known[c] = mine(answer.fixtures)
                    for (f in known[c].orEmpty()) {
                        val last = seen.put(f.id, Seen(now, f)) ?: continue
                        // After a gap it's old news.
                        if (now - last.at > STALE_MS || answer.error != null) continue
                        goalBetween(last.fixture, f, w.teams)?.let(::tell)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logs.w("Football", "Goal alerts: couldn't look at ${c.label}: ${e.message}")
                }
                val list = known[c].orEmpty()
                val going = list.any { it.isAhead(now) }
                next[c] = now + if (going) nextScoresIn(list, now) else REST_MS
            }
            delay(((next.values.minOrNull() ?: 0) - System.currentTimeMillis()).coerceIn(5_000L, REST_MS))
        }
    }

    private fun tell(goal: Goal) {
        val f = goal.fixture
        if (isWatching(f, player.state.value) || watched.any(f.kickoff, System.currentTimeMillis()) { isWatching(f, it) }) {
            Logs.i("Football", "Not said, as it may be what's on: ${f.title}")
            return
        }
        Logs.i("Football", "${if (goal.ruledOut) "Ruled out" else "Goal"}: ${goal.score}")
        // Only the latest word on a match.
        _waiting.update { list -> list.filterNot { it.fixture.id == goal.fixture.id } + goal }
        // If something was in the way all this time, it's old news.
        scope.launch { delay(WAIT_MS); shown(goal) }
    }

    private fun isWatching(f: Fixture, on: NowPlaying): Boolean =
        listOfNotNull(on.channel?.id, on.stream?.id).any { picks.isShowing(f, it) } || mayBeWatching(f, on)

    private companion object {
        const val START_MS = 15_000L
        const val NEAR_MS = 60_000L
        const val WAIT_MS = 60_000L
        const val STALE_MS = 4 * 60_000L
        const val REST_MS = 3 * 3_600_000L
    }
}
