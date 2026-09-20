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
    /** Act on being told to go and do something else, rather than only saying yes to it. */
    val chatOrders: Boolean = Settings["bots.ai.chat.orders", true],
    /** Orders measure 0.56 and up, questions and remarks about a skill 0.15 and under. */
    val chatOrder: Double = Settings["bots.ai.chat.order", 50] / 100.0,
    /** How sure the message has to be aimed at the room before every bot in it obeys. */
    val chatEveryone: Double = Settings["bots.ai.chat.everyone", 60] / 100.0,
    val chatOrderMaxBots: Int = Settings["bots.ai.chat.orderMaxBots", 8],
    /** Ceiling on the scored duration; nobody means "forever" by "go and mine". */
    val chatOrderMaxTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.chat.orderMaxSeconds", 600]),
    val chatOrderCacheTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.chat.orderCacheSeconds", 600]),
    /**
     * The most bots that may answer one message, counting the first.
     *
     * Only reached when the message was aimed at the room; one restores a single answer.
     */
    val chatCrowd: Int = Settings["bots.ai.chat.crowd", 3],
    /** Weigh in against whatever the player they came along with is fighting. */
    val chatAssist: Boolean = Settings["bots.ai.chat.assist", true],
    /** How much of one following may be spent fighting alongside them. */
    val chatAssistTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.chat.assistSeconds", 300]),
    /** The share of its life points below which a bot stops helping and looks after itself. */
    val chatAssistRetreat: Double = Settings["bots.ai.chat.assistRetreat", 50] / 100.0,
    /** How long a bot that came along keeps taking that player's instructions. */
    val chatLeaderTicks: Int = TimeUnit.SECONDS.toTicks(Settings["bots.ai.chat.leaderSeconds", 600]),
)
