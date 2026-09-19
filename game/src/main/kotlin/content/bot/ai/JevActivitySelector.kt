package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import content.bot.Bot
import content.bot.behaviour.activity.BotActivity
import content.bot.behaviour.condition.BotSkillLevel
import content.entity.death.weightedSample
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.event.AuditLog
import world.gregs.voidps.type.random
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Picks bot activities using an external classification model.
 *
 * The decision is prefetched, never fetched on demand: [select] is a pure lookup against a cached
 * plan and every path that doesn't have a usable one falls back to the behaviour of
 * [RandomActivitySelector]. Responses arrive on IO threads and are parked on a queue that [tick]
 * drains, so the plan cache stays owned by the game thread and nothing derived from a Player ever
 * crosses a thread boundary.
 */
class JevActivitySelector(
    private val client: JevClient,
    private val descriptions: ActivityDescriptions,
    private val settings: JevSettings,
) : ActivitySelector {

    private val logger = InlineLogger("JevActivitySelector")
    private val plans = HashMap<String, BotAiMemory>()
    private val arrivals = ConcurrentLinkedQueue<Pair<String, BotPlan>>()
    private val weights = ArrayList<Pair<BotActivity, Double>>(64)

    override fun tick() {
        while (true) {
            val (name, plan) = arrivals.poll() ?: return
            val memory = plans[name] ?: continue
            memory.plan = plan
        }
    }

    override fun added(bot: Bot) {
        plans[bot.player.accountName] = BotAiMemory(archetype(), GameLoop.tick)
    }

    override fun removed(bot: Bot) {
        plans.remove(bot.player.accountName)
    }

    override fun select(bot: Bot, candidates: List<BotActivity>, previous: BotActivity?): BotActivity? {
        val memory = plans[bot.player.accountName] ?: return fallback(bot, candidates, previous, "no_memory")
        val tick = GameLoop.tick
        val plan = memory.plan
        if (plan != null && previous != null && tick - memory.activityStartTick < plan.stickTicks) {
            return previous
        }
        val chosen = choose(bot, candidates, plan, tick)
        val activity = chosen ?: fallback(bot, candidates, previous, reason(plan, tick))
        record(memory, activity, tick)
        maybeRefresh(bot, memory, candidates, tick)
        return activity
    }

    /** Weight-sample the plan rather than taking its top answer, so bots don't all pick the same thing. */
    private fun choose(bot: Bot, candidates: List<BotActivity>, plan: BotPlan?, tick: Int): BotActivity? {
        if (plan == null || tick - plan.tick > settings.planTtlTicks) {
            return null
        }
        weights.clear()
        var total = 0.0
        for (candidate in candidates) {
            val weight = plan.weights[candidate.id] ?: continue
            val adjusted = weight * areaFactor(bot, plan, candidate)
            if (adjusted <= 0.0) {
                continue
            }
            weights.add(candidate to adjusted)
            total += adjusted
        }
        if (weights.isEmpty() || total <= 0.0) {
            return null
        }
        val activity = weightedSample(weights) ?: return null
        AuditLog.event(bot, "ai_plan", plan.id, activity.id, bucket(plan.confidence), plan.stickTicks, bucket(plan.bankFirst), candidates.size)
        return activity
    }

    /**
     * Nudge towards or away from the bot's current area using the model's own read of whether the
     * player is about to move on. Reversible and cheap; the probabilities still decide the outcome.
     */
    private fun areaFactor(bot: Bot, plan: BotPlan, candidate: BotActivity): Double {
        if (!settings.useAreaSignal) {
            return 1.0
        }
        val area = descriptions.area(candidate.id)
        if (area == "any") {
            return 1.0
        }
        val shift = settings.areaWeight * (plan.leavingArea - 0.5)
        val here = descriptions.area(currentActivity(bot))
        return if (area == here) (1.0 - shift).coerceAtLeast(0.05) else (1.0 + shift).coerceAtLeast(0.05)
    }

    private fun currentActivity(bot: Bot): String = plans[bot.player.accountName]?.lastActivity ?: ""

    private fun fallback(bot: Bot, candidates: List<BotActivity>, previous: BotActivity?, reason: String): BotActivity? {
        AuditLog.event(bot, "ai_fallback", reason, candidates.size)
        return previous ?: candidates.randomOrNull(random)
    }

    private fun reason(plan: BotPlan?, tick: Int): String = when {
        plan == null -> "no_plan"
        tick - plan.tick > settings.planTtlTicks -> "stale_plan"
        else -> "no_overlap"
    }

    private fun record(memory: BotAiMemory, activity: BotActivity?, tick: Int) {
        if (activity == null || activity.id == memory.lastActivity) {
            return
        }
        if (memory.lastActivity.isNotEmpty()) {
            memory.remember(descriptions.text(memory.lastActivity))
        }
        memory.lastActivity = activity.id
        memory.activityStartTick = tick
        memory.plan = null
    }

    private fun maybeRefresh(bot: Bot, memory: BotAiMemory, candidates: List<BotActivity>, tick: Int) {
        if (memory.plan != null || candidates.isEmpty()) {
            return
        }
        // Int.MIN_VALUE means "never requested"; subtracting it would overflow.
        if (memory.lastRequestTick != NEVER && tick - memory.lastRequestTick < settings.minIntervalTicks) {
            return
        }
        memory.lastRequestTick = tick
        val offered = candidates.take(settings.maxCandidates)
        val criteria = LinkedHashMap<String, String>(offered.size)
        for (activity in offered) {
            criteria[activity.id] = descriptions.text(activity.id)
        }
        val name = bot.player.accountName
        // Building the state reads a lot of player state; if any of it is unavailable, drop the
        // request rather than letting it escape into the bot's tick.
        val state = try {
            BotStateSnapshot.snapshot(bot, memory, descriptions, skills(offered), tick)
        } catch (exception: Exception) {
            logger.warn(exception) { "Unable to describe bot '$name' for activity selection." }
            return
        }
        val request = JevRequest(name, settings.model, state, questions(criteria))
        client.request(request) { answers -> arrivals.add(name to plan(answers, criteria.keys, tick)) }
    }

    /** Only the skills some offered activity actually gates on; unrelated state distracts the model. */
    private fun skills(offered: List<BotActivity>): Set<Skill> {
        val skills = LinkedHashSet<Skill>()
        for (activity in offered) {
            for (requirement in activity.requires) {
                if (requirement is BotSkillLevel) {
                    skills.add(requirement.skill)
                }
            }
        }
        return skills
    }

    private fun questions(criteria: Map<String, String>): Map<String, Question> = linkedMapOf(
        "activity" to Question.Choice(ACTIVITY, criteria),
        "stickiness" to Question.Score(STICKINESS, STICK_LEVELS),
        "bank_first" to Question.Noul(BANK),
        "leaving_area" to Question.Noul(LEAVING),
    )

    private fun plan(answers: JevAnswers, offered: Set<String>, tick: Int): BotPlan {
        val activity = answers["activity"]
        val weights = LinkedHashMap<String, Double>()
        for ((id, weight) in activity?.probabilities.orEmpty()) {
            if (id in offered && weight > 0.0) {
                weights[id] = weight
            }
        }
        // A choice with no usable distribution still tells us what it picked.
        if (weights.isEmpty()) {
            val choice = activity?.choice
            if (choice != null && choice in offered) {
                weights[choice] = 1.0
            }
        }
        return BotPlan(
            id = "plan_$tick",
            weights = weights,
            stickTicks = stickTicks(answers["stickiness"]?.score),
            leavingArea = answers["leaving_area"]?.noul ?: 0.5,
            bankFirst = answers["bank_first"]?.noul ?: 0.5,
            confidence = activity?.confidence ?: 0.0,
            tick = tick,
        )
    }

    /** Map the ordered score onto a tick budget; the model is never asked for a number itself. */
    private fun stickTicks(score: Double?): Int {
        if (score == null) {
            return 0
        }
        val index = score.coerceIn(0.0, (STICK_TICKS.size - 1).toDouble())
        val low = STICK_TICKS[index.toInt()]
        val high = STICK_TICKS[(index.toInt() + 1).coerceAtMost(STICK_TICKS.lastIndex)]
        return (low + (high - low) * (index - index.toInt())).toInt()
    }

    private fun archetype(): Archetype {
        val archetypes = descriptions.archetypes
        if (archetypes.isEmpty()) {
            return Archetype("player", "plays without any strong preference between activities")
        }
        return weightedSample(archetypes.map { it to it.weight }) ?: archetypes.first()
    }

    private fun bucket(probability: Double): String = when {
        probability >= 0.9 -> "high"
        probability >= 0.6 -> "medium"
        probability > 0.0 -> "low"
        else -> "none"
    }

    private companion object {
        const val NEVER = BotAiMemory.NEVER
        const val ACTIVITY = "This is a RuneScape player deciding what to do next. Pick what this particular player, " +
            "with this history and personality, would most plausibly do now. Prefer choices that follow on from what " +
            "they were just doing, that are near where they already are, and that match their personality."
        const val STICKINESS = "How long would this player keep doing the activity they choose before getting bored and doing something else?"
        const val BANK = "Would this player go to a bank before starting the next thing?"
        const val LEAVING = "Is this player about to leave the part of the world they are currently in?"

        /** Ordered lowest to highest; the response reports a score along these positions. */
        val STICK_LEVELS = listOf(
            "they would drop it almost immediately",
            "a few minutes",
            "ten or twenty minutes",
            "most of an hour",
            "the rest of their play session",
        )

        /** Ticks matching each stickiness level, at six hundred milliseconds per tick. */
        val STICK_TICKS = doubleArrayOf(0.0, 300.0, 1500.0, 4500.0, 9000.0)
    }
}
