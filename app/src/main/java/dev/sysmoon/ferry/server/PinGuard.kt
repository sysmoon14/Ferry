package dev.sysmoon.ferry.server

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Checks pairing PINs one at a time: five wrong ones in a row and none is looked at for a minute.
 * Guesses sent side by side each used to pass the lock before any of them had been counted.
 */
internal class PinGuard(private val now: () -> Long = System::currentTimeMillis) {
    enum class Answer { RIGHT, WRONG, LOCKED }

    private val oneAtATime = Mutex()
    private var wrong = 0
    private var lockedUntil = 0L

    /** Only call this with the whole request already read, so nothing can be held open past the lock. */
    suspend fun check(given: String, pin: suspend () -> String): Answer = oneAtATime.withLock {
        if (now() < lockedUntil) return@withLock Answer.LOCKED
        if (given.filter(Char::isDigit) == pin()) { wrong = 0; return@withLock Answer.RIGHT }
        if (++wrong >= MAX_WRONG) { wrong = 0; lockedUntil = now() + LOCK_MS }
        Answer.WRONG
    }

    companion object {
        const val MAX_WRONG = 5
        const val LOCK_MS = 60_000L
    }
}
