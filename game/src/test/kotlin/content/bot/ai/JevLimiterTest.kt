package content.bot.ai

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JevLimiterTest {

    private var nanos = 0L

    private fun limiter(perSecond: Int = 3) = JevLimiter(perSecond) { nanos }

    private fun advance(millis: Long) {
        nanos += millis * 1_000_000
    }

    @Test
    fun `Bucket allows its budget and rejects the next request`() {
        val limiter = limiter(perSecond = 3)

        repeat(3) { assertTrue(limiter.allow(), "request $it") }
        assertFalse(limiter.allow())
    }

    @Test
    fun `Bucket refills over time`() {
        val limiter = limiter(perSecond = 2)
        repeat(2) { limiter.allow() }
        assertFalse(limiter.allow())

        advance(500)

        assertTrue(limiter.allow())
    }

    @Test
    fun `Bucket does not accumulate beyond its budget while idle`() {
        val limiter = limiter(perSecond = 2)

        advance(60_000)

        assertTrue(limiter.allow())
        assertTrue(limiter.allow())
        assertFalse(limiter.allow())
    }

    @Test
    fun `Circuit opens after consecutive failures and closes after the cooldown`() {
        val limiter = limiter(perSecond = 100)
        repeat(5) { limiter.failure() }

        assertTrue(limiter.paused())
        assertFalse(limiter.allow())

        advance(60_000)

        assertFalse(limiter.paused())
        assertTrue(limiter.allow())
    }

    @Test
    fun `A success resets the failure count before the circuit opens`() {
        val limiter = limiter(perSecond = 100)
        repeat(4) { limiter.failure() }
        limiter.success()
        repeat(4) { limiter.failure() }

        assertFalse(limiter.paused())
    }

    @Test
    fun `An explicit pause is capped`() {
        val limiter = limiter(perSecond = 100)

        limiter.pause(600_000)
        advance(60_000)

        assertFalse(limiter.paused())
    }

    @Test
    fun `Drops are counted for both an empty bucket and an open circuit`() {
        val limiter = limiter(perSecond = 1)
        limiter.allow()

        assertFalse(limiter.allow())
        limiter.pause(1_000)
        assertFalse(limiter.allow())

        assertTrue(limiter.drops >= 2)
    }
}
