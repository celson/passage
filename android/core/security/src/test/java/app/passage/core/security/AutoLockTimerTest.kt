package app.passage.core.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLockTimerTest {

    private var now = 1_000L
    private val timer = AutoLockTimer(delayMs = 60_000L) { now }

    @Test
    fun doesNotExpireInTheForeground() {
        now += 3_600_000L
        assertFalse(timer.isExpired())
        assertFalse(timer.onForeground())
    }

    @Test
    fun expiresAtTheDeadline() {
        timer.onBackground()
        now += 59_999L
        assertFalse(timer.isExpired())
        now += 1L
        assertTrue(timer.isExpired())
        assertTrue(timer.onForeground())
    }

    @Test
    fun returningInTimeRestartsTheCount() {
        timer.onBackground()
        now += 50_000L
        assertFalse(timer.onForeground())

        timer.onBackground()
        now += 50_000L
        assertFalse(timer.onForeground())
    }

    @Test
    fun secondStopKeepsTheEarlierTime() {
        timer.onBackground()
        now += 40_000L
        timer.onBackground()
        now += 20_000L
        assertTrue(timer.onForeground())
    }
}
