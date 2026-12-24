package dev.sysmoon.ferry.server

import dev.sysmoon.ferry.data.ChannelChoice
import dev.sysmoon.ferry.data.ChannelEntity
import dev.sysmoon.ferry.data.ChannelRepository
import dev.sysmoon.ferry.data.MqttConfig
import dev.sysmoon.ferry.data.SourceEntity
import dev.sysmoon.ferry.data.SourceType
import dev.sysmoon.ferry.data.streamKey
import dev.sysmoon.ferry.needsLogin
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val full = FerryExport(
        from = "Box one",
        sources = listOf(
            ExportSource(7, "Provider", SourceType.XTREAM, "http://tv.example:8080", "s3cretuser", "s3cretpass", "http://tv.example:8080/xmltv.php?username=s3cretuser&password=s3cretpass"),
            ExportSource(8, "List", SourceType.M3U, "http://tv.example/get.php?username=s3cretuser&password=s3cretpass&type=m3u_plus", epgUrl = "http://guide.example/epg.xml.gz"),
            ExportSource(9, "BBC iPlayer", SourceType.BBC, "bbc_one_london"),
        ),
        settings = ExportSettings(
            backupEpgUrls = listOf("https://epgshare01.online/epgshare01/epg_ripper_UK1.xml.gz", "http://guide.example/s3cretuser/s3cretpass/guide.xml"),
            skyOverrides = mapOf("101" to "7:x5001", "102" to "8:http://tv.example/s3cretuser/s3cretpass/12"),
            mqtt = MqttConfig(enabled = true, host = "broker.example", username = "s3cretuser", password = "s3cretpass"),
        ),
        channels = listOf(
            ExportChannel(7, "One", "one.uk", "http://tv.example:8080/live/s3cretuser/s3cretpass/5001.ts", favourite = true),
            ExportChannel(8, "Two", "two.uk", "http://tv.example:8080/s3cretuser/s3cretpass/12?token=s3cretpass", favourite = true, nth = 2),
        ),
    )

    // ---- No login in an export without passwords

    @Test
    fun anExportWithoutPasswordsHasNoLoginAnywhere() {
        val shared = Backup.withoutLogins(full)
        val text = json.encodeToString(FerryExport.serializer(), shared)
        assertFalse(text, text.contains("s3cret"))
        assertFalse(shared.includesPasswords)
        assertEquals(
            listOf("Provider: guide link", "Provider: username and password", "List: playlist link", "backup guide links", "Sky channels picked from a link playlist", "MQTT username and password"),
            shared.leftOut,
        )
        // What isn't private is still there.
        assertEquals("http://tv.example:8080", shared.sources[0].url)
        assertEquals("http://guide.example/epg.xml.gz", shared.sources[1].epgUrl)
        assertEquals("bbc_one_london", shared.sources[2].url)
        assertEquals(listOf("https://epgshare01.online/epgshare01/epg_ripper_UK1.xml.gz"), shared.settings.backupEpgUrls)
        assertEquals(mapOf("101" to "7:x5001"), shared.settings.skyOverrides)
        assertEquals("broker.example", shared.settings.mqtt?.host)
    }

    @Test
    fun linksThatMayCarryALoginAreRecognised() {
        listOf(
            "http://tv.example/get.php?username=a&password=b", "http://a:b@tv.example/list.m3u", "http://tv.example/playlist/alice/hunter2/m3u_plus",
            "http://tv.example/alice/hunter2/list.m3u", "http://tv.example/p/9f8e7d6c5b4a.m3u8", "http://tv.example/x/abcdefghijklmnopqrstuvwx/list.m3u",
            "https://raw.githubusercontent.com/me/tv/main/list.m3u?token=abc", "http://tv.example/list.m3u#key",
            "http://tv.example/alice/hunter2", "http://tv.example/hunter/list.m3u", "http://tv.example/hunter", "http://tv.example/xmltv.php",
        ).forEach { assertTrue(it, Backup.carriesLogin(it)) }
        listOf(
            "http://tv.example/list.m3u", "http://192.0.2.4:34400/m3u/channels.m3u", "https://iptv-org.github.io/iptv/countries/uk.m3u",
            "https://epgshare01.online/epgshare01/epg_ripper_UK1.xml.gz", "http://tv.example", "http://tv.example/guide/epg_uk2.xml.gz",
        ).forEach { assertFalse(it, Backup.carriesLogin(it)) }
    }

    @Test
    fun favouritesAreStillFoundFromAnExportWithoutPasswords() {
        val shared = Backup.withoutLogins(full)
        val prefs = Backup.prefs(shared, mapOf(7L to 1L, 8L to 2L))
        // By name and guide ID, and by the stream's number for a channel the provider has renamed since.
        assertEquals(ChannelRepository.channelId(1, "one.uk", "One"), prefs.getValue(1).single().id)
        assertEquals(streamKey(1, "http://other.example/live/else/where/5001.ts"), streamKey(1, prefs.getValue(1).single().streamUrl))
        // The second of two channels alike is still the second.
        assertEquals(ChannelRepository.channelId(2, "two.uk", "Two") + "-2", prefs.getValue(2).single().id)
        assertEquals("", prefs.getValue(2).single().streamUrl)
    }

    // ---- Which playlists are which, and which to download again

    private val here = listOf(
        SourceEntity(id = 1, name = "Provider", type = SourceType.XTREAM, url = "http://tv.example:8080/", username = "s3cretuser", password = "s3cretpass", epgUrl = "http://tv.example:8080/xmltv.php?username=s3cretuser&password=s3cretpass", lastRefreshed = 5),
        SourceEntity(id = 2, name = "My list", type = SourceType.M3U, url = "http://tv.example/get.php?username=s3cretuser&password=s3cretpass&type=m3u_plus", epgUrl = "http://guide.example/epg.xml.gz", lastRefreshed = 5),
        SourceEntity(id = 3, name = "BBC iPlayer", type = SourceType.BBC, url = "bbc_one_london", lastRefreshed = 5),
    )

    @Test
    fun theSameSetupAgainDownloadsNothing() {
        val renamed = full.copy(sources = full.sources.map { it.copy(name = it.name + " (new name)", refreshHours = 24) })
        val plan = Backup.plan(here, renamed, mergeChanged = false)
        assertEquals(mapOf(7L to 1L, 8L to 2L, 9L to 3L), plan.ids.mapValues { it.value.id })
        assertTrue(plan.add.isEmpty() && plan.remove.isEmpty() && plan.reload.isEmpty())
        assertEquals("Provider (new name)", plan.ids.getValue(7).name)
        assertEquals("how it stands is kept", 5L, plan.ids.getValue(7).lastRefreshed)
    }

    @Test
    fun onlyWhatTheProviderIsAskedForDownloadsAgain() {
        val changed = full.copy(sources = full.sources.map { if (it.ref == 7L) it.copy(password = "another") else it })
        assertEquals(setOf(1L), Backup.plan(here, changed, mergeChanged = false).reload)
        assertEquals("merging happens while importing", setOf(1L, 2L, 3L), Backup.plan(here, full, mergeChanged = true).reload)
        val fewer = full.copy(sources = full.sources.take(1) + ExportSource(10, "Extra", SourceType.M3U, "http://tv.example/extra.m3u"))
        val plan = Backup.plan(here, fewer, mergeChanged = false)
        assertEquals(listOf("Extra"), plan.add.map { it.second.name })
        assertEquals(setOf(2L, 3L), plan.remove.map { it.id }.toSet())
    }

    @Test
    fun aFileWithoutLoginsKeepsTheLoginsAlreadyHere() {
        val plan = Backup.plan(here, Backup.withoutLogins(full), mergeChanged = false)
        // The list is called something else here, but there is only one of its kind on both boxes.
        assertEquals(mapOf(7L to 1L, 8L to 2L, 9L to 3L), plan.ids.mapValues { it.value.id })
        assertTrue(plan.add.isEmpty() && plan.remove.isEmpty() && plan.reload.isEmpty())
        val provider = plan.ids.getValue(7)
        assertEquals("s3cretuser", provider.username)
        assertEquals("s3cretpass", provider.password)
        assertEquals(here[0].epgUrl, provider.epgUrl)
        assertEquals(here[1].url, plan.ids.getValue(8).url)
    }

    @Test
    fun anotherAccountOnTheSameServerIsNotThisOne() {
        // From before usernames were left out of files without passwords.
        val old = full.copy(includesPasswords = false, sources = listOf(ExportSource(7, "Provider", SourceType.XTREAM, "http://tv.example:8080", "someoneelse")))
        val plan = Backup.plan(here.take(1), old, mergeChanged = false)
        assertEquals(1, plan.add.size)
        assertEquals(1, plan.remove.size)
    }

    @Test
    fun onANewBoxItSaysWhichPlaylistsNeedTheirLogin() {
        val plan = Backup.plan(emptyList(), Backup.withoutLogins(full), mergeChanged = false)
        assertEquals(listOf(true, true, false), plan.add.map { it.second.needsLogin })
        assertTrue(plan.add[1].second.lastError!!.contains("left out"))
        assertNull(plan.add[2].second.lastError)
    }

    @Test
    fun aDifferentServerIsNotTakenForThisOne() {
        val other = full.copy(sources = listOf(ExportSource(7, "Provider", SourceType.XTREAM, "http://elsewhere.example", "u", "p")))
        val plan = Backup.plan(here.take(1), Backup.withoutLogins(other), mergeChanged = false)
        assertEquals(1, plan.add.size)
        assertEquals(listOf(1L), plan.remove.map { it.id })
    }

    // ---- Every stored choice travels, whatever the playlist holds just now

    private fun choice(id: String, key: String, favourite: Boolean = false, hidden: Boolean? = null) = ChannelChoice(7, key, id, favourite, hidden)
    private val one = ChannelEntity("abc-2", 7, "One", "one.uk", null, "Kids", "http://tv.example/live/u/p/5001.ts", 0, null, hidden = true)

    @Test
    fun aFavouriteHiddenWithItsGroupIsNotHiddenByHand() {
        val withGroup = Backup.exported(choice("abc-2", "7:x5001", favourite = true), one, setOf("Kids"))
        assertEquals(ExportChannel(7, "One", "one.uk", one.streamUrl, favourite = true, hidden = true, nth = 2, own = false), withGroup)
        assertNull(Backup.prefs(full.copy(channels = listOf(withGroup)), mapOf(7L to 1L)).getValue(1).single().hidden)
        val byHand = Backup.exported(choice("abc-2", "7:x5001", hidden = true), one, setOf("Kids"))
        assertEquals(true, Backup.prefs(full.copy(channels = listOf(byHand)), mapOf(7L to 1L)).getValue(1).single().hidden)
    }

    @Test
    fun aFavouriteItsPlaylistHasLostIsKept() {
        val lost = Backup.exported(choice("abc", "7:x5001", favourite = true), null, emptySet())
        val back = Backup.prefs(full.copy(channels = listOf(lost)), mapOf(7L to 7L)).getValue(7).single()
        assertEquals("undone on the same box", "abc" to streamKey(7, one.streamUrl), back.id to streamKey(7, back.streamUrl))
        val inLogin = Backup.withoutLogins(full.copy(channels = listOf(Backup.exported(choice("abc", "7:http://tv.example/s3cretuser/s3cretpass/1", favourite = true), null, emptySet()))))
        assertFalse(json.encodeToString(FerryExport.serializer(), inLogin).contains("s3cret"))
    }

    @Test
    fun aChannelNamedByItsAddressIsNotInAnExportWithoutPasswords() {
        val url = "http://tv.example/s3cretuser/s3cretpass/12"
        val shared = Backup.withoutLogins(full.copy(channels = listOf(ExportChannel(8, url, null, url, favourite = true)), picks = listOf(ExportPick(ExportRef(8, url), ExportRef(8, url)))))
        assertFalse(json.encodeToString(FerryExport.serializer(), shared).contains("s3cret"))
    }

    @Test
    fun aBoxStillWithoutItsLoginDoesNotTakeOursAway() {
        // Everything else in the file is complete: that box was set up from a backup without passwords.
        val waiting = full.copy(sources = listOf(full.sources[0].copy(username = null, password = null, epgUrl = null), full.sources[1].copy(url = ""), full.sources[2]))
        val plan = Backup.plan(here, waiting, mergeChanged = false)
        assertTrue(plan.add.isEmpty() && plan.remove.isEmpty() && plan.reload.isEmpty())
        assertEquals("s3cretuser" to here[0].epgUrl, plan.ids.getValue(7).let { it.username to it.epgUrl })
        assertEquals(here[1].url, plan.ids.getValue(8).url)
    }

    // ---- What else travels

    @Test
    fun pickedStreamsFollowTheirChannelsToTheOtherBoxsNumbering() {
        val pick = ExportPick(ExportRef(7, "One", "one.uk"), ExportRef(8, "One HD", null, nth = 2))
        val pins = Backup.pins(listOf(pick, pick.copy(channel = ExportRef(99, "Gone"))), mapOf(7L to 1L, 8L to 2L))
        assertEquals(mapOf(ChannelRepository.channelId(1, "one.uk", "One") to ChannelRepository.channelId(2, null, "One HD") + "-2"), pins)
    }

    @Test
    fun aFileFromBeforeTheseWereIncludedLeavesThemAlone() {
        val old = json.decodeFromString(
            FerryExport.serializer(),
            """{"ferryExport":1,"includesPasswords":false,"from":"Old box","sources":[{"ref":1,"name":"P","type":"M3U","url":"http://tv.example/list.m3u"}],
               "settings":{"hiddenGroups":["Shopping"],"mergeDuplicates":true},"channels":[{"source":1,"name":"One","streamUrl":"http://tv.example/1","favourite":true}]}""",
        )
        assertNull(old.picks)
        assertNull(old.settings.myTeams)
        assertNull(old.settings.competitions)
        assertNull(old.settings.idleStopHours)
        assertNull(old.settings.guideComfortable)
        assertNull(old.settings.sportsGuides)
        assertEquals(1, old.channels.single().nth)
    }
}
