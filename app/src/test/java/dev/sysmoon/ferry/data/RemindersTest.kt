package dev.sysmoon.ferry.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemindersTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val now = 1_800_000_000_000L

    private fun one(title: String, start: Long, key: String = "news.uk", rule: String? = null) =
        Reminder("id", key, start, start + hour, title, "News", rule = rule)
    private fun programme(title: String, start: Long) =
        ProgrammeEntity(channelKey = "news.uk", start = start, stop = start + hour, title = title, description = null, sourceId = 1)

    // ---- Two due together

    @Test fun twoDueTogetherAreShownOneAfterTheOther() {
        val q = DueQueue()
        val a = one("A", now); val b = one("B", now, key = "film.uk")
        q.add(listOf(a, b))
        assertEquals(a, q.current(now))
        q.answered(a.key)
        assertEquals(b, q.current(now))
        q.answered(b.key)
        assertNull(q.current(now))
    }

    @Test fun oneThatIsOverIsNotShown() {
        val q = DueQueue()
        val a = one("A", now); val b = one("B", now + 30 * minute, key = "film.uk")
        q.add(listOf(a, b))
        assertEquals(b, q.current(now + 70 * minute))
    }

    @Test fun whoeverTakesThemTakesThemAll() {
        val q = DueQueue()
        val a = one("A", now); val b = one("B", now, key = "film.uk"); val over = one("C", now - 2 * hour, key = "old.uk")
        q.add(listOf(over, a, b)); q.add(listOf(a)) // the same one twice is one
        assertEquals(listOf(a, b), q.take(now))
        assertNull(q.current(now))
        assertEquals(emptyList<Reminder>(), q.take(now))
    }

    @Test fun oneShownLateStaysTwoMinutes() {
        // Seen on time: gone two minutes after the start, as ever.
        assertEquals(now + 2 * minute, goneBy(start = now, firstShown = now - 2 * minute, after = 2 * minute))
        // The banner over the picture: 45 seconds after.
        assertEquals(now + 45_000, goneBy(start = now, firstShown = now - 2 * minute, after = 45_000))
        // Ferry opened twenty minutes in: it used to vanish as it appeared.
        assertEquals(now + 22 * minute, goneBy(start = now, firstShown = now + 20 * minute, after = 2 * minute))
        assertEquals(now + 22 * minute, goneBy(start = now, firstShown = now + 20 * minute, after = 45_000))
        val q = DueQueue()
        val a = one("A", now)
        q.add(listOf(a))
        assertEquals(now + 5, q.firstShown(a, now + 5))
        assertEquals(now + 5, q.firstShown(a, now + 500)) // the first time is what counts
    }

    // ---- Every episode

    private val rule = ReminderRule("id", "news.uk", "The Evening Show", "News")

    @Test fun theSameShowUnderItsDifferentLabels() {
        for (t in listOf("The Evening Show", "New: The Evening Show", "The Evening Show ᴺᵉʷ", "The Evening Show (R)", "the evening show", "The Evening Show S2 E14", "The Evening Show (S02E15)", "Live: The Evening Show ᴸᶦᵛᵉ")) {
            assertEquals(t, "the evening show", ReminderRule.showName(t))
        }
        assertFalse(ReminderRule.showName("The Evening Show Extra") == "the evening show")
        assertEquals("newsnight", ReminderRule.showName("Newsnight"))
        assertEquals("ᴺᵉʷ", ReminderRule.showName("ᴺᵉʷ")) // nothing but a label: better that than every programme
    }

    @Test fun aRuleFindsEachLaterShowing() {
        val listings = listOf(
            programme("The Evening Show", now + minute), // about to start: this one's too late
            programme("The Late Film", now + 2 * hour),
            programme("New: The Evening Show", now + 24 * hour),
            programme("The Evening Show Extra", now + 25 * hour),
            programme("The Evening Show", now + 48 * hour),
        )
        val found = rule.showings(listings, now)
        assertEquals(listOf(now + 24 * hour, now + 48 * hour), found.map { it.start })
        assertTrue(found.all { it.rule == rule.key && it.channelId == "id" && it.channelName == "News" })
        // One cancelled by itself stays cancelled.
        val without = skipping(listOf(rule), listOf(found[0])).single()
        assertEquals(listOf(now + 48 * hour), without.showings(listings, now).map { it.start })
    }

    @Test fun anHourlyProgrammeIsKeptToAFew() {
        val listings = (1..100).map { programme("The Evening Show", now + it * hour) }
        assertEquals(ReminderRule.MOST, rule.showings(listings, now).size)
        assertEquals(now + hour, rule.showings(listings, now).first().start)
    }

    @Test fun rulesNeitherDoubleNorDisturbWhatIsThere() {
        val single = one("The Evening Show", now + 24 * hour)
        val other = one("The Late Film", now + 30 * hour)
        val gone = one("The Evening Show", now + 40 * hour, rule = rule.key) // has left the listings
        val soon = one("The Evening Show", now + minute, rule = rule.key) // about to go off
        val wanted = listOf(one("The Evening Show", now + 24 * hour, rule = rule.key), one("The Evening Show", now + 48 * hour, rule = rule.key))
        val list = withRule(listOf(soon, single, other, gone), rule.key, wanted, now)
        assertEquals(listOf(soon, single, other, wanted[1]), list)
        assertEquals(list, withRule(list, rule.key, wanted, now)) // and again changes nothing
    }

    @Test fun aRuleIsForOneChannel() {
        assertTrue(rule.covers("news.uk", "New: The Evening Show"))
        assertFalse(rule.covers("film.uk", "The Evening Show"))
        assertFalse(ReminderRule(title = "Every My teams match").covers("", ""))
    }

    // ---- Matches

    private fun team(id: String) = Team(id, "Club $id", "Club $id", "", null)
    private fun match(id: String, kickoff: Long, home: String = "1", away: String = "2", state: MatchState = MatchState.UPCOMING) =
        Fixture(id, Competition.PREMIER_LEAGUE, kickoff, team(home), team(away), state, "", null, null, emptyList())
    private val everyMatch = ReminderRule(title = "Every My teams match")

    @Test fun matchRemindersFollowTheKickOff() {
        val set = listOf(Reminder.of(match("m1", now + 24 * hour)), Reminder.of(match("m2", now + 25 * hour)), one("Film", now + 26 * hour))
        val list = withFixtures(set, listOf(match("m1", now + 27 * hour), match("m2", now + 25 * hour, state = MatchState.OFF)), null, emptySet(), now)
        // The first has moved, the second is off, and the programme is no concern of the fixtures.
        assertEquals(listOf("Film", "Club 1 v Club 2"), list.map { it.title })
        assertEquals(now + 27 * hour, list.last().start)
        assertEquals(now + 29 * hour, list.last().stop)
        // One whose competition didn't load is left alone.
        assertEquals(set, withFixtures(set, emptyList(), null, emptySet(), now))
    }

    @Test fun everyMyTeamsMatch() {
        val fixtures = listOf(
            match("mine", now + 24 * hour), match("other", now + 24 * hour, "8", "9"), match("away", now + 48 * hour, "8", "2"),
            match("off", now + 49 * hour, state = MatchState.OFF), match("now", now - hour, state = MatchState.LIVE),
        )
        val list = withFixtures(emptyList(), fixtures, everyMatch, setOf("1", "2"), now)
        assertEquals(listOf("mine", "away"), list.map { it.fixtureId })
        assertEquals(list, withFixtures(list, fixtures, everyMatch, setOf("1", "2"), now))
        // Already reminded of by hand: once is enough, and it stays the viewer's own.
        val byHand = Reminder.of(fixtures[0])
        assertEquals(listOf(byHand, list[1]), withFixtures(listOf(byHand), fixtures, everyMatch, setOf("1", "2"), now))
        // Cancelled one at a time, a club dropped, or the rule itself gone.
        val skipped = skipping(listOf(everyMatch), listOf(list[0])).single()
        assertEquals(listOf("away"), withFixtures(listOf(list[1]), fixtures, skipped, setOf("1", "2"), now).map { it.fixtureId })
        assertEquals(listOf("mine"), withFixtures(list, fixtures, everyMatch, setOf("1"), now).map { it.fixtureId })
        assertEquals(emptyList<Reminder>(), withFixtures(list, emptyList(), null, setOf("1", "2"), now))
    }

    @Test fun cancellingOneSetByHandIsNotUndoneByARule() {
        val fixtures = listOf(match("mine", now + 24 * hour), match("away", now + 48 * hour, "8", "2"))
        val byHand = Reminder.of(fixtures[0]) // set first, then every match was asked for
        val rules = skipping(listOf(everyMatch, rule), listOf(byHand))
        assertEquals(listOf("away"), withFixtures(emptyList(), fixtures, rules[0], setOf("1", "2"), now).map { it.fixtureId })
        assertEquals("a match is nothing to do with a programme", rule, rules[1])
        val show = one("New: The Evening Show", now + 24 * hour)
        assertEquals(listOf(show.showing), skipping(listOf(everyMatch, rule), listOf(show))[1].skipped)
        assertEquals("nor is another programme", rule, skipping(listOf(rule), listOf(one("Film", now + hour))).single())
    }

    @Test fun fixturesAreLookedAtJustBeforeAMatchIsDue() {
        assertEquals(6 * hour, nextFixtureLook(emptyList(), now))
        assertEquals(6 * hour, nextFixtureLook(listOf(one("Film", now + hour)), now))
        val soon = Reminder.of(match("m1", now + 60 * minute)) // due in 55 minutes: look in 45
        assertEquals(45 * minute, nextFixtureLook(listOf(soon), now))
        // Once that look has been taken, the next is for the match after.
        val later = Reminder.of(match("m2", now + 180 * minute))
        assertEquals(165 * minute, nextFixtureLook(listOf(Reminder.of(match("m1", now + 15 * minute)), later), now))
    }

    @Test fun remindersFromBeforeRulesStillRead() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val old = """{"channelId":"c","epgKey":"k","start":1,"stop":2,"title":"T","channelName":"C"}"""
        val r = json.decodeFromString(Reminder.serializer(), old)
        assertNull(r.rule)
        assertEquals("k@1", r.key)
    }
}
