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
    val chatMaxCandidates: Int = Settings["bots.ai.chat.maxCandidates", 120],
    val chatMaxLength: Int = Settings["bots.ai.chat.maxLength", 120],
    // A flood guard only; zero disables it. Bots being busy is what paces replies.
    val chatSpeakerCooldownTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.chat.speakerCooldownSeconds", 1]),
    val chatDelayBaseMs: Long = Settings["bots.ai.chat.delayBaseMs", 900].toLong(),
    val chatDelayPerCharMs: Long = Settings["bots.ai.chat.delayPerCharMs", 45].toLong(),
    val chatDelayMaxMs: Long = Settings["bots.ai.chat.delayMaxMs", 4000].toLong(),
    val chatRespond: Double = Settings["bots.ai.chat.respond", 30] / 100.0,
    /** Act on agreeing to come along, rather than only saying so. */
    val chatFollow: Boolean = Settings["bots.ai.chat.follow", true],
    val chatFollowTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.chat.followSeconds", 60]),
    val chatComeAlong: Double = Settings["bots.ai.chat.comeAlong", 60] / 100.0,
    /** Look beyond the curated pool, by choosing a menu category and then a phrase within it. */
    val chatCascade: Boolean = Settings["bots.ai.chat.cascade", true],
    val chatCategories: String = Settings["bots.ai.chat.categories", "./data/bot/ai/chat_categories.toml"],
    /** all, relevant (the current activity's skill) or combat. */
    val chatLevels: String = Settings["bots.ai.chat.levels", "all"],
)
