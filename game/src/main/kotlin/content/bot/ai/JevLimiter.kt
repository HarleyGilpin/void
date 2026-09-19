package content.bot.ai

/**
 * Request budget and circuit breaker for [JevClient].
 *
 * The documented rate limit is on requests rather than tokens, so the bucket counts requests. All
 * state is touched from IO threads, hence the synchronisation; the game thread never calls in here.
 *
 * @param nanos injectable clock so tests don't sleep.
 */
class JevLimiter(
    private val perSecond: Int,
    private val nanos: () -> Long = System::nanoTime,
) {
    private var allowance: Double = perSecond.toDouble()
    private var updated: Long = nanos()
    private var pausedUntil: Long = 0
    private var failures: Int = 0

    var drops: Int = 0
        private set

    @Synchronized
    fun allow(): Boolean {
        val now = nanos()
        if (now < pausedUntil) {
            drops++
            return false
        }
        allowance = (allowance + (now - updated) / NANOS_PER_SECOND * perSecond).coerceAtMost(perSecond.toDouble())
        updated = now
        if (allowance < 1.0) {
            drops++
            return false
        }
        allowance -= 1.0
        return true
    }

    @Synchronized
    fun dropped() {
        drops++
    }

    @Synchronized
    fun success() {
        failures = 0
    }

    /** Opens the breaker once [FAILURES] requests fail in a row, then lets one probe through. */
    @Synchronized
    fun failure() {
        failures++
        if (failures < FAILURES) {
            return
        }
        failures = 0
        pause(BREAKER_MS)
    }

    /** Stop sending for [millis], or a default backoff when the server didn't say how long. */
    @Synchronized
    fun pause(millis: Long) {
        val wait = if (millis > 0) millis.coerceAtMost(MAX_PAUSE_MS) else BREAKER_MS
        pausedUntil = nanos() + wait * NANOS_PER_MILLI
    }

    @Synchronized
    fun paused(): Boolean = nanos() < pausedUntil

    private companion object {
        const val FAILURES = 5
        const val BREAKER_MS = 60_000L
        const val MAX_PAUSE_MS = 60_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
