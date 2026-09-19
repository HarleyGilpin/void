package content.bot.ai

/**
 * Per-bot state for activity selection that doesn't belong on [content.bot.Bot] itself.
 *
 * Game thread only. Everything here is read when building a [BotState] and written when a plan
 * arrives or an activity changes; none of it crosses a thread boundary.
 */
class BotAiMemory(
    val archetype: Archetype,
    val spawnTick: Int,
) {
    /** Most recent finished activities, oldest first. Capped at [RECENT]. */
    val recent = ArrayDeque<String>()

    var plan: BotPlan? = null

    /** Tick the last model request was sent, used for the per-bot cooldown. [NEVER] until one is. */
    var lastRequestTick: Int = NEVER

    /** Tick the current activity started, used for run length and the stickiness budget. */
    var activityStartTick: Int = 0

    var lastActivity: String = ""

    var lastLevelled: String = ""

    var lastLevelledTick: Int = NEVER

    fun remember(entry: String) {
        if (recent.size >= RECENT) {
            recent.removeFirst()
        }
        recent.addLast(entry)
    }

    companion object {
        const val RECENT = 5

        /** Sentinel for "this hasn't happened yet"; never used in tick arithmetic. */
        const val NEVER = Int.MIN_VALUE
    }
}

/**
 * A model's answer, cached until it is used or goes stale.
 *
 * @param weights activity id to relative weight, already restricted to the ids that were offered.
 * @param stickTicks how long the bot should stay on its chosen activity before reconsidering.
 * @param leavingArea probability the bot is about to leave its current part of the world.
 * @param bankFirst probability the bot would bank before starting the next activity.
 * @param tick the tick the plan arrived, for staleness checks.
 * @param latencyMs how long the request took, recorded for monitoring.
 * @param inputTokens tokens the request was billed for, recorded for monitoring.
 */
class BotPlan(
    val id: String,
    val weights: Map<String, Double>,
    val stickTicks: Int,
    val leavingArea: Double,
    val bankFirst: Double,
    val confidence: Double,
    val tick: Int,
    val latencyMs: Long = 0,
    val inputTokens: Int = 0,
)
