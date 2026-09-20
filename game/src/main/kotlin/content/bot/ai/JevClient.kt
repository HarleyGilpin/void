package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sends activity-selection requests off the game thread.
 *
 * Requests are dropped rather than queued whenever the limiter, the circuit breaker or the in-flight
 * cap says no: the caller always has a working fallback, and a plan that arrives late is worse than
 * no plan at all.
 */
interface JevClient {
    /**
     * Send [request]. [onResult] is invoked off the game thread.
     *
     * Exactly one of [onResult] and [onFailure] runs, so a caller that marked a bot busy while it
     * waits always gets it back. Dropping a request is a failure like any other from here: the
     * caller cannot tell the difference and must not be left waiting either way.
     */
    fun request(request: JevRequest, onResult: (JevResponse) -> Unit, onFailure: () -> Unit = {})

    fun close() {}
}

class HttpJevClient(
    // Never logged, never serialised, never in a URI. Deliberately not a data class: a generated
    // toString() would print it.
    private val key: String,
    private val endpoint: String,
    private val timeoutMs: Long,
    private val maxConcurrent: Int,
    private val limiter: JevLimiter,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
) : JevClient {

    private val logger = InlineLogger("JevClient")
    private val inFlight = AtomicInteger()
    private val reported = mutableSetOf<Int>()

    @Volatile
    private var disabled = false

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(timeoutMs))
        .build()

    override fun request(request: JevRequest, onResult: (JevResponse) -> Unit, onFailure: () -> Unit) {
        if (disabled || !limiter.allow()) {
            notify(onFailure)
            return
        }
        if (inFlight.get() >= maxConcurrent) {
            limiter.dropped()
            notify(onFailure)
            return
        }
        inFlight.incrementAndGet()
        val handler = CoroutineExceptionHandler { _, exception ->
            inFlight.decrementAndGet()
            limiter.failure()
            notify(onFailure)
            logger.debug(exception) { "Activity selection request failed for '${request.bot}'." }
        }
        scope.launch(handler) {
            withContext(NonCancellable) {
                try {
                    send(request, onResult, onFailure)
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
    }

    /** A caller's own handling must not take the request machinery down with it. */
    private fun notify(onFailure: () -> Unit) {
        try {
            onFailure()
        } catch (exception: Exception) {
            logger.warn(exception) { "Failure handler threw." }
        }
    }

    private fun notify(onResult: (JevResponse) -> Unit, response: JevResponse) {
        try {
            onResult(response)
        } catch (exception: Exception) {
            logger.warn(exception) { "Result handler threw." }
        }
    }

    private suspend fun send(request: JevRequest, onResult: (JevResponse) -> Unit, onFailure: () -> Unit) {
        val http = HttpRequest.newBuilder(URI.create(endpoint))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $key")
            .timeout(Duration.ofMillis(timeoutMs))
            .POST(HttpRequest.BodyPublishers.ofString(request.body()))
            .build()
        val start = System.nanoTime()
        val response = client.sendAsync(http, HttpResponse.BodyHandlers.ofString()).await()
        val latency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        when (val status = response.statusCode()) {
            in 200..299 -> {
                val answers = JevProtocol.parse(response.body())
                if (answers == null) {
                    limiter.failure()
                    notify(onFailure)
                    logger.debug { "Unreadable activity selection response for '${request.bot}'." }
                    return
                }
                limiter.success()
                // Guarded like every other callback: a caller that throws in here used to escape
                // into the coroutine handler, which decremented the in-flight count a second time
                // and charged the limiter for a failure that never happened. Enough of those and
                // the concurrency cap stops holding and the breaker opens on everything.
                notify(onResult, JevResponse(answers, latency))
            }
            401, 403 -> {
                disabled = true
                notify(onFailure)
                logger.error { "Activity selection rejected the api key (status $status); disabling for this session." }
            }
            429 -> {
                limiter.failure()
                limiter.pause(retryAfter(response))
                notify(onFailure)
            }
            in 500..599 -> {
                limiter.failure()
                limiter.pause(0)
                notify(onFailure)
            }
            else -> {
                limiter.failure()
                notify(onFailure)
                if (reported.add(status)) {
                    logger.warn { "Activity selection returned status $status: ${response.body().take(200)}" }
                }
            }
        }
    }

    private fun retryAfter(response: HttpResponse<String>): Long {
        val header = response.headers().firstValue("Retry-After").orElse(null) ?: return 0
        val seconds = header.toLongOrNull() ?: return 0
        return seconds * 1000
    }

    override fun close() {
        scope.cancel()
    }
}
