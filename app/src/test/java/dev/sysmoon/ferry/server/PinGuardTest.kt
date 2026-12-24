package dev.sysmoon.ferry.server

import dev.sysmoon.ferry.server.PinGuard.Answer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class PinGuardTest {
    private var now = 1_000_000L
    private val guard = PinGuard { now }
    private suspend fun guess(pin: String) = guard.check(pin) { yield(); "123456" }

    @Test
    fun guessesSentSideBySideGetNoMoreTriesThanOneAfterAnother() = runBlocking {
        val answers = (0 until 500).map { async(Dispatchers.Default) { guess("%06d".format(it)) } }.awaitAll()
        assertEquals(PinGuard.MAX_WRONG, answers.count { it == Answer.WRONG })
        assertEquals(495, answers.count { it == Answer.LOCKED })
        assertEquals("not even the right one, until the minute is up", Answer.LOCKED, guess("123456"))
        now += PinGuard.LOCK_MS
        assertEquals(Answer.RIGHT, guess("123 456"))
    }

    @Test
    fun theRightPinClearsTheCount() = runBlocking {
        repeat(3) {
            repeat(PinGuard.MAX_WRONG - 1) { assertEquals(Answer.WRONG, guess("000000")) }
            assertEquals(Answer.RIGHT, guess("123456"))
        }
    }
}
