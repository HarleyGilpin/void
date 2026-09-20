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

    /** Generated text reads like an identifier, which is what a zero-shot model reads worst. */
    override fun loaded(activities: Set<String>) {
        descriptions.warnUncovered(activities)
    }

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
        if (plan == null) {
            return null
        }
        if (tick - plan.tick > settings.planTtlTicks) {
            // Dropped rather than left sitting there: [maybeRefresh] only asks when there is no
            // plan at all, and [record] only clears one when the activity changes, so a bot that
            // keeps choosing the same thing used to hold a stale plan - and go unasked - for the
            // rest of the session.
            plans[bot.player.accountName]?.plan = null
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
        AuditLog.event(bot, "ai_plan", plan.id, activity.id, bucket(plan.confidence), plan.stickTicks, likelihood(plan.bankFirst), candidates.size)
        val memory = plans[bot.player.accountName]
        BotAiLog.decision(
            bot = bot.player.accountName,
            archetype = memory?.archetype?.id ?: "",
            previous = memory?.lastActivity ?: "",
            chosen = activity.id,
            plan = plan,
            // The sampler only ever saw these, renormalised. Reporting against the raw plan names
            // a winner that may have been filtered out before the draw.
            available = weights.map { it.first.id to it.second / total }.sortedByDescending { it.second },
            candidates = candidates.size,
        )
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
        BotAiLog.fallback(bot.player.accountName, reason, candidates.size)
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
        client.request(request, { response -> arrivals.add(name to plan(response, criteria.keys, tick)) })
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

    private fun plan(response: JevResponse, offered: Set<String>, tick: Int): BotPlan {
        val answers = response.answers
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
            latencyMs = response.latencyMs,
            inputTokens = answers.inputTokens,
        )
    }

    private fun stickTicks(score: Double?): Int = scoreTicks(score, STICK_TICKS)

    private fun archetype(): Archetype {
        val archetypes = descriptions.archetypes
        if (archetypes.isEmpty()) {
            return Archetype("player", "plays without any strong preference between activities")
        }
        return weightedSample(archetypes.map { it to it.weight }) ?: archetypes.first()
    }

    /** How concentrated a choice or score distribution was. Not a correctness estimate. */
    private fun bucket(confidence: Double): String = when {
        confidence >= 0.9 -> "high"
        confidence >= 0.6 -> "medium"
        confidence > 0.0 -> "low"
        else -> "none"
    }

    /**
     * How a yes/no answer leaned. Distinct from [bucket]: a yes/no probability near a half means
     * yes and no are equally likely, not that the answer was moderate, and such answers carry no
     * confidence of their own.
     */
    private fun likelihood(probability: Double): String = when {
        probability >= 0.8 -> "likely"
        probability >= 0.6 -> "leaning_yes"
        probability > 0.4 -> "even"
        probability > 0.2 -> "leaning_no"
        else -> "unlikely"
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
