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

    class Decision(
        val tick: Int,
        val bot: String,
        val archetype: String,
        val previous: String,
        val chosen: String,
        val confidence: Double,
        val stickTicks: Int,
        val alternatives: List<Pair<String, Double>>,
    ) {
        override fun toString(): String {
            val from = if (previous.isEmpty()) "idle" else previous
            val chance = alternatives.firstOrNull { it.first == chosen }?.second ?: 0.0
            val top = alternatives.firstOrNull()
            // Choices are sampled rather than taken at the maximum, so the chosen option often
            // isn't the top one. Say so, and name what the model actually preferred.
            val preferred = if (top != null && top.first != chosen) " (sampled; top ${top.first} ${percent(top.second)})" else ""
            val others = alternatives.asSequence()
                .filter { it.first != chosen && it.first != top?.first }
                .take(2)
                .joinToString(", ") { "${it.first} ${percent(it.second)}" }
            return buildString {
                append("$bot ($archetype) $from -> $chosen ${percent(chance)}")
                append(preferred)
                if (others.isNotEmpty()) {
                    append(" over ").append(others)
                }
                // Concentration of the distribution, not the likelihood of the chosen option.
                append(" conf ").append(percent(confidence))
            }
        }
    }

    fun decision(
        bot: String,
        archetype: String,
        previous: String,
        chosen: String,
        plan: BotPlan,
        candidates: Int,
    ) {
        if (!enabled) {
            return
        }
        val ranked = plan.weights.entries.sortedByDescending { it.value }.map { it.key to it.value }
        val decision = Decision(GameLoop.tick, bot, archetype, previous, chosen, plan.confidence, plan.stickTicks, ranked)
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
                "chosen_probability" to (plan.weights[chosen] ?: 0.0),
                "top_choice" to (ranked.firstOrNull()?.first ?: ""),
                // Sampling from the distribution instead of taking its maximum is the whole point,
                // so whether the two agree is worth being able to count.
                "sampled_top" to (ranked.firstOrNull()?.first == chosen),
                "confidence" to plan.confidence,
                "stick_ticks" to plan.stickTicks,
                "bank_first" to plan.bankFirst,
                "leaving_area" to plan.leavingArea,
                "candidates" to candidates,
                "considered" to ranked.take(ALTERNATIVES).map { linkedMapOf("id" to it.first, "p" to it.second) },
                "latency_ms" to plan.latencyMs,
                "input_tokens" to plan.inputTokens,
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
