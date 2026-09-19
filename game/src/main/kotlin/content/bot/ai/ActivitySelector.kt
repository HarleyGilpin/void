package content.bot.ai

import content.bot.Bot
import content.bot.behaviour.activity.BotActivity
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
