package dev.sysmoon.ferry.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XtreamClientTest {
    private val account = XtreamClient.Account("http://tv.example:8080", "ben smith", "p/a#ss?1+")

    @Test fun credentialsAreEncodedInLiveUrls() {
        assertEquals("http://tv.example:8080/live/ben%20smith/p%2Fa%23ss%3F1%2B/1234.ts", account.liveUrl("1234"))
        assertEquals("http://tv.example:8080/live/ben/pass/9.m3u8", XtreamClient.Account("http://tv.example:8080", "ben", "pass").liveUrl("9", "m3u8"))
    }

    @Test fun credentialsAreEncodedInQueries() {
        assertTrue(account.api("get_live_streams").endsWith("username=ben+smith&password=p%2Fa%23ss%3F1%2B&action=get_live_streams"))
    }

    @Test fun timeshiftKeepsEncodedCredentials() {
        val url = XtreamClient.timeshiftUrl(account.liveUrl("1234"), 0, 30 * 60_000L, "UTC")
        assertEquals("http://tv.example:8080/timeshift/ben%20smith/p%2Fa%23ss%3F1%2B/30/1970-01-01:00-00/1234.ts", url)
    }

    // ---- The channel list

    private val client = XtreamClient(okhttp3.OkHttpClient())
    private val plain = XtreamClient.Account("http://tv.example", "u", "p")
    private fun categories(json: String) = client.readCategories(json.byteInputStream())
    private fun streams(json: String, categories: Map<String, String?>) = client.readStreams(json.byteInputStream(), plain, categories)

    @Test fun streamsFollowTheProvidersCategoryOrder() {
        val groups = categories("""[{"category_id":"9","category_name":"News"},{"category_id":4,"category_name":"Kids"}]""")
        val list = streams(
            """[{"num":1,"name":"Kids One","stream_id":11,"category_id":"4","stream_type":"live"},
                {"num":"2","name":" News One ","stream_id":"12","category_id":9,"epg_channel_id":"news.uk","stream_icon":"http://logo","tv_archive":1,"tv_archive_duration":"3"},
                {"name":"A film","stream_id":13,"category_id":9,"stream_type":"movie"},
                {"name":null,"stream_id":14,"category_id":null,"epg_channel_id":"","stream_icon":"","tv_archive":0,"tv_archive_duration":"7"},
                {"name":"News Two","stream_id":15,"category_id":"9"}, {"name":"No stream"}, 7]""",
            groups,
        )
        assertEquals(listOf("News One", "News Two", "Kids One", "Channel 14"), list.map { it.name })
        assertEquals(listOf("News", "News", "Kids", null), list.map { it.group })
        assertEquals("http://tv.example/live/u/p/12.ts", list[0].url)
        assertEquals(listOf("news.uk", 2, 3), listOf(list[0].tvgId, list[0].number, list[0].catchupDays))
        assertEquals(listOf(null, null, null), listOf(list[3].tvgId, list[3].logo, list[3].catchupDays))
    }

    @Test fun repliesThatAreNotListsAreEmpty() {
        for (reply in listOf("[]", "{}", """{"user_info":{"auth":0}}""", "null", "false", "")) {
            assertTrue(reply, categories(reply).isEmpty())
            assertTrue(reply, streams(reply, emptyMap()).isEmpty())
        }
    }

    // ---- Connections in use

    @Test fun theAccountIsReadBackFromAStreamsAddress() {
        assertEquals(account, XtreamClient.account(account.liveUrl("1234")))
        assertEquals(plain, XtreamClient.account("http://tv.example/u/p/12"))
        assertEquals(plain, XtreamClient.account("http://tv.example/u/p/12.ts"))
        for (other in listOf("http://tv.example/one.m3u8", "http://tv.example/hls/news/live.m3u8", "bbc:bbc_one_london", ""))
            assertEquals(other, null, XtreamClient.account(other))
    }

    @Test fun connectionsInUse() {
        fun read(json: String) = client.readUsage(json.byteInputStream())?.toString()
        assertEquals("1 of 2", read("""{"user_info":{"auth":1,"active_cons":"1","max_connections":"2"}}"""))
        assertEquals("3 of 2", read("""{"user_info":{"active_cons":3,"max_connections":2},"server_info":{}}"""))
        assertEquals("1", read("""{"user_info":{"active_cons":1,"max_connections":null}}"""))
        for (reply in listOf("[]", "{}", """{"user_info":{"auth":0}}""", "")) assertEquals(reply, null, read(reply))
    }

    // ---- Diagnostics

    @Test fun catchupProbeMasksLogins() {
        val line = "#EXTINF:-1 catchup-source=\"http://tv.example/ben smith/p%2Fa/{utc}\" url=\"http://tv.example/get.php?username=ben+smith&password=p%2Fa\",One"
        val masked = CatchupProbe.mask(line, "ben%20smith", "p%2Fa")
        assertTrue(masked, "ben" !in masked && "p%2Fa" !in masked && masked.endsWith(",One"))
    }
}
