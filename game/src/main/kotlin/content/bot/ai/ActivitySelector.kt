package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import content.bot.Bot
import content.bot.BotManager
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

    /**
     * The activity table has finished loading, with every id in it.
     *
     * Where a selector reads a table of its own, this is the point at which the two can be held up
     * against each other: a skill nothing mentions, or an activity nothing describes, is a typo
     * that would otherwise only show as a bot quietly preferring the wrong things.
     */
    fun loaded(activities: Set<String>) {}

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
 * Builds the selector, and owns the one client everything that talks to the model shares.
 *
 * Bots pick what to do next from a table of preferences. A model used to do it, and was measured
 * over nineteen hours of its own decision log: it guided two percent of assignments, its favourite
 * was gone by the time the plan was used two thirds of the time, the median decision was between
 * three activities, and the one effect it reliably produced - a fighter fighting and a skiller
 * gathering - is a table this size. It cost a request per bot per minute to do that, on a budget
 * shared with the chat replies, which is the part that still earns it.
 *
 * Without the table there is nothing to prefer by, so [RandomActivitySelector] stands.
 */
object ActivitySelectors {
    private val logger = InlineLogger("ActivitySelectors")

    /**
     * One client for every feature that asks the model anything.
     *
     * A client owns the rate limiter and the circuit breaker, so one per feature meant the account
     * wide budget was enforced twice over at half the traffic each, and a rate limit hit by one
     * left the other sending regardless.
     */
    private var client: JevClient? = null

    private fun client(key: String, settings: JevSettings): JevClient = client ?: HttpJevClient(
        key = key,
        endpoint = settings.endpoint,
        timeoutMs = settings.timeoutMs,
        maxConcurrent = settings.maxConcurrent,
        limiter = JevLimiter(settings.maxRequestsPerSecond),
    ).also { client = it }

    fun close() {
        client?.close()
        client = null
    }

    // Bots matter more than their taste in activities does: a bad config file degrades selection
    // rather than taking the whole manager down with it.
    fun create(): ActivitySelector = try {
        val descriptions = ActivityDescriptions().load(
            Settings["bots.ai.descriptions", "./data/bot/ai/activity_descriptions.toml"],
            Settings["bots.ai.archetypes", "./data/bot/ai/archetypes.toml"],
        )
        val weights = ActivityWeights().load(Settings["bots.ai.weights", "./data/bot/ai/activity_weights.toml"])
        if (weights.isEmpty) {
            RandomActivitySelector()
        } else {
            BotAiLog.enabled = Settings["bots.ai.log", true]
            BotAiLog.echo = Settings["bots.ai.logEcho", false]
            logger.info { "bots: weighted activity selection, decision log ${BotAiLog.enabled}." }
            WeightedActivitySelector(descriptions, weights)
        }
    } catch (exception: Exception) {
        logger.error(exception) { "Unable to load the bot activity weights; picking without preference." }
        RandomActivitySelector()
    }

    /**
     * Builds the chat replier.
     *
     * Always constructed so the scripts that depend on it can be built; it stays inert unless
     * `bots.ai.chat.enabled` is set and a key is present, and a missing reply pool disables the
     * typed-message path on its own.
     */
    fun chatReplies(phrases: QuickChatPhraseDefinitions, manager: BotManager): BotChatReplies {
        val settings = JevSettings()
        val descriptions = ActivityDescriptions().load(
            Settings["bots.ai.descriptions", "./data/bot/ai/activity_descriptions.toml"],
            Settings["bots.ai.archetypes", "./data/bot/ai/archetypes.toml"],
        )
        val pool = ChatReplyPool(phrases)
        val orders = GameBotOrders(manager, descriptions, settings)
        val key = if (settings.chatEnabled) JevKey.find(Settings["bots.ai.keyFile", "~/.config/typesafe/env"]) else null
        if (key.isNullOrBlank()) {
            if (settings.chatEnabled) {
                logger.warn { "bots.ai.chat.enabled is set but no api key was found; bots will not reply to chat." }
            }
            return BotChatReplies(DisabledJevClient, pool, ChatCategories(), descriptions, JevSettings(chatEnabled = false), orders)
        }
        pool.load(Settings["bots.ai.chat.replies", "./data/bot/ai/chat_replies.toml"])
        val categories = if (settings.chatCascade) ChatCategories().load(settings.chatCategories) else ChatCategories()
        val aliases = ItemAliases().load(settings.chatItemAliases)
        logger.info { "bots.ai.chat: enabled, ${pool.ids.size} reply phrases, ${categories.labels.size} categories, ${orders.activities.size} orderable activities." }
        return BotChatReplies(client(key, settings), pool, categories, descriptions, settings, orders, aliases = aliases).phrases { id -> phrases.getOrNull(id) }
    }
}

/** Used when chat replies are switched off, so the scripts still have something to depend on. */
private object DisabledJevClient : JevClient {
    override fun request(request: JevRequest, onResult: (JevResponse) -> Unit, onFailure: () -> Unit) = Unit
}
