package content.bot.ai

/** Records requests and replies only when told to, so tests control exactly when a plan arrives. */
class FakeJevClient : JevClient {
    val requests = mutableListOf<JevRequest>()
    private val pending = mutableListOf<Triple<JevRequest, (JevResponse) -> Unit, () -> Unit>>()

    override fun request(request: JevRequest, onResult: (JevResponse) -> Unit, onFailure: () -> Unit) {
        requests.add(request)
        pending.add(Triple(request, onResult, onFailure))
    }

    /** Deliver [answers] for every outstanding request, as the http client would from an IO thread. */
    fun respond(answers: JevAnswers, latencyMs: Long = 120) {
        val outstanding = pending.toList()
        pending.clear()
        for ((_, onResult) in outstanding) {
            onResult(JevResponse(answers, latencyMs))
        }
    }

    /** Deliver [answers] to one bot's outstanding request, leaving anyone else's waiting. */
    fun respond(bot: String, answers: JevAnswers, latencyMs: Long = 120) {
        val outstanding = pending.filter { it.first.bot == bot }
        pending.removeAll(outstanding)
        for ((_, onResult) in outstanding) {
            onResult(JevResponse(answers, latencyMs))
        }
    }

    /** Drop every outstanding request, as the client does when the limiter or a server says no. */
    fun fail() {
        val outstanding = pending.toList()
        pending.clear()
        for ((_, _, onFailure) in outstanding) {
            onFailure()
        }
    }

    fun answers(
        weights: Map<String, Double>,
        score: Double? = null,
        leaving: Double? = null,
        bank: Double? = null,
    ) = JevAnswers(
        mapOf(
            "activity" to JevAnswer(choice = weights.maxByOrNull { it.value }?.key, probabilities = weights, confidence = weights.values.maxOrNull()),
            "stickiness" to JevAnswer(score = score),
            "leaving_area" to JevAnswer(noul = leaving),
            "bank_first" to JevAnswer(noul = bank),
        ),
    )
}
