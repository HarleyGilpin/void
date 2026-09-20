package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.bot.trade.BotHoldings
import content.bot.trade.BotPrices
import content.bot.trade.BotResources
import content.social.trade.exchange.GrandExchange
import world.gregs.voidps.engine.client.ui.menu
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.World
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.event.AuditLog
import world.gregs.voidps.engine.get
import world.gregs.voidps.engine.inv.inventory

/**
 * At the open exchange, list everything gathered that the bot is carrying, at a mark-up.
 *
 * Real offers, in the bot's own slots, placed through the same path as the confirm button: what a
 * bot lists a player can buy. Above guide price on purpose, so a bot is never the cheapest seller
 * and only fills when nobody else is selling - the bots are the supply of last resort, not
 * competition for the people gathering the same thing.
 *
 * Slots are the constraint. A player has six and bot offers rarely sell out. So, one step a tick:
 * - anything waiting in a collection box is taken back first, which also frees a cancelled slot;
 * - an offer already up for the same item is cancelled, to be relisted with the new stack added;
 * - the next resource is listed in a free slot;
 * - with every slot taken, an offer the exchange has stopped honouring (older than
 *   grandExchange.offers.activeDays) is cancelled, which a player would have to do by hand too;
 * - with every slot taken by live offers of other things, the trip is over, and what is still
 *   carried goes back to the bank with the next activity's setup for the trip after.
 * Cancelling the oldest live offer to make room was tried first and churned: the cancelled stack
 * comes back into the inventory, is the next thing to list, and evicts the next oldest, for ever.
 * In ordinary play a bot banks the two or three things its own activities yield, so six slots is
 * room enough; only a bank seeded with everything runs out.
 * Coins that come back are kept and never counted; a bot's takings are not the point.
 *
 * Stateless: what is listed is no longer carried, and what is cancelled shows up in a box.
 *
 * @param slots how many offers the bot may hold at once; the world's rule when not given.
 */
data class BotSellResources(val slots: Int = -1) : BotAction {

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState? {
        val player = bot.player
        if (player.menu != EXCHANGE) {
            return BehaviourState.Failed(Reason.Invalid("The exchange is not open."))
        }
        val exchange: GrandExchange = get()
        val limit = if (slots > 0) {
            slots
        } else if (World.members) {
            MEMBERS_SLOTS
        } else {
            FREE_SLOTS
        }
        // Collection boxes first: a cancelled offer's items, and the free slot they leave behind.
        for (slot in 0 until limit) {
            val box = player.inventories.inventory("collection_box_$slot")
            val index = box.items.indexOfFirst { !it.isEmpty() }
            if (index == -1) {
                continue
            }
            if (exchange.collect(player, slot, index, noted = true) < 1) {
                return BehaviourState.Failed(Reason.Invalid("No room to collect from the exchange."))
            }
            return BehaviourState.Wait(1, BehaviourState.Running)
        }
        val prices = BotPrices(exchange.history)
        val next = next(bot, prices) ?: return BehaviourState.Success
        val price = prices.listing(next.id) ?: return BehaviourState.Success
        val same = (0 until limit).firstOrNull { player.offers[it].let { !it.isEmpty() && it.item == next.id } }
        if (same != null) {
            return cancel(exchange, player, same)
        }
        val free = (0 until limit).firstOrNull { player.offers[it].isEmpty() }
        if (free == null) {
            val stale = (0 until limit).firstOrNull { player.offers[it].let { offer -> offer.state.open && !exchange.offers.active(offer) } }
                ?: return BehaviourState.Success
            return cancel(exchange, player, stale)
        }
        val amount = BotHoldings.carried(player, next.id)
        if (!exchange.offerSell(player, free, Item(next.id, amount), price)) {
            return BehaviourState.Failed(Reason.Invalid("Could not take ${next.id} x$amount out of the inventory."))
        }
        AuditLog.event(player, "bot_sell", next.id, amount, price)
        return BehaviourState.Wait(1, BehaviourState.Running)
    }

    /** The next carried thing this sort of bot sells, with a price, unnoted; null when none. */
    private fun next(bot: Bot, prices: BotPrices): Item? {
        val sellable = BotResources.sellable(bot)
        for (item in bot.player.inventory.items) {
            if (item.isEmpty()) {
                continue
            }
            val definition = ItemDefinitions.getOrNull(item.id) ?: continue
            // A note stands for its item on the exchange, so it is listed as that item.
            val id = if (definition.notedTemplateId != -1) ItemDefinitions.get(definition.noteId).stringId else item.id
            if (id !in sellable || !ItemDefinitions.get(id).exchangeable || prices.listing(id) == null) {
                continue
            }
            return Item(id, item.amount)
        }
        return null
    }

    private fun cancel(exchange: GrandExchange, player: Player, slot: Int): BehaviourState {
        val offer = player.offers[slot]
        // Already on its way out; the box fills next tick and the collect step above takes over.
        if (!offer.state.cancelled) {
            exchange.cancel(player, slot)
        }
        return BehaviourState.Wait(CANCEL_TICKS, BehaviourState.Running)
    }

    private companion object {
        const val EXCHANGE = "grand_exchange"
        const val MEMBERS_SLOTS = 6
        const val FREE_SLOTS = 2

        /** The exchange acts on a cancellation the tick after it is asked. */
        const val CANCEL_TICKS = 2
    }
}
