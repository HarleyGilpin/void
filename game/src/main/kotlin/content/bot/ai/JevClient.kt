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
    /** Send [request]. [onResult] is invoked off the game thread, and not at all on failure. */
    fun request(request: JevRequest, onResult: (JevResponse) -> Unit)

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

    override fun request(request: JevRequest, onResult: (JevResponse) -> Unit) {
        if (disabled || !limiter.allow()) {
            return
        }
        if (inFlight.get() >= maxConcurrent) {
            limiter.dropped()
            return
        }
        inFlight.incrementAndGet()
        val handler = CoroutineExceptionHandler { _, exception ->
            inFlight.decrementAndGet()
            limiter.failure()
            logger.debug(exception) { "Activity selection request failed for '${request.bot}'." }
        }
        scope.launch(handler) {
            withContext(NonCancellable) {
                try {
                    send(request, onResult)
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
    }

    private suspend fun send(request: JevRequest, onResult: (JevResponse) -> Unit) {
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
                    logger.debug { "Unreadable activity selection response for '${request.bot}'." }
                    return
                }
                limiter.success()
                onResult(JevResponse(answers, latency))
            }
            401, 403 -> {
                disabled = true
                logger.error { "Activity selection rejected the api key (status $status); disabling for this session." }
            }
            429 -> {
                limiter.failure()
                limiter.pause(retryAfter(response))
            }
            in 500..599 -> {
                limiter.failure()
                limiter.pause(0)
            }
            else -> {
                limiter.failure()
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
