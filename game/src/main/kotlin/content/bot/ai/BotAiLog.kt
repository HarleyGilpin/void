package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import it.unimi.dsi.fastutil.objects.ObjectArrayList
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.data.Settings
import java.io.File
import java.time.LocalDateTime

/**
 * Records what the activity-selection model decided, and what it passed over.
 *
 * One json line per decision, so a session can be replayed and scored offline. Buffered and written
 * from the game thread like [world.gregs.voidps.engine.event.AuditLog]; the buffer is bounded so a
 * misconfigured log can't grow without limit.
 *
 * Kept separate from the audit log because the useful part of a decision is the distribution it was
 * sampled from, which doesn't fit a tab separated row.
 */
object BotAiLog {
    private const val BUFFER = 4096
    private const val ALTERNATIVES = 5

    private val logger = InlineLogger("BotAiLog")
    private val lines = ObjectArrayList<String>(BUFFER)
    private val recent = ArrayDeque<Decision>()

    var enabled: Boolean = false
    var echo: Boolean = false

    /** The last decisions, newest last, for the in-game command. */
    fun recent(): List<Decision> = recent.toList()

    /**
     * @param alternatives the options actually available when the choice was made, ranked and
     * renormalised. Not the model's full distribution: activities at capacity or otherwise blocked
     * are filtered out before sampling, so ranking against the raw plan reports a winner that was
     * never on the table.
     * @param modelTop the option the model preferred, whether or not it was still available.
     */
    class Decision(
        val tick: Int,
        val bot: String,
        val archetype: String,
        val previous: String,
        val chosen: String,
        val confidence: Double,
        val stickTicks: Int,
        val alternatives: List<Pair<String, Double>>,
        val modelTop: String = "",
        val modelTopProbability: Double = 0.0,
        val modelTopAvailable: Boolean = true,
    ) {
        override fun toString(): String {
            val from = if (previous.isEmpty()) "idle" else previous
            val chance = alternatives.firstOrNull { it.first == chosen }?.second ?: 0.0
            val top = alternatives.firstOrNull()
            // Choices are sampled rather than taken at the maximum, so the chosen option often
            // isn't the top one. Say so, and name what the model actually preferred.
            val preferred = if (top != null && top.first != chosen) " (sampled; top ${top.first} ${percent(top.second)})" else ""
            // The single most useful thing to see: the model's favourite wasn't selectable, so the
            // choice came from whatever was left.
            val unavailable = if (!modelTopAvailable && modelTop.isNotEmpty()) " [wanted $modelTop ${percent(modelTopProbability)}, unavailable]" else ""
            val others = alternatives.asSequence()
                .filter { it.first != chosen && it.first != top?.first }
                .take(2)
                .joinToString(", ") { "${it.first} ${percent(it.second)}" }
            return buildString {
                append("$bot ($archetype) $from -> $chosen ${percent(chance)}")
                append(preferred)
                append(unavailable)
                if (others.isNotEmpty()) {
                    append(" over ").append(others)
                }
                // Concentration of the distribution, not the likelihood of the chosen option.
                append(" conf ").append(percent(confidence))
            }
        }
    }

    /**
     * @param available what could actually be chosen, id to renormalised probability, ranked
     * highest first. Filtering happens after the model answers, so this is usually a subset of the
     * plan and is the only set the sampler ever saw.
     */
    fun decision(
        bot: String,
        archetype: String,
        previous: String,
        chosen: String,
        plan: BotPlan,
        available: List<Pair<String, Double>>,
        candidates: Int,
    ) {
        if (!enabled) {
            return
        }
        val wanted = plan.weights.entries.maxByOrNull { it.value }
        val modelTop = wanted?.key ?: ""
        val modelTopAvailable = available.any { it.first == modelTop }
        // How much of the model's opinion survived filtering. A low number means the request was
        // largely wasted: it spent its mass on activities that were full or blocked by the time
        // the plan was used.
        val survived = available.sumOf { plan.weights[it.first] ?: 0.0 }
        val decision = Decision(
            tick = GameLoop.tick,
            bot = bot,
            archetype = archetype,
            previous = previous,
            chosen = chosen,
            confidence = plan.confidence,
            stickTicks = plan.stickTicks,
            alternatives = available,
            modelTop = modelTop,
            modelTopProbability = wanted?.value ?: 0.0,
            modelTopAvailable = modelTopAvailable,
        )
        remember(decision)
        if (echo) {
            logger.info { decision.toString() }
        }
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to "decision",
                "bot" to bot,
                "archetype" to archetype,
                "previous" to previous,
                "chosen" to chosen,
                // Within the available set, which is what the sampler drew from.
                "chosen_probability" to (available.firstOrNull { it.first == chosen }?.second ?: 0.0),
                "chosen_model_probability" to (plan.weights[chosen] ?: 0.0),
                "top_choice" to (available.firstOrNull()?.first ?: ""),
                // Sampling instead of taking the maximum is the point, so whether the two agree is
                // worth counting. Measured against the available set, never the raw plan.
                "sampled_top" to (available.firstOrNull()?.first == chosen),
                "model_top" to modelTop,
                "model_top_probability" to (wanted?.value ?: 0.0),
                "model_top_available" to modelTopAvailable,
                "available_mass" to survived,
                "available_count" to available.size,
                "plan_age_ticks" to (GameLoop.tick - plan.tick),
                "confidence" to plan.confidence,
                "stick_ticks" to plan.stickTicks,
                "bank_first" to plan.bankFirst,
                "leaving_area" to plan.leavingArea,
                "candidates" to candidates,
                "considered" to available.take(ALTERNATIVES).map { linkedMapOf("id" to it.first, "p" to it.second) },
                "latency_ms" to plan.latencyMs,
                "input_tokens" to plan.inputTokens,
            ),
        )
    }

    /**
     * A bot heard something and either replied or deliberately didn't.
     *
     * [silent] is the gate that stopped it, or null when it spoke. Silence is the expected outcome
     * for most overheard chat, so it is recorded rather than dropped.
     */
    fun chat(
        bot: String,
        heard: String,
        chosen: String,
        probability: Double,
        respond: Double,
        candidates: Int,
        silent: String?,
        delayMs: Int,
        response: JevResponse,
    ) {
        if (!enabled) {
            return
        }
        if (echo) {
            val outcome = if (silent == null) "says '$chosen' ${(probability * 100).toInt()}% after ${delayMs}ms" else "stays quiet ($silent)"
            logger.info { "$bot heard \"$heard\" -> $outcome" }
        }
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to "chat",
                "bot" to bot,
                "heard" to heard,
                "chosen" to chosen,
                "chosen_probability" to probability,
                "respond" to respond,
                "candidates" to candidates,
                "spoke" to (silent == null),
                "delay_ms" to delayMs,
                "silent_because" to (silent ?: ""),
                "latency_ms" to response.latencyMs,
                "input_tokens" to response.answers.inputTokens,
            ),
        )
    }

    /**
     * A message that never reached the model, and why.
     *
     * Dropping these silently made a throttle that was too aggressive look like the bots simply
     * ignoring people, which is indistinguishable from a broken feature.
     */
    /** An intermediate step of a cascaded reply, so the escalation rate is visible. */
    fun chatStage(bot: String, heard: String, stage: String, chosen: String, candidates: Int, response: JevResponse) {
        if (!enabled) {
            return
        }
        if (echo) {
            logger.info { "$bot looked further for \"$heard\" -> $stage '$chosen' ($candidates replies)" }
        }
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to "chat_stage",
                "bot" to bot,
                "heard" to heard,
                "stage" to stage,
                "chosen" to chosen,
                "candidates" to candidates,
                "latency_ms" to response.latencyMs,
                "input_tokens" to response.answers.inputTokens,
            ),
        )
    }

    /** A bot started or stopped walking after somebody because of something they said. */
    fun chatFollow(bot: String, heard: String, target: Int, stopped: Boolean) {
        if (!enabled) {
            return
        }
        if (echo) {
            val what = if (stopped) "stopped following" else "is following"
            logger.info { "$bot $what player $target after \"$heard\"" }
        }
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to if (stopped) "chat_unfollow" else "chat_follow",
                "bot" to bot,
                "heard" to heard,
                "target" to target,
            ),
        )
    }

    fun chatSkipped(speaker: String, heard: String, reason: String) {
        if (!enabled) {
            return
        }
        if (echo) {
            logger.info { "ignored \"$heard\" from $speaker ($reason)" }
        }
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to "chat_skipped",
                "speaker" to speaker,
                "heard" to heard,
                "reason" to reason,
            ),
        )
    }

    fun fallback(bot: String, reason: String, candidates: Int) {
        if (!enabled) {
            return
        }
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to "fallback",
                "bot" to bot,
                "reason" to reason,
                "candidates" to candidates,
            ),
        )
    }

    private fun percent(value: Double): String = "${(value * 100).toInt()}%"

    private fun remember(decision: Decision) {
        if (recent.size >= ALTERNATIVES * 4) {
            recent.removeFirst()
        }
        recent.addLast(decision)
    }

    private fun write(fields: Map<String, Any>) {
        if (lines.size >= BUFFER) {
            return
        }
        lines.add(Json.write(fields))
    }

    /**
     * Append and clear. Called periodically from the game thread.
     *
     * The directory is resolved after the empty check rather than as a default argument, so a
     * caller with nothing buffered never touches settings.
     */
    fun save(directory: File? = null, now: LocalDateTime = LocalDateTime.now()) {
        if (lines.isEmpty) {
            return
        }
        try {
            val hour = now.withMinute(0).withSecond(0).withNano(0)
            val target = directory ?: File(Settings["storage.players.logs"])
            target.mkdirs()
            target.resolve("bot-ai-${world.gregs.voidps.engine.event.AuditLog.ISO_LOCAL_FORMAT.format(hour)}.jsonl")
                .appendText(buildString { for (line in lines) appendLine(line) })
        } catch (exception: Exception) {
            logger.warn(exception) { "Unable to write bot ai decision log." }
        }
        lines.clear()
    }
}
