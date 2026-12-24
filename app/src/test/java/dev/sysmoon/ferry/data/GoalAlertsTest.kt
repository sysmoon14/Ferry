package dev.sysmoon.ferry.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoalAlertsTest {
    private fun look(state: String, home: Int, away: Int, details: String = "") = FootballData.parseScoreboard("""
        {"events":[{"id":"1","date":"2026-12-26T15:00Z","status":{"type":{"state":"$state","shortDetail":"x"}},"competitions":[{"competitors":[
          {"homeAway":"home","score":"$home","team":{"id":"364","displayName":"Liverpool"}},
          {"homeAway":"away","score":"$away","team":{"id":"363","displayName":"Chelsea"}}],"details":[$details]}]}]}""", Competition.PREMIER_LEAGUE).single()

    private fun goal(team: String, who: String, minute: String, more: String = "") =
        """{"type":{"text":"Goal"},"clock":{"displayValue":"$minute"},"team":{"id":"$team"},"scoringPlay":true$more,"athletesInvolved":[{"displayName":"$who Full","shortName":"$who"}]}"""

    private val mine = setOf("364")

    @Test fun aGoalSaysWhoAndWhen() {
        val g = goalBetween(look("in", 0, 0), look("in", 1, 0, goal("364", "M. Salah", "23'")), mine)!!
        assertTrue(g.ours)
        assertEquals("Liverpool 1 – 0 Chelsea", g.score)
        assertEquals("M. Salah", g.scorer); assertEquals("23'", g.minute)
        // The other side's goal in my team's match counts too, but isn't ours.
        val theirs = goalBetween(look("in", 1, 0), look("in", 1, 1, goal("364", "M. Salah", "23'") + "," + goal("363", "C. Palmer", "40'", ",\"penaltyKick\":true")), mine)!!
        assertFalse(theirs.ours); assertEquals("Chelsea", theirs.team.name); assertEquals("C. Palmer (pen)", theirs.scorer)
    }

    @Test fun nothingNewSaysNothing() {
        assertEquals(null, goalBetween(look("in", 1, 0), look("in", 1, 0), mine))
        assertEquals(null, goalBetween(look("pre", 0, 0), look("in", 0, 0), mine))
        // A result that was already in, whatever is corrected afterwards.
        assertEquals(null, goalBetween(look("post", 1, 0), look("post", 2, 0), mine))
    }

    @Test fun theFirstAndLastMinutesCount() {
        assertTrue(goalBetween(look("pre", 0, 0), look("in", 1, 0), mine)!!.ours)
        assertEquals("Liverpool 2 – 1 Chelsea", goalBetween(look("in", 1, 1), look("post", 2, 1), mine)!!.score)
    }

    @Test fun aGoalTakenAwayIsSaid() {
        val g = goalBetween(look("in", 1, 0, goal("364", "M. Salah", "23'")), look("in", 0, 0), mine)!!
        assertTrue(g.ruledOut); assertTrue(g.ours); assertEquals(null, g.scorer)
        assertEquals("Liverpool 0 – 0 Chelsea", g.score)
    }

    @Test fun theReportCanLagBehindTheScore() {
        // The score has gone up, but the last goal it lists is still the other side's.
        val g = goalBetween(look("in", 0, 1, goal("363", "C. Palmer", "10'")), look("in", 1, 1, goal("363", "C. Palmer", "10'")), mine)!!
        assertEquals("Liverpool", g.team.name); assertEquals(null, g.scorer)
    }

    @Test fun ownGoalsAndShootOuts() {
        val f = look("in", 1, 0, goal("364", "R. James", "5'", ",\"ownGoal\":true") + "," + goal("364", "M. Salah", "120'", ",\"shootout\":true"))
        assertEquals(1, f.goals.size)
        assertEquals("R. James (own goal)", goalBetween(look("in", 0, 0), f, mine)!!.scorer)
    }

    private fun on(channel: String, title: String?, about: String? = null, group: String = "UK | Entertainment", from: Int = 0, minutes: Int = 120): dev.sysmoon.ferry.player.NowPlaying {
        val f = look("in", 0, 0)
        return dev.sysmoon.ferry.player.NowPlaying(
            channel = ChannelEntity(id = "c", sourceId = 1, name = channel, tvgId = "c", logo = null, groupTitle = group, streamUrl = "", position = 0, number = null),
            now = title?.let { ProgrammeEntity(channelKey = "c", start = f.kickoff + from * 60_000L, stop = f.kickoff + (from + minutes) * 60_000L, title = it, description = about, sourceId = 1) },
        )
    }
    private fun quiet(on: dev.sysmoon.ferry.player.NowPlaying) = mayBeWatching(look("in", 0, 0), on)

    @Test fun neverOverTheMatchItself() {
        for (o in listOf(
            on("Sky Sports Main Event", "Live PL: Liverpool v Chelsea", from = -30),
            on("Sky Sports Main Event", "Live Premier League", "Liverpool take on Chelsea at Anfield."),
            on("TNT Sports 1", "Live Premier League Football"), on("TNT Sports 1", "Live: Premier League", from = 60, minutes = 60),
            on("Sky Sports Premier League", "Super Sunday"), on("Sky Sports Football", "Live Football"),
            on("Sky Sports Main Event", null), on("ITV1 HD", null), on("beIN Sports 1", "No information available"), on("DAZN 1", "DAZN 1"),
            on("Event 14: Liverpool vs Chelsea", null, group = "PPV"), on("LIVERPOOL FC 1080p", "Something"),
            on("NBC Sports", "Liverpool v The Pensioners"), on("BBC One", "Match of the Day Live", "FA Cup or Premier League action."),
            on("TNT Sports 1", "Premier League Tonight"),
            // The guide has it starting an hour late.
            on("TNT Sports 1", "Live Football", "Liverpool v Chelsea in the Premier League.", from = 60), on("BBC One", "Live Sport", "Liverpool v Chelsea.", from = 60), on("Polsat Sport 1", "Pi\u0142ka no\u017cna: Liga angielska"), on("Sky Sports Main Event", "Boxing Day Special"),
        )) assertTrue("${o.channel?.name}: ${o.now?.title}", quiet(o))
    }

    @Test fun butOverAnythingThatClearlyIsnt() {
        for (o in listOf(
            on("BBC One", "EastEnders"), on("Film4", "The Italian Job"), on("CBeebies", null, group = "UK | Kids"),
            on("Sky Sports Main Event", "Live PL: Arsenal v Everton"), on("TNT Sports 2", "Live Premier League", "Arsenal v Everton at the Emirates."),
            on("Sky Sports F1", "Live Formula 1"), on("Sky Sports Cricket", "Live Test Cricket"), on("Sky Sports News", "Sports Desk"),
            on("TNT Sports 4", "Live MotoGP"), on("ITV1", "The Chase"), on("Dave", "Would I Lie to You?"), on("BBC One", "BBC News at Six", "The headlines from Liverpool.", from = 180, minutes = 30),
        )) assertFalse("${o.channel?.name}: ${o.now?.title}", quiet(o))
        assertFalse(mayBeWatching(look("in", 0, 0), dev.sysmoon.ferry.player.NowPlaying()))
    }

    /** Minutes since kick-off, and what was put on then. The answer is whether a goal at [at] is kept quiet. */
    private fun quietAt(at: Double, vararg shown: Pair<Double, dev.sysmoon.ferry.player.NowPlaying>): Boolean {
        val f = look("in", 0, 0)
        val lately = WatchedLately()
        fun ms(m: Double) = f.kickoff + (m * 60_000).toLong()
        for ((m, o) in shown) lately.put(o, ms(m))
        return lately.any(f.kickoff, ms(at)) { mayBeWatching(f, it) }
    }
    private fun other() = on("Film4", "The Italian Job").let { it.copy(channel = it.channel!!.copy(id = "film")) }

    @Test fun aMatchThatRunsOnIsStillOn() {
        val match = on("BBC One", "Live: Liverpool v Chelsea"); val news = on("BBC One", "BBC News at Ten")
        assertTrue(quietAt(115.0, 0.0 to match, 105.0 to news))
        assertTrue(quietAt(140.0, 0.0 to match, 105.0 to news, 135.0 to on("BBC One", "Weather")))
        // And for a few minutes after leaving it, even then.
        assertTrue(quietAt(118.0, 0.0 to match, 105.0 to news, 115.0 to other()))
        assertFalse(quietAt(121.0, 0.0 to match, 105.0 to news, 115.0 to other()))
        // What was on before kick-off doesn't matter.
        assertFalse(quietAt(20.0, -120.0 to on("BBC One", "Live Premier League Football"), -5.0 to news))
    }

    @Test fun leftJustNow() {
        val match = on("Sky Sports Main Event", "Live: Liverpool v Chelsea")
        assertTrue(quietAt(34.0, 0.0 to match, 30.0 to other()))
        assertFalse(quietAt(36.0, 0.0 to match, 30.0 to other()))
        // Only passed on the way through the channels.
        assertFalse(quietAt(31.0, 0.0 to other(), 30.0 to match, 30.1 to other()))
        assertTrue(quietAt(31.0, 0.0 to other(), 30.0 to match))
        assertFalse(quietAt(31.0))
    }
}
