package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import content.bot.Bot
import content.bot.behaviour.activity.BotActivity
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.data.definition.QuickChatPhraseDefinitions
import world.gregs.voidps.type.random

/**
 * Chooses which [BotActivity] a bot does next.
 *
 * Implementations are called from [content.bot.BotManager.assignRandom] on the game thread, so they
 * must not block, allocate unboundedly, or touch the network. Anything expensive belongs behind an
 * asynchronous cache that [tick] drains.
 */
interface ActivitySelector {
    /**
     * @param candidates activities the bot currently meets the requirements for, in [Bot.available] order.
     * @param previous the bot's last activity if it still meets its requirements, otherwise null.
     * @return the chosen activity, or null to fall through to the manager's fallback.
     */
    fun select(bot: Bot, candidates: List<BotActivity>, previous: BotActivity?): BotActivity?

    /** Called once per [content.bot.BotManager.run], before any bot ticks. Game thread. */
    fun tick() {}

    fun added(bot: Bot) {}

    fun removed(bot: Bot) {}
}

/**
 * Default selection: repeat the previous activity while it remains valid, otherwise pick uniformly.
 */
class RandomActivitySelector : ActivitySelector {
    override fun select(bot: Bot, candidates: List<BotActivity>, previous: BotActivity?): BotActivity? = previous ?: candidates.randomOrNull(random)
}

/**
 * Builds the configured selector.
 *
 * Off unless `bots.ai.enabled` is set and an api key is in the environment; anything missing logs
 * once and falls back to [RandomActivitySelector], so a checkout without the local data files or a
 * key still runs normally.
 */
object ActivitySelectors {
    private val logger = InlineLogger("ActivitySelectors")

    fun create(): ActivitySelector {
        if (!Settings["bots.ai.enabled", false]) {
            return RandomActivitySelector()
        }
        val key = JevKey.find(Settings["bots.ai.keyFile", "~/.config/typesafe/env"])
        if (key.isNullOrBlank()) {
            logger.warn {
                "bots.ai.enabled is set but no api key was found in TYPESAFE_API_KEY or bots.ai.keyFile; " +
                    "using random activity selection."
            }
            return RandomActivitySelector()
        }
        // Bots matter more than this does: a bad config file degrades selection rather than
        // taking the whole manager down with it.
        return try {
            val settings = JevSettings()
            val descriptions = ActivityDescriptions().load(
                Settings["bots.ai.descriptions", "./data/bot/ai/activity_descriptions.toml"],
                Settings["bots.ai.archetypes", "./data/bot/ai/archetypes.toml"],
            )
            val client = HttpJevClient(
                key = key,
                endpoint = settings.endpoint,
                timeoutMs = settings.timeoutMs,
                maxConcurrent = settings.maxConcurrent,
                limiter = JevLimiter(settings.maxRequestsPerSecond),
            )
            BotAiLog.enabled = Settings["bots.ai.log", true]
            BotAiLog.echo = Settings["bots.ai.logEcho", false]
            logger.info { "bots.ai: enabled, key present (redacted), endpoint ${settings.endpoint}, model ${settings.model}, decision log ${BotAiLog.enabled}." }
            JevActivitySelector(client, descriptions, settings)
        } catch (exception: Exception) {
            logger.error(exception) { "Unable to start model activity selection; using random activity selection." }
            RandomActivitySelector()
        }
    }

    /**
     * Builds the chat replier.
     *
     * Always constructed so the scripts that depend on it can be built; it stays inert unless
     * `bots.ai.chat.enabled` is set and a key is present, and a missing reply pool disables the
     * typed-message path on its own.
     */
    fun chatReplies(phrases: QuickChatPhraseDefinitions): BotChatReplies {
        val settings = JevSettings()
        val descriptions = ActivityDescriptions().load(
            Settings["bots.ai.descriptions", "./data/bot/ai/activity_descriptions.toml"],
            Settings["bots.ai.archetypes", "./data/bot/ai/archetypes.toml"],
        )
        val pool = ChatReplyPool(phrases)
        val key = if (settings.chatEnabled) JevKey.find(Settings["bots.ai.keyFile", "~/.config/typesafe/env"]) else null
        if (key.isNullOrBlank()) {
            if (settings.chatEnabled) {
                logger.warn { "bots.ai.chat.enabled is set but no api key was found; bots will not reply to chat." }
            }
            return BotChatReplies(DisabledJevClient, pool, ChatCategories(), descriptions, JevSettings(chatEnabled = false))
        }
        pool.load(Settings["bots.ai.chat.replies", "./data/bot/ai/chat_replies.toml"])
        val categories = if (settings.chatCascade) ChatCategories().load(settings.chatCategories) else ChatCategories()
        val client = HttpJevClient(
            key = key,
            endpoint = settings.endpoint,
            timeoutMs = settings.timeoutMs,
            maxConcurrent = settings.maxConcurrent,
            limiter = JevLimiter(settings.maxRequestsPerSecond),
        )
        logger.info { "bots.ai.chat: enabled, ${pool.ids.size} reply phrases, ${categories.labels.size} categories." }
        return BotChatReplies(client, pool, categories, descriptions, settings).phrases { id -> phrases.getOrNull(id) }
    }
}

/** Used when chat replies are switched off, so the scripts still have something to depend on. */
private object DisabledJevClient : JevClient {
    override fun request(request: JevRequest, onResult: (JevResponse) -> Unit) = Unit
}
