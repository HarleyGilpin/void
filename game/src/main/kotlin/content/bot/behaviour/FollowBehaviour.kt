package content.bot.behaviour

import content.bot.behaviour.action.BotAction
import content.bot.behaviour.condition.Condition

/**
 * A one-off behaviour pushed onto a bot's stack, outside the configured activities.
 *
 * Deliberately not a [content.bot.behaviour.activity.BotActivity]: activities own a capacity slot
 * that the manager releases when they end, and this was never given one.
 */
data class FollowBehaviour(
    override val id: String,
    override val timeout: Int,
    override val actions: List<BotAction>,
) : Behaviour {
    override val requires: List<Condition> = emptyList()
    override val setup: List<Condition> = emptyList()
    override val reactive: List<BotAction> = emptyList()
    override val produces: Set<String> = emptySet()
}
