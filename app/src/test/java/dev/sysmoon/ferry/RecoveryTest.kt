package dev.sysmoon.ferry

import dev.sysmoon.ferry.player.Recovery
import dev.sysmoon.ferry.player.Recovery.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecoveryTest {
    private var now = 1_000_000L
    private val r = Recovery { now }

    @Test
    fun restartsTheSameStreamFirstWhenItHadBeenPlaying() {
        r.tuned(3, 0)
        assertEquals(Action.RestartSame, r.onFailure(hadStarted = true))
        assertEquals(0, r.index)
    }

    @Test
    fun movesOnWhenAStreamNeverStarted() {
        r.tuned(3, 0)
        assertEquals(Action.Switch(1), r.onFailure(hadStarted = false))
        assertEquals(Action.Switch(2), r.onFailure(hadStarted = false))
        // Every stream tried: a round from the best one, then give up after three rounds.
        assertEquals(Action.RetryRound, r.onFailure(hadStarted = false))
        assertEquals(0, r.index)
        assertEquals(Action.Switch(1), r.onFailure(hadStarted = false))
        assertEquals(Action.Switch(2), r.onFailure(hadStarted = false))
        assertEquals(Action.RetryRound, r.onFailure(hadStarted = false))
        r.onFailure(false); r.onFailure(false)
        assertEquals(Action.RetryRound, r.onFailure(hadStarted = false))
        r.onFailure(false); r.onFailure(false)
        assertEquals(Action.GiveUp, r.onFailure(hadStarted = false))
    }

    @Test
    fun threeRestartsAMinuteThenTheNextStream() {
        r.tuned(2, 0)
        repeat(3) { assertEquals(Action.RestartSame, r.onFailure(hadStarted = true)) }
        assertEquals(Action.Switch(1), r.onFailure(hadStarted = true))
        // A minute later restarts are allowed again.
        now += 61_000
        assertEquals(Action.RestartSame, r.onFailure(hadStarted = true))
    }

    @Test
    fun wrapsRoundFromTheStreamItStartedOn() {
        r.tuned(3, 2)
        assertEquals(Action.Switch(0), r.onFailure(hadStarted = false))
        assertEquals(Action.Switch(1), r.onFailure(hadStarted = false))
    }

    @Test
    fun playingSteadilyResetsTheRound() {
        r.tuned(2, 0)
        assertEquals(Action.Switch(1), r.onFailure(hadStarted = false))
        r.stable()
        assertEquals(Action.Switch(0), r.onFailure(hadStarted = false))
    }

    @Test
    fun singleStreamRetriesThenGivesUp() {
        r.tuned(1, 0)
        assertEquals(Action.RetryRound, r.onFailure(hadStarted = false))
        assertEquals(Action.RetryRound, r.onFailure(hadStarted = false))
        assertEquals(Action.RetryRound, r.onFailure(hadStarted = false))
        assertEquals(Action.GiveUp, r.onFailure(hadStarted = false))
        r.stable()
        assertEquals("after playing steadily, afresh", Action.RetryRound, r.onFailure(hadStarted = false))
    }

    @Test
    fun manySlowStreamsAreGivenUpOnToo() {
        // Six streams at four seconds each: three rounds take over a minute, which used to go on for ever.
        r.tuned(6, 0)
        val actions = generateSequence { now += 4_000; r.onFailure(hadStarted = false) }.takeWhile { it != Action.GiveUp }.take(100).toList()
        assertEquals(23, actions.size)
        assertEquals(3, actions.count { it == Action.RetryRound })
    }

    @Test
    fun anAccountInUseIsAskedAFewTimesNotEveryStream() {
        r.tuned(6, 2)
        val all = (0..5).toSet()
        repeat(Recovery.MAX_WAITS) { assertEquals(Action.Wait, r.onBusy(all)) }
        assertEquals(Action.GiveUp, r.onBusy(all))
        assertEquals("the stream chosen, all along", 2, r.index)
        assertEquals("the backstop's one more go", Action.GiveUp, r.onBusy(all))
        r.tuned(6, 2)
        assertEquals(Action.Wait, r.onBusy(all))
    }

    @Test
    fun anAccountInUseLeavesTheOtherAccounts() {
        r.tuned(4, 0)
        assertEquals("0 to 2 are the same account's", Action.Switch(3), r.onBusy(setOf(0, 1, 2)))
        assertEquals(Action.Wait, r.onBusy(setOf(3)))
        r.stable()
        assertEquals(Action.Switch(0), r.onBusy(setOf(3)))
    }

    @Test
    fun backstopRetunesSameThenNextAtMostFourTimes() {
        r.tuned(2, 0)
        assertEquals(Action.RestartSame, r.onBackstop())
        assertEquals(Action.Switch(1), r.onBackstop())
        assertEquals(Action.Switch(0), r.onBackstop())
        assertEquals(Action.Switch(1), r.onBackstop())
        assertNull(r.onBackstop())
        now += 10 * 60_000 + 1
        assertEquals(Action.RestartSame, r.onBackstop())
    }

    @Test
    fun backstopOnASingleStreamAlwaysRetunesIt() {
        r.tuned(1, 0)
        assertEquals(Action.RestartSame, r.onBackstop())
        assertEquals(Action.RestartSame, r.onBackstop())
    }

    @Test
    fun everyStreamFailingRetriesThreeRoundsThenGivesUp() {
        r.tuned(2, 0)
        repeat(Recovery.MAX_ROUNDS) {
            assertEquals(Action.Switch(1), r.onFailure(hadStarted = false))
            assertEquals(Action.RetryRound, r.onFailure(hadStarted = false))
            assertEquals("a new round starts from the best stream", 0, r.index)
        }
        assertEquals(Action.Switch(1), r.onFailure(hadStarted = false))
        assertEquals(Action.GiveUp, r.onFailure(hadStarted = false))
    }

    @Test
    fun restartAllowanceComesBackAfterAMinute() {
        r.tuned(2, 0)
        repeat(Recovery.MAX_SAME_RESTARTS) { assertEquals(Action.RestartSame, r.onFailure(hadStarted = true)) }
        assertEquals(Action.Switch(1), r.onFailure(hadStarted = true))
        now += 61_000
        assertEquals("a drop a minute later restarts the stream it's on", Action.RestartSame, r.onFailure(hadStarted = true))
        assertEquals(1, r.index)
    }

    @Test
    fun backstopAllowanceComesBackAfterTenMinutes() {
        r.tuned(1, 0)
        repeat(Recovery.MAX_BACKSTOPS) { assertEquals(Action.RestartSame, r.onBackstop()) }
        assertNull(r.onBackstop())
        now += 10 * 60_000 + 1
        assertEquals(Action.RestartSame, r.onBackstop())
    }

    @Test
    fun tuningAnotherChannelForgetsTheLastOnesFailures() {
        r.tuned(3, 0)
        r.onFailure(hadStarted = false)
        r.onFailure(hadStarted = false)
        r.tuned(3, 2)
        assertEquals(2, r.index)
        assertEquals("starts from the stream after the one picked, wrapping", Action.Switch(0), r.onFailure(hadStarted = false))
    }
}
