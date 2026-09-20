package content.bot.ai

/**
 * Quantities about a bot, reduced to words.
 *
 * The model is documented as unreliable at arithmetic, counting and magnitudes, so no number
 * reaches it: a level is "skilled" and a combat level is "mid level". Bucketing lives here and
 * nowhere else, so two callers cannot describe the same bot in two different vocabularies.
 */
object BotStateSnapshot {

    fun level(level: Int): String = when {
        level < 10 -> "novice"
        level < 30 -> "beginner"
        level < 50 -> "competent"
        level < 70 -> "skilled"
        level < 90 -> "expert"
        else -> "master"
    }

    /**
     * Combat level runs from three to a hundred and thirty eight, so it cannot reuse the skill
     * bands. Boundaries follow how players actually talk about each other.
     */
    fun combat(level: Int): String = when {
        level < 20 -> "brand new"
        level < 45 -> "low level"
        level < 75 -> "mid level"
        level < 100 -> "high level"
        level < 126 -> "very high level"
        else -> "maxed"
    }
}
