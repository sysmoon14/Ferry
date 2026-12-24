package dev.sysmoon.ferry.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FootballTest {
    private val scoreboard = """
    {"events":[{"id":"740001","date":"2026-10-31T15:00Z","name":"Chelsea at Liverpool",
      "status":{"type":{"state":"pre","detail":"Sat, October 31st at 3:00 PM GMT","shortDetail":"10/31 - 3:00 PM"}},
      "competitions":[{"date":"2026-10-31T15:00Z",
        "competitors":[
          {"homeAway":"home","score":"0","team":{"id":"364","displayName":"Liverpool","shortDisplayName":"Liverpool","abbreviation":"LIV","logo":"https://a.espncdn.com/i/teamlogos/soccer/500/364.png"}},
          {"homeAway":"away","score":"0","team":{"id":"363","displayName":"Chelsea","shortDisplayName":"Chelsea","abbreviation":"CHE","logo":"https://x/363.png"}}],
        "broadcasts":[{"market":"national","names":["USA Net","Peacock"]}],
        "geoBroadcasts":[{"media":{"shortName":"USA Net"}}]}]},
     {"id":"740002","date":"2026-10-31T12:30Z","status":{"type":{"state":"in","shortDetail":"67'"}},
      "competitions":[{"competitors":[
          {"homeAway":"home","score":"2","team":{"id":"360","displayName":"Manchester United","shortDisplayName":"Man United","abbreviation":"MAN"}},
          {"homeAway":"away","score":"1","team":{"id":"359","displayName":"Arsenal","shortDisplayName":"Arsenal","abbreviation":"ARS"}}]}]}]}
    """.trimIndent()

    @Test fun parsesScoreboard() {
        val list = FootballData.parseScoreboard(scoreboard, Competition.PREMIER_LEAGUE)
        assertEquals(2, list.size)
        val f = list[0]
        assertEquals("Liverpool", f.home.name)
        assertEquals("Chelsea", f.away.name)
        assertEquals(MatchState.UPCOMING, f.state)
        assertEquals(java.time.Instant.parse("2026-10-31T15:00:00Z").toEpochMilli(), f.kickoff)
        assertEquals(listOf("USA Net", "USA Network", "Peacock"), f.broadcasts)
        assertEquals(null, f.homeScore)
        val live = list[1]
        assertEquals(MatchState.LIVE, live.state)
        assertEquals("2", live.homeScore)
        assertEquals("67'", live.detail)
    }

    @Test fun parsesTeams() {
        val body = """{"sports":[{"leagues":[{"teams":[{"team":{"id":"364","displayName":"Liverpool","shortDisplayName":"Liverpool","abbreviation":"LIV","logos":[{"href":"https://x/364.png"}]}}]}]}]}"""
        val teams = FootballData.parseTeams(body)
        assertEquals(1, teams.size)
        assertEquals("https://x/364.png", teams[0].logo)
    }

    private fun team(name: String, short: String = name) = Team("1", name, short, "", null)

    @Test fun matchesTeamNamesInGuideText() {
        val liv = TeamNames.aliases(team("Liverpool"))
        val che = TeamNames.aliases(team("Chelsea"))
        val text = TeamNames.normalise("Premier League: Liverpool v Chelsea")
        assertTrue(TeamNames.mentions(text, liv))
        assertTrue(TeamNames.mentions(text, che))
        // Foreign-language titles and accents
        assertTrue(TeamNames.mentions(TeamNames.normalise("Fútbol: Liverpool - Chelsea (Premier League)"), liv))
        val bayern = TeamNames.aliases(team("Bayern Munich"))
        assertTrue(TeamNames.mentions(TeamNames.normalise("Bayern München – PSG"), bayern))
        // Common short forms
        val united = TeamNames.aliases(team("Manchester United", "Man United"))
        assertTrue(TeamNames.mentions(TeamNames.normalise("EPL 03: Man Utd vs Arsenal 12:30"), united))
        // Whole words only: "Liverpool" mustn't match inside other words, and generic names don't count
        assertFalse(TeamNames.mentions(TeamNames.normalise("Liverpoolfc.tv highlights"), liv))
        val city = TeamNames.aliases(team("Manchester City", "Man City"))
        assertFalse(TeamNames.mentions(TeamNames.normalise("City of London documentary"), city))
    }

    @Test fun filtersLookalikes() {
        assertTrue(TeamNames.otherSport("Super League Plus | Castlford Tigers v Leeds Rhinos"))
        assertFalse(TeamNames.otherSport("EPL02: Bournemouth 15:00 Leeds 31/10"))
        assertEquals(java.time.LocalDate.of(2026, 10, 31), TeamNames.dateIn("EPL02: Bournemouth 15:00 Leeds 31/10", 2026))
        assertEquals(java.time.LocalDate.of(2026, 4, 25), TeamNames.dateIn("FA Cup | Chelsea vs Leeds 25/04 15:00", 2026))
        assertEquals(null, TeamNames.dateIn("Leeds United", 2026))
        assertTrue(TeamNames.isNetwork("USA Network HD", TeamNames.normalise("USA Network").trim()))
        assertTrue(TeamNames.isNetwork("US | Peacock 1", "peacock"))
        assertFalse(TeamNames.isNetwork("Peacock Live | The Bob Ross Channel", "peacock"))
        assertTrue(TeamNames.isMagazineShow(TeamNames.normalise("The Premier League Preview Show")))
        assertFalse(TeamNames.isMagazineShow(TeamNames.normalise("Live: Premier League")))
    }

    @Test fun versusDetection() {
        assertTrue(TeamNames.hasVersus(TeamNames.normalise("Preseason | Man City vs Arsenal 15:00")))
        assertTrue(TeamNames.hasVersus(TeamNames.normalise("Premier League: Liverpool v Chelsea")))
        assertFalse(TeamNames.hasVersus(TeamNames.normalise("EPL Events 03: Liverpool")))
    }

    // Seen on 1 Nov 2026: "Premier League" darts and an under-18 game offered for Liverpool v Arsenal.
    @Test fun sameNameDifferentGame() {
        assertTrue(TeamNames.otherSport("PDC ANZ Premier League Darts - Week 6 (Finals)"))
        assertTrue(TeamNames.notFirstTeam(TeamNames.normalise("Under 18 Premier League")))
        assertTrue(TeamNames.notFirstTeam(TeamNames.normalise("WSL: Arsenal Women v Chelsea Women")))
        assertTrue(TeamNames.notFirstTeam(TeamNames.normalise("Premier League 2: Liverpool U21")))
        assertFalse(TeamNames.notFirstTeam(TeamNames.normalise("Live Super Sunday: Liverpool v Arsenal")))
        assertFalse(TeamNames.otherSport("SuperSport Premier League"))
    }

    @Test fun feedsAndEventChannels() {
        assertEquals(8, TeamNames.feedNumber(TeamNames.normalise("Optus Sport 8 FHD")))
        assertEquals(10, TeamNames.feedNumber(TeamNames.normalise("Hub Premier 10 FHD")))
        assertEquals(null, TeamNames.feedNumber(TeamNames.normalise("SuperSport Premier League")))
        assertTrue(TeamNames.isEventChannelOf("Peacock | Event 3", "peacock"))
        assertFalse(TeamNames.isEventChannelOf("Peacock | Event 3", "nbc"))
    }

    // Seen on 2 Nov 2026 for Newcastle v Everton: other "Premier Leagues", a Polish magazine
    // show, other clubs' own channels, and Paramount Network mistaken for Paramount+.
    @Test fun lookalikesSeenInNovember() {
        assertTrue(TeamNames.otherLeague(TeamNames.normalise("Canadian Premier League Soccer")))
        assertTrue(TeamNames.otherLeague(TeamNames.normalise("Scottish Premiership: Celtic v Rangers")))
        assertFalse(TeamNames.otherLeague(TeamNames.normalise("Scottish Premiership: Celtic v Rangers"), Competition.SCOTTISH_PREM))
        assertFalse(TeamNames.otherLeague(TeamNames.normalise("Live Premier League: Newcastle v Everton")))
        assertTrue(TeamNames.isMagazineShow(TeamNames.normalise("Jej Wysokość Premier League")))
        val ch = { name: String, group: String -> ChannelEntity(id = name, sourceId = 1, name = name, tvgId = null, logo = null, groupTitle = group, streamUrl = "http://x", position = 0, number = null) }
        val sides = TeamNames.Sides(TeamNames.aliases(team("Newcastle United", "Newcastle")), TeamNames.aliases(team("Everton")))
        assertTrue(TeamNames.isOtherClubChannel(ch("MUTV FHD (1080p)", "UK | Sports*"), sides))
        assertTrue(TeamNames.isOtherClubChannel(ch("LFC FHD (1080p)", "UK | Sports*"), sides))
        assertFalse(TeamNames.isOtherClubChannel(ch("Everton", "⚽️ | EPL Teams"), sides))
        assertFalse(TeamNames.isOtherClubChannel(ch("Sky Sports Main Event UHD", "UK | Sports*"), sides))
        assertTrue(TeamNames.isMultiView(TeamNames.normalise("EPL Goal Rush: Multi View")))
        val paramount = TeamNames.normalise("Paramount+").trim()
        assertEquals("paramount plus", paramount)
        assertFalse(TeamNames.isNetwork("Paramount Network FHD", paramount))
        assertTrue(TeamNames.isEventChannelOf("US | Paramount+ Event 01", paramount))
    }

    private fun event(status: String, home: String = "", away: String = "") = FootballData.parseScoreboard("""
        {"events":[{"id":"1","date":"2026-12-20T15:00Z","status":{"type":$status},"competitions":[{"competitors":[
          {"homeAway":"home","score":"2"$home,"team":{"id":"364","displayName":"Liverpool"}},
          {"homeAway":"away","score":"2"$away,"team":{"id":"363","displayName":"Chelsea"}}]}]}]}""", Competition.FA_CUP).single()

    @Test fun aMatchThatIsOffIsNotAResult() {
        for ((name, word) in listOf("STATUS_POSTPONED" to "Postponed", "STATUS_ABANDONED" to "Abandoned", "STATUS_CANCELED" to "Cancelled")) {
            val f = event("""{"name":"$name","state":"post","completed":false,"detail":"$word","shortDetail":"$word"}""")
            assertEquals(MatchState.OFF, f.state)
            assertEquals(word, f.detail)
            assertEquals(word, f.outcome)
            assertEquals(null, f.homeScore)
            assertFalse(f.isAhead(f.kickoff - 3_600_000L))
        }
        // A reason it doesn't know, or one filed as still to come.
        assertEquals("Called off", event("""{"name":"STATUS_OTHER","state":"post","completed":false}""").detail)
        assertEquals(MatchState.OFF, event("""{"name":"STATUS_POSTPONED","state":"pre"}""").state)
        // Finished, with nothing said about "completed".
        assertEquals(MatchState.FINISHED, event("""{"state":"post","shortDetail":"FT"}""").state)
    }

    @Test fun extraTimeAndPenaltiesSaySo() {
        val ft = event("""{"name":"STATUS_FULL_TIME","state":"post","completed":true,"shortDetail":"FT"}""", ",\"shootoutScore\":0", ",\"shootoutScore\":0")
        assertEquals("FT", ft.badge)
        assertEquals("Full time 2 – 2", ft.outcome)
        val aet = event("""{"name":"STATUS_FINAL_AET","state":"post","completed":true,"detail":"AET","shortDetail":"AET"}""")
        assertEquals("AET", aet.badge)
        assertEquals("After extra time 2 – 2", aet.outcome)
        val pens = event("""{"name":"STATUS_FINAL_PEN","state":"post","completed":true,"shortDetail":"FT-Pens"}""", ",\"shootoutScore\":4", ",\"shootoutScore\":3")
        assertEquals("Pens", pens.badge)
        assertEquals("2 – 2, then 4 – 3 on penalties", pens.outcome)
    }

    @Test fun aheadMeansOnOrStillToCome() {
        val f = event("""{"state":"pre"}""")
        assertTrue(f.isAhead(f.kickoff - 86_400_000L))
        assertFalse(f.isAhead(f.kickoff + 3 * 3_600_000L))
        assertTrue(f.copy(state = MatchState.LIVE).isAhead(f.kickoff + 3 * 3_600_000L))
        assertFalse(f.copy(state = MatchState.FINISHED).isAhead(f.kickoff + 3_600_000L))
    }

    @Test fun scoresAreAskedForEveryMinuteOnlyAroundAMatch() {
        val f = event("""{"state":"pre"}""")
        val minute = 60_000L
        assertEquals(minute, nextScoresIn(listOf(f), f.kickoff - 5 * minute))
        assertEquals(minute, nextScoresIn(listOf(f), f.kickoff + 60 * minute)) // late to be marked as started
        assertEquals(minute, nextScoresIn(listOf(f.copy(state = MatchState.LIVE)), f.kickoff + 200 * minute))
        assertEquals(10 * minute, nextScoresIn(listOf(f), f.kickoff - 20 * minute)) // back in time for the start
        assertEquals(5 * minute, nextScoresIn(listOf(f), f.kickoff - 12 * minute))
        assertEquals(30 * minute, nextScoresIn(listOf(f), f.kickoff - 86_400_000L))
        assertEquals(30 * minute, nextScoresIn(listOf(f.copy(state = MatchState.OFF)), f.kickoff))
        assertEquals(30 * minute, nextScoresIn(emptyList(), 0))
    }

    @Test fun everyCompetitionHasItsOwnShortName() {
        assertEquals(Competition.entries.size, Competition.entries.map { it.short }.toSet().size)
    }

    @Test fun plainNamesTakeTheShortWayToTheSameAnswer() {
        for (s in listOf("UK | Sky Sports Main Event FHD (1080p)", "Paramount+ Event 01", "A+", "+", "Man City & Co", "  x", "", "---", "24/7", "It's 9 O'Clock", "PSG v OM")) {
            assertEquals(s, TeamNames.normaliseAny(s), TeamNames.normalise(s))
        }
        assertEquals(" bayern munchen ", TeamNames.normalise("Bayern München"))
        assertEquals(" brondby strasse ", TeamNames.normalise("Brøndby Straße"))
    }

    // "Inter", "Milan" and "Sporting" mean other things too, so they were never accepted alone:
    // every listing that called those clubs what everyone calls them was missed.
    @Test fun commonWordNamesCountWithSomethingToBackThemUp() {
        val inter = team("Internazionale", "Inter")
        val milan = team("AC Milan", "Milan")
        val napoli = team("Napoli")
        fun named(home: Team, away: Team, text: String, competition: Boolean): Int =
            TeamNames.Sides(TeamNames.aliases(home), TeamNames.aliases(away)).named(TeamNames.normalise(text)) { competition }
        val both = TeamNames.Sides.BOTH
        // The other team is named outright.
        assertEquals(both, named(inter, napoli, "Inter v Napoli", false))
        assertEquals(both, named(napoli, milan, "Calcio: Napoli - Milan", false))
        assertEquals(both, named(team("Sporting CP"), team("Arsenal"), "Sporting vs Arsenal", false))
        // Both are common words, and the competition is named.
        assertEquals(both, named(inter, milan, "Serie A: Inter v Milan", true))
        assertEquals(TeamNames.Sides.NONE, named(inter, milan, "Inter v Milan", false))
        // "Inter Milan" is one club, not both.
        assertEquals(TeamNames.Sides.HOME, named(inter, milan, "Serie A: Inter Milan v Juventus", true))
        assertEquals(TeamNames.Sides.AWAY, named(inter, milan, "Serie A: AC Milan v Roma", true))
        // The word on its own is still nothing.
        assertEquals(TeamNames.Sides.NONE, named(inter, napoli, "Inter City Firm: the documentary", false))
        assertEquals(TeamNames.Sides.NONE, named(milan, napoli, "Fashion week from Milan", false))
        assertEquals(both, named(team("Liverpool"), team("Chelsea"), "Liverpool v Chelsea", false))
        // Their own channels are theirs.
        val tv = ChannelEntity(id = "t", sourceId = 1, name = "Inter TV HD", tvgId = null, logo = null, groupTitle = null, streamUrl = "http://x", position = 0, number = null)
        assertFalse(TeamNames.isOtherClubChannel(tv, TeamNames.Sides(TeamNames.aliases(inter), TeamNames.aliases(napoli))))
        assertTrue(TeamNames.isOtherClubChannel(tv, TeamNames.Sides(TeamNames.aliases(milan), TeamNames.aliases(napoli))))
    }

    @Test fun listingsAreScoredByWhatTheySay() {
        val f = event("""{"state":"pre"}""").copy(competition = Competition.SERIE_A, home = team("Internazionale", "Inter"), away = team("AC Milan", "Milan"))
        val sides = TeamNames.Sides(TeamNames.aliases(f.home), TeamNames.aliases(f.away))
        fun score(title: String, description: String? = null, only: Boolean = true, startsMin: Int = -15, minutes: Int = 135): Int {
            val start = f.kickoff + startsMin * 60_000L
            val p = ProgrammeEntity(channelKey = "k", start = start, stop = start + minutes * 60_000L, title = title, description = description, sourceId = 1)
            return MatchFinder.listingScore(f, p, sides, f.competition.keywords.map { " $it " }, only)
        }
        assertEquals(MatchFinder.BOTH_TEAMS, score("Live Serie A", "Inter v Milan from San Siro"))
        assertEquals(MatchFinder.BOTH_TEAMS, score("Inter Milan v AC Milan"))
        assertEquals(MatchFinder.BOTH_TEAMS_SHOW, score("Serie A highlights: Inter v Milan"))
        assertEquals(MatchFinder.ONE_TEAM, score("Serie A: Inter"))
        assertEquals(0, score("Serie A: Juventus v Milan"))
        assertEquals(0, score("Serie A: Inter", startsMin = -120))
        assertEquals(MatchFinder.COMPETITION_ONLY, score("Serie A"))
        assertEquals(0, score("Serie A", only = false))
        assertEquals(0, score("Serie A", minutes = 300))
        assertEquals(0, score("Serie A preview show"))
        assertEquals(0, score("Serie A women: Inter v Milan"))
        assertEquals(0, score("The Italian Job"))
    }

    @Test fun aStreamIsLearnedAfterTenMinutesOfItWhicheverItIs() = runBlocking {
        val on = MutableStateFlow<String?>("first")
        val learned = mutableListOf<String>()
        val job = launch { watchedFor(300, on) { learned += it } }
        delay(100); on.value = "second" // the first was dead: down to the next
        delay(100); on.value = null // paused
        delay(400); assertEquals(emptyList<String>(), learned)
        on.value = "second"
        delay(600); assertEquals(listOf("second"), learned)
        job.cancel()
    }

    @Test fun picksSurviveARename() {
        val ch = ChannelEntity(id = "a", sourceId = 7, name = "Sky Sports Main Event", tvgId = null, logo = null, groupTitle = null, streamUrl = "http://tv.example/live/u/p/123.ts", position = 0, number = null)
        val picks = setOf(streamKey(7, ch.streamUrl))
        assertTrue(FootballPicks.known(ch, picks))
        assertTrue(FootballPicks.known(ch.copy(id = "b", name = "Sky Sports ME HD", streamUrl = "http://other.example/live/u2/p2/123.ts"), picks))
        assertFalse(FootballPicks.known(ch.copy(id = "c", streamUrl = "http://tv.example/live/u/p/124.ts"), picks))
        // Learned by an older version, which kept channel ids.
        assertTrue(FootballPicks.known(ch, setOf("a")))
        assertFalse(FootballPicks.known(ch, emptySet()))
    }
}
