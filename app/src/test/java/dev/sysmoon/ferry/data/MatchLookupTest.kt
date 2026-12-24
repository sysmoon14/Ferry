package dev.sysmoon.ferry.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** What guides around the world call a match, and what only looks like one. */
class MatchLookupTest {
    private val kickoff = 1_798_300_800_000L // 26 December 2026, 16:00

    private fun match(c: Competition, home: Pair<String, String>, away: Pair<String, String>) = Fixture(
        "1", c, kickoff, Team("1", home.first, home.second, "", null), Team("2", away.first, away.second, "", null),
        MatchState.UPCOMING, "", null, null, emptyList(),
    )

    private fun score(f: Fixture, title: String, description: String? = null): Int {
        val p = ProgrammeEntity(channelKey = "k", start = kickoff - 15 * 60_000L, stop = kickoff + 120 * 60_000L, title = title, description = description, sourceId = 1)
        val sides = TeamNames.Sides(TeamNames.aliases(f.home), TeamNames.aliases(f.away))
        return MatchFinder.listingScore(f, p, sides, onlyGame = true)
    }

    private fun check(expected: Int, vararg cases: Pair<Fixture, String>) {
        val wrong = cases.mapNotNull { (f, title) -> score(f, title).takeIf { it != expected }?.let { "${f.title}: \"$title\" scored $it, not $expected" } }
        assertEquals(wrong.joinToString("\n"), 0, wrong.size)
    }

    private val basque = match(Competition.LA_LIGA, "Athletic Club" to "Athletic", "Real Sociedad" to "Sociedad")
    private val clasico = match(Competition.LA_LIGA, "Barcelona" to "Barcelona", "Real Madrid" to "Real Madrid")
    private val cologne = match(Competition.BUNDESLIGA, "FC Cologne" to "Cologne", "Bayern Munich" to "Bayern")
    private val gladbach = match(Competition.BUNDESLIGA, "Borussia Mönchengladbach" to "M'gladbach", "Werder Bremen" to "Bremen")
    private val qpr = match(Competition.CHAMPIONSHIP, "Queens Park Rangers" to "QPR", "Derby County" to "Derby")
    private val stoke = match(Competition.CHAMPIONSHIP, "Derby County" to "Derby", "Stoke City" to "Stoke")
    private val europe = match(Competition.CHAMPIONS_LEAGUE, "Paris Saint-Germain" to "PSG", "Barcelona" to "Barcelona")
    private val belgrade = match(Competition.EUROPA_LEAGUE, "Red Star Belgrade" to "Red Star", "Union St.-Gilloise" to "Union SG")
    private val nice = match(Competition.LIGUE_1, "Nice" to "Nice", "Lens" to "Lens")
    private val liverpool = match(Competition.PREMIER_LEAGUE, "Liverpool" to "Liverpool", "Chelsea" to "Chelsea")
    private val milan = match(Competition.SERIE_A, "Internazionale" to "Inter", "AC Milan" to "Milan")
    private val czech = match(Competition.WC_QUALIFIERS, "Czechia" to "Czechia", "Türkiye" to "Türkiye")
    private val germany = match(Competition.NATIONS_LEAGUE, "Germany" to "Germany", "Spain" to "Spain")
    private val cup = match(Competition.FA_CUP, "Everton" to "Everton", "Fulham" to "Fulham")

    @Test fun whatGuidesCallTheTeams() = check(
        MatchFinder.BOTH_TEAMS,
        basque to "LaLiga: Athletic Bilbao v Real Sociedad", cologne to "Bundesliga: 1. FC Köln - FC Bayern München",
        gladbach to "Gladbach - Bremen", qpr to "EFL: QPR v Derby", belgrade to "Crvena zvezda - Union Saint-Gilloise",
        czech to "World Cup Qualifier: Czech Republic v Turkey", germany to "Länderspiel: Deutschland - Spanien",
        germany to "Nations League: Allemagne - Espagne", nice to "Ligue 1: Nice - Lens",
    )

    @Test fun theSameClubsAtAnotherSport() = check(
        0,
        clasico to "EuroLeague: Barcelona v Real Madrid", clasico to "Liga Endesa: Real Madrid - Barça", clasico to "Baloncesto: Barcelona - Real Madrid",
        europe to "Handball: Barcelona - PSG", europe to "EHF Champions League: Barcelona - Paris Saint-Germain", europe to "Volleyball Champions League",
    )

    @Test fun ordinaryWordsAreNotClubs() = check(
        0, nice to "A nice day through the lens", stoke to "Championship: the East Midlands derby",
    )

    @Test fun anotherCompetitionOfTheSameName() = check(
        0,
        stoke to "DP World Tour Championship", stoke to "PGA Championship", cologne to "2. Bundesliga", cologne to "Handball-Bundesliga",
        cologne to "Admiral Bundesliga", cologne to "Österreichische Bundesliga", milan to "Brasileirão Série A", milan to "Serie A Basket",
        europe to "AFC Champions League Elite", europe to "CAF Champions League", cup to "Scottish FA Cup", clasico to "LaLiga 2", clasico to "LaLiga Hypermotion",
    )

    @Test fun anOldMatchIsNotThisOne() = check(
        0, liverpool to "Liverpool v Chelsea 2012", liverpool to "Liverpool v Chelsea (2018/19)", liverpool to "Full Match Replay: Liverpool v Chelsea",
    )

    @Test fun theCompetitionByItself() = check(
        MatchFinder.COMPETITION_ONLY,
        stoke to "Sky Bet Championship", stoke to "Live EFL Championship Football", cologne to "Bundesliga", milan to "Serie A", europe to "UEFA Champions League", cup to "Emirates FA Cup",
    )

    // The names channels are given, rather than what's in the guide.
    private val day = java.time.LocalDate.of(2026, 12, 26)
    private fun name(f: Fixture, name: String, group: String = "UK | Live Events"): Int {
        val ch = ChannelEntity(id = "c", sourceId = 1, name = name, tvgId = null, logo = null, groupTitle = group, streamUrl = "http://tv.example/1", position = 0, number = null)
        val sides = TeamNames.Sides(TeamNames.aliases(f.home), TeamNames.aliases(f.away))
        return MatchFinder.nameScore(f, ch, TeamNames.normalise(name), sides, day)?.first ?: 0
    }

    @Test fun boxingDayIsntBoxing() {
        check(90, liverpool to "Live Boxing Day Football: Liverpool v Chelsea", liverpool to "Boxing Day: Liverpool v Chelsea")
        assertEquals(100, name(liverpool, "BOXING DAY | Liverpool v Chelsea"))
        check(0, liverpool to "Live Boxing: Liverpool v Chelsea")
    }

    @Test fun channelNames() {
        assertEquals(100, name(liverpool, "EPL 03: Liverpool vs Chelsea 26/12 15:00"))
        assertEquals(100, name(liverpool, "Liverpool v Chelsea | Sat 26th Dec 15:00"))
        assertEquals(100, name(liverpool, "Liverpool v Chelsea (Dec 26)"))
        assertEquals(100, name(liverpool, "PEACOCK 04 | Liverpool vs Chelsea 12/26"))
        assertEquals(100, name(liverpool, "Liverpool vs Chelsea"))
        assertEquals(100, name(qpr, "SKY SPORTS+ 12 | QPR v Derby"))
        assertEquals(66, name(liverpool, "EPL 03: Liverpool 26/12"))
        assertEquals(58, name(liverpool, "Liverpool FC", "EPL Teams"))
        // Last week's, the women's, the under-21s', another sport, or a recording.
        for (n in listOf("Liverpool vs Chelsea 19/12", "Liverpool v Chelsea 2026-12-19", "Liverpool v Chelsea 19 December", "WSL: Liverpool v Chelsea", "Liverpool Women v Chelsea Women",
            "PL2: Liverpool v Chelsea", "Liverpool U21 v Chelsea U21", "REPLAY: Liverpool vs Chelsea", "Liverpool v Man City 26/12")) assertEquals(n, 0, name(liverpool, n))
        assertEquals(0, name(clasico, "Barcelona vs Real Madrid", "EuroLeague | Basketball"))
        assertEquals(0, name(clasico, "Barcelona vs Real Madrid", "Women's Football"))
    }

    @Test fun namesThatLookLikeDates() {
        fun date(s: String) = TeamNames.dateIn(s, 2026)
        assertEquals(null, date("Marseille 3")); assertEquals(null, date("Sky Sports 1 Decades")); assertEquals(null, date("May the 4 be with you"))
        assertEquals(null, date("Sky Sports 24/7")); assertEquals(java.time.LocalDate.of(2026, 9, 5), date("Sept 5 - Final")); assertEquals(java.time.LocalDate.of(2026, 3, 3), date("Marseille 3 March"))
    }

    @Test fun womensFootballIsItsOwn() {
        val f = match(Competition.WOMENS_SUPER_LEAGUE, "Arsenal Women" to "Arsenal", "Chelsea Women" to "Chelsea")
        check(MatchFinder.BOTH_TEAMS, f to "Women's Super League: Arsenal v Chelsea", f to "Live WSL: Arsenal v Chelsea", f to "Arsenal Women v Chelsea Women")
        // It doesn't say which, so it's only possible.
        check(MatchFinder.BOTH_TEAMS_SHOW, f to "Arsenal v Chelsea")
        check(0, f to "Super League: Leeds Rhinos v Wigan")
        assertEquals(100, name(f, "WSL 02: Arsenal v Chelsea"))
        assertEquals(62, name(f, "Arsenal v Chelsea"))
    }

    @Test fun theNewLeagues() {
        val orient = match(Competition.LEAGUE_ONE, "Bolton Wanderers" to "Bolton", "Reading" to "Reading")
        val turkey = match(Competition.SUPER_LIG, "Galatasaray" to "Galatasaray", "Fenerbahçe" to "Fenerbahçe")
        val old = match(Competition.SCOTTISH_PREM, "Rangers" to "Rangers", "Celtic" to "Celtic")
        val dundee = match(Competition.SCOTTISH_PREM, "Dundee" to "Dundee", "Aberdeen" to "Aberdeen")
        val mls = match(Competition.MLS, "Inter Miami CF" to "Inter Miami", "LAFC" to "LAFC")
        val friendly = match(Competition.FRIENDLIES, "England" to "England", "Republic of Ireland" to "Ireland")
        check(
            MatchFinder.BOTH_TEAMS,
            orient to "EFL League One: Bolton v Reading", turkey to "Süper Lig: Galatasaray - Fenerbahçe", turkey to "Turkish Super League: Galatasaray v Fenerbahce",
            old to "Live Scottish Premiership: Rangers v Celtic", mls to "MLS: Inter Miami v LAFC", friendly to "Live International Football: England v Ireland",
        )
        check(
            0,
            orient to "Reading and writing with Michael Bolton", old to "Queens Park Rangers v Derby", old to "Gallagher Premiership",
            friendly to "News at Ten: England and Ireland agree", friendly to "Rugby: England v Ireland", friendly to "England v Northern Ireland U21",
        )
        check(MatchFinder.ONE_TEAM, dundee to "Scottish Premiership: Dundee")
        // Not Dundee, but the only game then: perhaps ours by names Ferry doesn't know, so it goes at the bottom.
        check(MatchFinder.COMPETITION_ONLY, dundee to "Scottish Premiership: Dundee United v Hibs")
        // Every one has its own code, and its own tab.
        assertEquals(Competition.entries.size, Competition.entries.map { it.espn }.toSet().size)
        assertEquals(Competition.entries.size, Competition.entries.map { it.label }.toSet().size)
    }

    @Test fun lookingThroughAllTheNamesAtOnceMissesNothing() {
        val names = listOf("UK: Sky Sports Main Event", "Hull City", "", "|| Liverpool ||", "LIVERPOOL v Hull", "Kingston upon Hull", "Hull", "Bundesliga 1", "Dynamo Ky\u00efv \u26bd", "Liverpool Liverpool", "Hullabaloo", "Sky Sports Premier League")
        val list = (names + List(300) { "Channel $it" } + names).mapIndexed { i, n -> ChannelEntity(id = "$i", sourceId = 1, name = n, tvgId = null, logo = null, groupTitle = null, streamUrl = "", position = i, number = null) }
        val rows = MatchFinder.Rows(0, list)
        list.forEachIndexed { i, ch -> assertEquals(TeamNames.normalise(ch.name), rows.name(i)) }
        for (words in listOf(listOf(" hull "), listOf(" liverpool ", " hull city ", " hull "), listOf(" premier league ", " sky sports "), listOf(" nobody "), listOf(" channel 299 "), emptyList()))
            assertEquals("$words", list.indices.filter { i -> words.any { TeamNames.normalise(list[i].name).contains(it) } }, rows.having(words))
        assertEquals(emptyList<Int>(), MatchFinder.Rows(0, emptyList()).having(listOf(" hull ")))
    }
}
