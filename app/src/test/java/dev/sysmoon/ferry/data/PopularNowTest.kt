package dev.sysmoon.ferry.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PopularNowTest {
    private fun channel(name: String, sky: Int? = null, favourite: Boolean = false, quality: Int = 0, group: String? = null) =
        ChannelEntity(name, 1, name, null, null, group, "http://x/$name", 0, null, quality = quality, skyNumber = sky, favourite = favourite)
    private fun show(title: String, about: String? = null) = ProgrammeEntity("key", 0, 100, title, about, 1)
    private fun team(name: String, short: String = name) = Team(name, name, short, "", null)
    private fun match(home: Team, away: Team) = Fixture(home.name + away.name, Competition.PREMIER_LEAGUE, 0, home, away, MatchState.LIVE, "", "0", "0", emptyList())

    @Test fun theBiggestChannelsComeFirstWhateverThePlaylistCallsThem() {
        val names = listOf("Sky News HD", "5 HD", "U&Dave HD", "BBC Two England HD", "ITV2 HD", "Channel 4 HD", "ITV1 Central HD", "BBC One Yorks HD", "UK | E4 HD")
        assertEquals(
            listOf("BBC One Yorks HD", "ITV1 Central HD", "Channel 4 HD", "BBC Two England HD", "5 HD", "ITV2 HD", "UK | E4 HD", "U&Dave HD", "Sky News HD"),
            PopularNow.channels(names.map { channel(it) }).map { it.name },
        )
        assertEquals(PopularNow.place("ITV1"), PopularNow.place("ITV HD"))
        assertEquals(PopularNow.place("BBC One"), PopularNow.place("BBC 1 FHD"))
    }

    @Test fun lookalikesAreNotBigChannels() {
        val names = listOf(
            "BBC One +1", "ITV1+1", "Channel 4 +1", "5 USA", "5 Action", "ITV2 +1", "Sky Sports News", "Cartoon Network", "Comedy Central Extra", "Goldstar",
            "Channel 47", "Boomerang",
        )
        for (name in names)
            assertNull(name, PopularNow.place(name))
    }

    @Test fun oneCopyOfEach() {
        val rows = listOf(
            channel("BBC One London HD", sky = 953), channel("BBC One HD", sky = 101), channel("BBC One FHD", quality = 9),
            channel("ITV1 HD", sky = 103), channel("ITV1 London", favourite = true),
        )
        assertEquals("Sky's own choice, but a favourite before that", listOf("BBC One HD", "ITV1 London"), PopularNow.channels(rows).map { it.name })
    }

    @Test fun aMatchBeingPlayedGoesFirstOnTheChannelShowingIt() {
        val main = channel("Sky Sports Main Event", sky = 401)
        val league = channel("Sky Sports Premier League", sky = 402)
        val tnt = channel("TNT Sports 1", sky = 410)
        val one = channel("BBC One", sky = 101)
        val two = channel("BBC Two", sky = 102)
        val on = mapOf(
            main.id to show("Live: Premier League", "Leeds United v Everton. Coverage from Elland Road."), league.id to show("Live: Leeds v Everton"),
            tnt.id to show("Arsenal v Chelsea highlights"), one.id to show("EastEnders"), two.id to show("This is BBC Two"),
        )
        val live = listOf(match(team("Leeds United", "Leeds"), team("Everton")), match(team("Arsenal"), team("Chelsea")))
        val matches = PopularNow.matches(PopularNow.sports(listOf(main, league, tnt, one)), on, live)
        assertEquals("only the match that is really on, once", listOf("Sky Sports Main Event"), matches.map { it.channel.name })
        val picks = PopularNow.pick(matches, PopularNow.channels(listOf(one, two)), on, 16)
        assertEquals("a channel that is off the air is left out", listOf("Sky Sports Main Event", "BBC One"), picks.map { it.channel.name })
        assertEquals("Leeds v Everton", picks[0].fixture?.title)
        assertNull(picks[1].fixture)
        assertTrue(PopularNow.pick(matches, listOf(one), on, 1).size == 1)
    }
}
