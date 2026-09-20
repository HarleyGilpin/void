package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.data.Settings
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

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

    /** Roughly every thirty seconds, matching the audit log's own cadence. */
    private const val FLUSH_TICKS = 50
    private const val ALTERNATIVES = 5

    private val logger = InlineLogger("BotAiLog")

    /**
     * Written from io threads as well as the game thread.
     *
     * Chat and order decisions arrive on whichever thread the request came back on, up to eight at
     * once, while the flush below runs on the game thread. Both were plain collections, so lines
     * were being lost and a flush landing on a concurrent append could throw and then discard the
     * whole buffer - the log this feature is diagnosed with, losing exactly the load it is there
     * to explain.
     */
    private val lines = ConcurrentLinkedQueue<String>()
    private val queued = AtomicInteger()
    private val recent = ConcurrentLinkedDeque<Decision>()

    var enabled: Boolean = false
    var echo: Boolean = false

    /** The last decisions, newest last, for the in-game command. */
    fun recent(): List<Decision> = recent.toList()

    /**
     * Write anything buffered, now and then.
     *
     * Called every tick from the bot manager and throttled here. It used to be the model
     * selector's job, which meant switching the default selector silently stopped the log being
     * written at all - and the buffer discards past [BUFFER] rather than growing.
     */
    fun tick() {
        if (!enabled || GameLoop.tick % FLUSH_TICKS != 0) {
            return
        }
        save()
    }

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
        said: String = chosen,
        voice: Int = 1,
        /** What the phrases read as, so the echo line can be judged without a cache in hand. */
        text: String = "",
        chosenText: String = "",
    ) {
        if (!enabled) {
            return
        }
        if (echo) {
            val instead = if (said == chosen) "" else " (instead of '${chosenText.ifEmpty { chosen }}')"
            val which = if (voice == 1) "" else " (voice $voice)"
            val outcome = if (silent == null) "says '${text.ifEmpty { said }}'$instead ${(probability * 100).toInt()}% after ${delayMs}ms" else "stays quiet ($silent)"
            logger.info { "$bot heard \"$heard\"$which -> $outcome" }
        }
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to "chat",
                "bot" to bot,
                "heard" to heard,
                "chosen" to chosen,
                // What was actually said, which differs when agreeing to come along replaces it.
                "said" to said,
                "text" to text,
                // Which answer to this message this was, so a crowd answering is legible.
                "voice" to voice,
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

    /**
     * A bot chose what to do next from the weight table.
     *
     * Deliberately the same shape as [decision] minus the model's own fields, so a run of one
     * selector can be compared with a run of the other by the same reading of the log.
     */
    fun selection(
        bot: String,
        archetype: String,
        previous: String,
        chosen: String,
        considered: List<Pair<String, Double>>,
        stickTicks: Int,
        candidates: Int,
    ) {
        if (!enabled) {
            return
        }
        if (echo) {
            val share = considered.firstOrNull { it.first == chosen }?.second ?: 0.0
            logger.info { "$bot ($archetype) $previous -> $chosen ${(share * 100).toInt()}% of $candidates, for $stickTicks ticks" }
        }
        remember(
            Decision(
                tick = GameLoop.tick,
                bot = bot,
                archetype = archetype,
                previous = previous,
                chosen = chosen,
                // A weighted pick has no model confidence; the share it was drawn with is the
                // honest equivalent, and the renderer already reports it as the chosen chance.
                confidence = 0.0,
                stickTicks = stickTicks,
                alternatives = considered,
            ),
        )
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to "selection",
                "bot" to bot,
                "archetype" to archetype,
                "previous" to previous,
                "chosen" to chosen,
                "chosen_probability" to (considered.firstOrNull { it.first == chosen }?.second ?: 0.0),
                "considered" to considered.take(ALTERNATIVES).map { linkedMapOf("id" to it.first, "p" to it.second) },
                "stick_ticks" to stickTicks,
                "candidates" to candidates,
            ),
        )
    }

    /**
     * A player told bots to go and do something, and what that was taken to mean.
     *
     * The whole ranking is kept, not only the winner: which bots could act on it is decided
     * separately per bot, so a reading that looks wrong here is often a reading no bot could use.
     */
    fun order(bot: String, heard: String, order: Double, ranked: List<String>, ticks: Int, targets: Int, cached: Boolean, response: JevResponse?) {
        if (!enabled) {
            return
        }
        if (echo) {
            val how = if (cached) " (remembered)" else ""
            logger.info { "$bot read \"$heard\" as ${ranked.firstOrNull() ?: "nothing it can do"} for $ticks ticks, $targets bots$how" }
        }
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to "order",
                "bot" to bot,
                "heard" to heard,
                "order" to order,
                "ranked" to ranked.take(ALTERNATIVES),
                "ticks" to ticks,
                "targets" to targets,
                "cached" to cached,
                "latency_ms" to (response?.latencyMs ?: 0L),
                "input_tokens" to (response?.answers?.inputTokens ?: 0),
            ),
        )
    }

    /**
     * What one bot did about an order.
     *
     * Separate from [order] because it is only known a tick later, on the game thread, and because
     * a refusal and nobody being asked look identical otherwise.
     */
    fun orderApplied(bot: String, heard: String, activity: String, refused: String?) {
        if (!enabled) {
            return
        }
        if (echo) {
            logger.info { if (refused == null) "$bot is now doing $activity" else "$bot could not: $refused" }
        }
        write(
            linkedMapOf(
                "tick" to GameLoop.tick,
                "time" to System.currentTimeMillis(),
                "event" to "order_applied",
                "bot" to bot,
                "heard" to heard,
                "activity" to activity,
                "refused" to (refused ?: ""),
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
        recent.addLast(decision)
        // Trimmed after adding, in a loop: two threads can both add before either trims, and
        // `removeFirst` on an empty deque throws where `poll` does not.
        while (recent.size > ALTERNATIVES * 4) {
            recent.pollFirst() ?: break
        }
    }

    private fun write(fields: Map<String, Any>) {
        // Counted rather than asking the queue its size, which is a walk of the whole thing.
        if (queued.get() >= BUFFER) {
            return
        }
        queued.incrementAndGet()
        lines.add(Json.write(fields))
    }

    /**
     * Append and clear. Called periodically from the game thread.
     *
     * The directory is resolved after the empty check rather than as a default argument, so a
     * caller with nothing buffered never touches settings.
     */
    fun save(directory: File? = null, now: LocalDateTime = LocalDateTime.now()) {
        if (lines.isEmpty()) {
            return
        }
        // Drained rather than iterated and cleared: anything written while this runs belongs to
        // the next flush instead of being thrown away with the batch that was being written.
        val batch = buildString {
            while (true) {
                val line = lines.poll() ?: break
                queued.decrementAndGet()
                appendLine(line)
            }
        }
        try {
            val hour = now.withMinute(0).withSecond(0).withNano(0)
            val target = directory ?: File(Settings["storage.players.logs"])
            target.mkdirs()
            target.resolve("bot-ai-${world.gregs.voidps.engine.event.AuditLog.ISO_LOCAL_FORMAT.format(hour)}.jsonl")
                .appendText(batch)
        } catch (exception: Exception) {
            logger.warn(exception) { "Unable to write bot ai decision log." }
        }
    }
}
