package dev.sysmoon.ferry.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelChoicesTest {
    private fun url(stream: Int) = "http://tv.example/live/u/p/$stream.ts"
    private fun channel(id: String, stream: Int, name: String = id, group: String? = "News", tvg: String? = null, primary: String? = null, quality: Int = 0) =
        ChannelEntity(id, 1, name, tvg, null, group, url(stream), stream, null, primaryId = primary, quality = quality)
    private fun choice(id: String, stream: Int, favourite: Boolean = false, hidden: Boolean? = null, order: Int = Int.MAX_VALUE) =
        ChannelChoice(1, "1:x$stream", id, favourite, hidden, order)
    private fun apply(channels: List<ChannelEntity>, choices: List<ChannelChoice>, hiddenGroups: Set<String> = emptySet(), merging: Boolean = true, here: Set<String> = emptySet()) =
        ChannelChoices.apply(channels, choices, hiddenGroups, merging, here)
    /** The table after an edit, as [ChannelDao.apply] leaves it. */
    private fun List<ChannelChoice>.after(edit: ChannelChoices.Edit): List<ChannelChoice> {
        val rows = associateByTo(LinkedHashMap()) { it.streamKey to it.channelId }
        edit.drop.forEach { rows.remove(it.streamKey to it.channelId) }
        edit.save.forEach { rows[it.streamKey to it.channelId] = it }
        return rows.values.toList()
    }

    // ---- Finding a channel's choice again

    @Test fun aChannelMissingFromOneRefreshComesBackAsItWas() {
        val choices = listOf(choice("a", 1, favourite = true, order = 3), choice("b", 2, hidden = true))
        val without = apply(listOf(channel("c", 9)), choices)
        assertEquals("nothing is forgotten", choices, choices.after(without.edit))
        val back = apply(listOf(channel("a", 1), channel("b", 2), channel("c", 9)), choices.after(without.edit)).channels
        assertTrue(back[0].favourite); assertEquals(3, back[0].sortOrder)
        assertTrue(back[1].hidden)
        assertFalse(back[2].favourite || back[2].hidden)
    }

    @Test fun aRenamedChannelIsFoundByItsStream() {
        val renamed = apply(listOf(channel("new", 1)), listOf(choice("old", 1, favourite = true)))
        assertTrue(renamed.channels.single().favourite)
        // Remembered under the new name too, so the stream can change next.
        assertEquals(listOf(choice("new", 1, favourite = true)), renamed.edit.save)
        assertTrue(renamed.edit.drop.isEmpty())
    }

    @Test fun aChannelOnANewStreamIsFoundByItsId() {
        val moved = apply(listOf(channel("a", 7)), listOf(choice("a", 1, hidden = true)))
        assertTrue(moved.channels.single().hidden)
        // Moved, not copied: some playlists change every URL at every refresh.
        assertEquals(listOf(choice("a", 7, hidden = true)), moved.edit.save)
        assertEquals(listOf(choice("a", 1, hidden = true)), moved.edit.drop)
    }

    @Test fun aReusedStreamDoesNotPassTheChoiceOn() {
        val out = apply(listOf(channel("a", 7), channel("other", 1)), listOf(choice("a", 1, favourite = true))).channels
        assertEquals(listOf(true, false), out.map { it.favourite })
    }

    @Test fun sameNamedCopiesKeepTheirOwnChoicesWhenShuffled() {
        // "a" and "a-2" share a name; the playlist now lists them the other way round.
        val out = apply(listOf(channel("a", 2), channel("a-2", 1)), listOf(choice("a", 1, favourite = true))).channels
        assertEquals(listOf(url(1)), out.filter { it.favourite }.map { it.streamUrl })
    }

    // ---- Groups and single channels

    @Test fun aChannelFollowsItsGroupUnlessItHasItsOwnChoice() {
        val channels = listOf(channel("a", 1), channel("b", 2), channel("c", 3, group = "Kids"), channel("d", 4, group = "Kids"))
        val choices = listOf(choice("b", 2, hidden = false), choice("d", 4, hidden = true))
        fun hidden(groups: Set<String>) = apply(channels, choices, groups).channels.filter { it.hidden }.map { it.id }
        assertEquals("b was shown by hand, d hidden by hand", listOf("a", "d"), hidden(setOf("News")))
        assertEquals(listOf("d"), hidden(emptySet()))
        assertEquals("a favourite is no reason to show it", listOf("a"), apply(channels.take(1), listOf(choice("a", 1, favourite = true)), setOf("News")).channels.filter { it.hidden }.map { it.id })
    }

    @Test fun aGroupMissingFromThePageStaysHidden() {
        val all = listOf("News", "Kids", "New one")
        assertEquals(setOf("Kids", "Away"), ChannelChoices.groupsToHide(all, setOf("News", "New one"), hiddenBefore = setOf("News", "Away")))
    }

    // ---- Every stream of a channel

    private val row = listOf(
        channel("fhd", 1, "News One FHD", tvg = "one.uk"),
        channel("hd", 2, "News One HD", tvg = "one.uk", primary = "fhd"),
    )

    @Test fun hidingCoversEveryStreamAndSurvivesARefresh() {
        val choices = emptyList<ChannelChoice>().after(ChannelChoices.hide(row, emptyList(), true))
        assertEquals(setOf("fhd", "hd"), choices.filter { it.hidden == true }.map { it.channelId }.toSet())
        // The provider drops the best stream: the other one mustn't appear in its place.
        val left = apply(listOf(channel("hd", 2, "News One HD", tvg = "one.uk")), choices)
        assertTrue(left.channels.single().hidden)
    }

    @Test fun aBackupAddedLaterIsHiddenWithItsChannel() {
        val choices = emptyList<ChannelChoice>().after(ChannelChoices.hide(row, emptyList(), true))
        val refreshed = listOf(row[0], row[1], channel("uhd", 3, "News One 4K", tvg = "One.uk"), channel("two", 4, "News Two", tvg = "two.uk"))
        val out = apply(refreshed, choices)
        assertEquals(listOf(true, true, true, false), out.channels.map { it.hidden })
        assertEquals(1, Duplicates.merge(out.channels, true).count { it.primaryId == null && it.hidden })
        // Remembered, so showing the group later leaves it alone too.
        assertEquals(listOf(choice("uhd", 3, hidden = true)), out.edit.save)
        assertFalse("each copy is its own channel without merging", apply(refreshed, choices, merging = false).channels[2].hidden)
    }

    @Test fun aRefreshHidesNothingThatIsOnShow() {
        // 0.8.3 hid one copy and let the other come back, and merging may have been off until now.
        val hd = channel("hd", 2, "News One HD", tvg = "one.uk")
        val refreshed = listOf(row[0], hd)
        assertEquals("already on show", listOf(true, false), apply(refreshed, listOf(choice("fhd", 1, hidden = true)), here = setOf("fhd", "hd")).channels.map { it.hidden })
        val starred = apply(refreshed, listOf(choice("fhd", 1, hidden = true), choice("hd", 2, favourite = true)))
        assertEquals("a favourite, even one that has been away", listOf(true, false), starred.channels.map { it.hidden })
        assertTrue(starred.edit.save.isEmpty())
    }

    @Test fun showingAgainCoversEveryStreamAndOldChoices() {
        val hidden = emptyList<ChannelChoice>().after(ChannelChoices.hide(row, emptyList(), true)) + choice("former name", 2, hidden = true)
        val shown = hidden.after(ChannelChoices.hide(row, hidden, false))
        assertTrue(apply(row, shown, setOf("News")).channels.none { it.hidden })
        assertTrue(shown.none { it.hidden == true })
    }

    @Test fun removingAFavouriteLeavesNothingToBringItBack() {
        val before = listOf(choice("fhd", 1, favourite = true), choice("former name", 1, favourite = true, hidden = false), choice("hd", 2, favourite = true))
        val after = before.after(ChannelChoices.favourite(row, before, false))
        assertTrue(after.none { it.favourite })
        assertEquals("only choices that still say something are kept", listOf("former name"), after.map { it.channelId })
    }

    @Test fun aFavouriteGoesOnTheRowNotOnEachCopy() {
        val after = emptyList<ChannelChoice>().after(ChannelChoices.favourite(row, emptyList(), true))
        assertEquals(listOf(choice("fhd", 1, favourite = true)), after)
    }

    @Test fun aNewPlaceReplacesOlderOnes() {
        val before = listOf(choice("hd", 2, favourite = true, order = 1))
        val after = before.after(ChannelChoices.place(row, before, 8))
        val merged = Duplicates.merge(apply(row.map { it.copy(primaryId = null) }, after).channels, true)
        assertEquals(8, merged.first { it.primaryId == null }.sortOrder)
        assertTrue(merged.first { it.primaryId == null }.favourite)
    }

    // ---- A favourite whose stream the provider dropped

    @Test fun aDroppedStreamPassesItsStarToAnotherOfTheRow() {
        val choices = listOf(choice("fhd", 1, favourite = true, order = 2))
        val playlist = listOf(channel("sd", 3, "News One SD", tvg = "one.uk"), channel("hd", 2, "News One HD", tvg = "one.uk"))
        val old = row.mapIndexed { i, ch -> ch.copy(quality = 1000 - i) } + channel("sd", 3, "News One SD", primary = "fhd")
        val edit = ChannelChoices.passOn(choices, playlist, old)
        assertEquals(listOf(choice("hd", 2, favourite = true, order = 2)), edit.save)
        assertEquals("one star, not two when the stream returns", choices, edit.drop)
    }

    @Test fun aRowThatHasGoneKeepsItsStarForLater() {
        val choices = listOf(choice("fhd", 1, favourite = true))
        val edit = ChannelChoices.passOn(choices, listOf(channel("other", 9)), row)
        assertTrue(edit.save.isEmpty() && edit.drop.isEmpty())
        assertEquals(choices, ChannelChoices.missing(choices, listOf(channel("other", 9))))
        assertTrue("renamed is not missing", ChannelChoices.missing(choices, listOf(channel("new name", 1))).isEmpty())
    }

    // ---- Import and upgrade

    @Test fun importedChoicesFindTheirChannels() {
        val imported = ChannelChoices.imported(1, listOf(ChannelPrefs("a", true, false, 4, url(1)), ChannelPrefs("b", false, true, Int.MAX_VALUE, url(2))))
        val out = apply(listOf(channel("a", 1), channel("b", 2)), imported).channels
        assertTrue(out[0].favourite && !out[0].hidden && out[0].sortOrder == 4)
        assertTrue(out[1].hidden)
    }

    @Test fun aChoiceIsFoundFromItsStreamAlone() {
        for (url in listOf(url(7), "http://tv.example/u/p/12?token=x", "bbc:bbc_one_london")) {
            assertEquals(url, streamKey(1, url), streamKey(1, streamOf(streamKey(3, url)).also { assertFalse(it, "token" in it) }))
        }
        assertTrue("nothing chosen is nothing to keep", ChannelChoices.imported(1, listOf(ChannelPrefs("a", false, null, Int.MAX_VALUE, url(1)))).isEmpty())
    }

    @Test fun upgradeTellsHiddenChannelsFromHiddenGroups() {
        fun row(id: String, stream: Int, group: String?, hidden: Boolean, favourite: Boolean = false, primary: String? = null, order: Int = Int.MAX_VALUE) =
            ChannelChoices.Row(1, id, url(stream), group, primary, favourite, hidden, order)
        val rows = listOf(
            row("by group", 1, "Kids", hidden = true),
            row("by hand", 2, "News", hidden = true),
            row("its backup", 3, "News", hidden = false, primary = "by hand"),
            row("no group", 4, null, hidden = true),
            row("shown favourite", 5, "Kids", hidden = false, favourite = true),
            row("favourite", 6, "News", hidden = false, favourite = true, order = 0),
            row("hidden favourite", 7, "Kids", hidden = true, favourite = true),
        )
        assertEquals(
            listOf(
                choice("by hand", 2, hidden = true), choice("its backup", 3, hidden = true), choice("no group", 4, hidden = true),
                choice("shown favourite", 5, favourite = true, hidden = false), choice("favourite", 6, favourite = true, order = 0),
                choice("hidden favourite", 7, favourite = true),
            ),
            ChannelChoices.fromV6(rows, setOf("Kids")),
        )
    }
}
