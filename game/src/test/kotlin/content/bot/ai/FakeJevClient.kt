package content.bot.ai

/** Records requests and replies only when told to, so tests control exactly when a plan arrives. */
class FakeJevClient : JevClient {
    val requests = mutableListOf<JevRequest>()
    private val pending = mutableListOf<Pair<JevRequest, (JevAnswers) -> Unit>>()

    override fun request(request: JevRequest, onResult: (JevAnswers) -> Unit) {
        requests.add(request)
        pending.add(request to onResult)
    }

    /** Deliver [answers] for every outstanding request, as the http client would from an IO thread. */
    fun respond(answers: JevAnswers) {
        val outstanding = pending.toList()
        pending.clear()
        for ((_, onResult) in outstanding) {
            onResult(answers)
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
