package dev.sysmoon.ferry

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepLinksTest {
    @Test fun aRequestHeldBackByAndroidIsForgottenAfterAMinute() {
        assertFalse(DeepLinks.outOfDate(askedAt = 1_000, now = 1_300))
        assertFalse(DeepLinks.outOfDate(askedAt = 1_000, now = 61_000))
        assertTrue(DeepLinks.outOfDate(askedAt = 1_000, now = 61_001))
    }

    @Test fun oneWithoutATimeIsAlwaysGood() = assertFalse(DeepLinks.outOfDate(askedAt = -1, now = 90_000_000))
}
