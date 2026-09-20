package content.bot.ai

/**
 * Request and response shapes for the activity-selection model.
 *
 * All questions in one request share the same state and are answered in parallel, so asking several
 * costs little beyond their own text. Instructions are phrased positively throughout: the model is
 * documented as reading negation literally, so an option is excluded by leaving it out of
 * [Question.Choice.criteria] rather than by telling the model to avoid it.
 */
sealed interface Question {
    fun fields(): Map<String, Any>

    /** Pick one of [criteria]. Ids are the choices; values describe them. */
    class Choice(private val instructions: String, val criteria: Map<String, String>) : Question {
        override fun fields(): Map<String, Any> = linkedMapOf("type" to "choice", "instructions" to instructions, "criteria" to criteria)
    }

    /**
     * Rate against ordered levels, described in words rather than numbers.
     *
     * Levels are sent as an ordered list, not a map: the api rejects an object here, and the
     * response refers to each level by its index.
     */
    class Score(private val instructions: String, val levels: List<String>) : Question {
        override fun fields(): Map<String, Any> = linkedMapOf("type" to "score", "instructions" to instructions, "criteria" to levels)
    }

    /** A yes/no question where the probability itself is the signal. */
    class Noul(private val instructions: String) : Question {
        override fun fields(): Map<String, Any> = linkedMapOf("type" to "noul", "instructions" to instructions)
    }
}

class JevRequest(
    val bot: String,
    val model: String,
    /** Named fields describing the situation. Text only; every number already reduced to a word. */
    val state: Map<String, Any>,
    val questions: Map<String, Question>,
) {
    constructor(bot: String, model: String, state: BotState, questions: Map<String, Question>) :
        this(bot, model, state.fields(), questions)

    fun body(): String = Json.write(
        linkedMapOf(
            "state" to state,
            "model" to model,
            "questions" to questions.mapValues { it.value.fields() },
        ),
    )
}

/** One question's answer. Absent fields stay null rather than defaulting to something plausible. */
class JevAnswer(
    val choice: String? = null,
    val probabilities: Map<String, Double> = emptyMap(),
    val confidence: Double? = null,
    val score: Double? = null,
    val noul: Double? = null,
)

class JevAnswers(val answers: Map<String, JevAnswer>, val inputTokens: Int = 0) {
    operator fun get(id: String): JevAnswer? = answers[id]
}

/** An answered request, with what it cost to ask. */
class JevResponse(val answers: JevAnswers, val latencyMs: Long)

/**
 * Map an ordered score onto a range of tick budgets.
 *
 * The response reports a position along the levels rather than one of them, so a budget between two
 * positions is interpolated. The model is never asked for a number itself.
 */
fun scoreTicks(score: Double?, budgets: DoubleArray): Int {
    if (score == null) {
        return 0
    }
    val index = score.coerceIn(0.0, (budgets.size - 1).toDouble())
    val low = budgets[index.toInt()]
    val high = budgets[(index.toInt() + 1).coerceAtMost(budgets.lastIndex)]
    return (low + (high - low) * (index - index.toInt())).toInt()
}

object JevProtocol {

    /**
     * Read a response body. Returns null when the body isn't usable at all; individual questions
     * that are missing or malformed are simply absent from the result, so a partial response still
     * yields whatever did parse.
     */
    fun parse(body: String): JevAnswers? {
        val root = Json.read(body) as? Map<*, *> ?: return null
        val answers = root["answers"] as? Map<*, *> ?: return null
        val parsed = LinkedHashMap<String, JevAnswer>()
        for ((key, value) in answers) {
            val id = key as? String ?: continue
            val fields = value as? Map<*, *> ?: continue
            parsed[id] = JevAnswer(
                choice = fields["choice"] as? String,
                probabilities = probabilities(fields["probabilities"]),
                confidence = fields["confidence"] as? Double,
                score = fields["score"] as? Double,
                noul = fields["noul"] as? Double,
            )
        }
        if (parsed.isEmpty()) {
            return null
        }
        return JevAnswers(parsed, tokens(root["usage"]))
    }

    private fun tokens(value: Any?): Int {
        val usage = value as? Map<*, *> ?: return 0
        return (usage["input_tokens"] as? Double)?.toInt() ?: 0
    }

    private fun probabilities(value: Any?): Map<String, Double> {
        val map = value as? Map<*, *> ?: return emptyMap()
        val probabilities = LinkedHashMap<String, Double>()
        for ((key, probability) in map) {
            val id = key as? String ?: continue
            val weight = probability as? Double ?: continue
            probabilities[id] = weight
        }
        return probabilities
    }
}
