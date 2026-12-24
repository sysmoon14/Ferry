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
}
