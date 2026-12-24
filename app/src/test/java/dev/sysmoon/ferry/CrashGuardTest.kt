package dev.sysmoon.ferry

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashGuardTest {
    private fun exit(reason: Int, status: Int = 0, saysLowMemory: Boolean = true) = CrashGuard.describeExit(reason, status, saysLowMemory)

    @Test
    fun onlyRealCrashesAreReported() {
        assertNotNull(exit(ApplicationExitInfo.REASON_CRASH_NATIVE, 11))
        assertNotNull(exit(ApplicationExitInfo.REASON_ANR))
        assertNotNull(exit(ApplicationExitInfo.REASON_LOW_MEMORY))
        // A crash in Ferry's own code was recorded as it happened: not twice.
        for (reason in listOf(
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_EXIT_SELF, ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED, ApplicationExitInfo.REASON_OTHER, ApplicationExitInfo.REASON_PACKAGE_UPDATED, ApplicationExitInfo.REASON_PERMISSION_CHANGE,
        )) assertNull("$reason", exit(reason))
    }

    @Test
    fun aTvThatCannotSayItWasMemoryOnlySaysKilled() {
        assertNotNull(exit(ApplicationExitInfo.REASON_SIGNALED, 9, saysLowMemory = false))
        assertNull("this TV would have said", exit(ApplicationExitInfo.REASON_SIGNALED, 9, saysLowMemory = true))
        assertNull(exit(ApplicationExitInfo.REASON_SIGNALED, 15, saysLowMemory = false))
    }

    @Test
    fun theNoteLeftWithAndroidFitsAndComesBack() {
        val note = ExitNote("1.2.3+dev.45", "0123456789abcdef-2")
        assertEquals(note, ExitNote.decode(note.encode()))
        assertEquals(ExitNote("1.2.3", null), ExitNote.decode(ExitNote("1.2.3", null).encode()))
        assertTrue(ExitNote("x".repeat(300), "y".repeat(300)).encode().size <= 128)
        assertNull(ExitNote.decode(null))
        assertNull(ExitNote.decode(ByteArray(0)))
    }

    @Test
    fun aFreezeShowsWhatTheMainThreadWasStuckOn() {
        val trace = listOf("----- pid 1 -----", "\"worker\" prio=5", "  at a.b.C(C.kt:1)", "", "\"main\" prio=5 tid=1", "  at dev.sysmoon.ferry.X(X.kt:9)", "  at y", "", "\"last\"", "  at z")
        assertEquals("\"main\" prio=5 tid=1\n  at dev.sysmoon.ferry.X(X.kt:9)\n  at y", CrashGuard.mainThread(trace.asSequence()))
    }
}
