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
)
