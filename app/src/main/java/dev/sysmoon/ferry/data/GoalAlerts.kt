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

/**
 * Says when there's a goal in one of My teams' matches while something else is on. Off until it's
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

    private data class Wanted(val on: Boolean, val teams: Set<String>, val competitions: Set<String>)

    init {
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
        if (isWatching(goal.fixture, player.state.value)) return // the picture is a little behind the score: don't spoil it
        Logs.i("Football", "${if (goal.ruledOut) "Ruled out" else "Goal"}: ${goal.score}")
        // Only the latest word on a match.
        _waiting.update { list -> list.filterNot { it.fixture.id == goal.fixture.id } + goal }
        // If something was in the way all this time, it's old news.
        scope.launch { delay(WAIT_MS); shown(goal) }
    }

    private fun isWatching(f: Fixture, on: NowPlaying): Boolean {
        val channel = on.channel ?: return false
        if (picks.isShowing(f, channel.id)) return true
        val sides = TeamNames.Sides(TeamNames.aliases(f.home), TeamNames.aliases(f.away))
        return on.now?.let { MatchFinder.listingScore(f, it, sides, onlyGame = false) >= MatchFinder.ONE_TEAM } == true ||
            sides.named(TeamNames.normalise(channel.name)) { true } == TeamNames.Sides.BOTH
    }

    private companion object {
        const val START_MS = 15_000L
        const val NEAR_MS = 60_000L
        const val WAIT_MS = 60_000L
        const val STALE_MS = 4 * 60_000L
        const val REST_MS = 3 * 3_600_000L
    }
}
