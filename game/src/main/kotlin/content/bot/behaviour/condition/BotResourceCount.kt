package content.bot.behaviour.condition

import content.bot.bot
import content.bot.isBot
import content.bot.trade.BotHoldings
import content.bot.trade.BotResources
import world.gregs.voidps.engine.entity.character.player.Player

/**
 * How much of what it sells a bot has, carried or banked, noted or not.
 *
 * The trigger for a trip to the exchange: a bot with a bank full of ore has something to sell,
 * and one that has just sold it does not, so the same condition that starts the trip ends the
 * appetite for another. Counts only what this sort of bot takes to the exchange, so a bank full
 * of things it would never list does not send it there.
 */
data class BotResourceCount(val min: Int? = null, val max: Int? = null) : Condition(110) {
    override fun keys() = setOf("resources")
    override fun events() = setOf("inv:inventory", "inv:bank")
    override fun check(player: Player): Boolean {
        if (!player.isBot) {
            return false
        }
        var count = 0
        for (id in BotResources.sellable(player.bot)) {
            count += BotHoldings.count(player, id)
        }
        return inRange(count, min, max)
    }
}
