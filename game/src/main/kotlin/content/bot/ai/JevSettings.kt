package content.bot.ai

import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.timer.toTicks
import java.util.concurrent.TimeUnit

/** Tunables for [JevActivitySelector], all overridable from game.properties. */
class JevSettings(
    val endpoint: String = Settings["bots.ai.endpoint", "https://api.typesafe.ai/v1/systemone"],
    val model: String = Settings["bots.ai.model", "jev-latest"],
    val timeoutMs: Long = Settings["bots.ai.timeoutMs", 1500].toLong(),
    val planTtlTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.planTtlSeconds", 300]),
    val minIntervalTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.minIntervalSeconds", 45]),
    val maxRequestsPerSecond: Int = Settings["bots.ai.maxRequestsPerSecond", 10],
    val maxConcurrent: Int = Settings["bots.ai.maxConcurrent", 8],
    val maxCandidates: Int = Settings["bots.ai.maxCandidates", 40],
    val useAreaSignal: Boolean = Settings["bots.ai.useAreaSignal", true],
    val areaWeight: Double = 0.6,
    // Bots replying to nearby chat.
    val chatEnabled: Boolean = Settings["bots.ai.chat.enabled", false],
    val chatMaxCandidates: Int = Settings["bots.ai.chat.maxCandidates", 45],
    val chatMaxLength: Int = Settings["bots.ai.chat.maxLength", 120],
    val chatSpeakerCooldownTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.chat.speakerCooldownSeconds", 10]),
    val chatBotCooldownTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.chat.botCooldownSeconds", 20]),
    val chatAddressed: Double = Settings["bots.ai.chat.addressed", 60] / 100.0,
    val chatAnswerable: Double = Settings["bots.ai.chat.answerable", 50] / 100.0,
    val chatMinProbability: Double = Settings["bots.ai.chat.minProbability", 35] / 100.0,
)
