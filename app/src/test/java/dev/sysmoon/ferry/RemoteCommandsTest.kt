package dev.sysmoon.ferry

import dev.sysmoon.ferry.player.PlayTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteCommandsTest {
    @Test
    fun aPlayPayloadNamesAChannelInAnyOfItsForms() {
        assertEquals(PlayTarget.Tvg("BBCOne.uk"), RemoteCommands.target("tvg:BBCOne.uk"))
        assertEquals(PlayTarget.Id("0f0f"), RemoteCommands.target(" id:0f0f "))
        assertEquals(PlayTarget.Number(101), RemoteCommands.target("number:101"))
        assertEquals("a bare number is a channel number here; favourites are looked up by name first", PlayTarget.Number(5), RemoteCommands.target("5"))
        assertEquals(PlayTarget.Name("Channel 5"), RemoteCommands.target("Channel 5"))
        assertNull(RemoteCommands.target("number:five"))
        assertNull(RemoteCommands.target("  "))
    }
}
