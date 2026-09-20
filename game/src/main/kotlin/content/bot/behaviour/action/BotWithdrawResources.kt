package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.bot.trade.BotResources
import content.entity.player.bank.bank
import content.entity.player.bank.noted
import world.gregs.voidps.engine.client.ui.menu
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.inv.inventory

/**
 * At an open bank, take out everything the bot gathers, as notes.
 *
 * One click a tick, through the same interface options a player uses: note mode on if it is off,
 * then Withdraw-All on each resource in turn, until there is nothing gathered left in the bank.
 * Noted so that six kinds of ore are six slots and not six trips, and because that is how both
 * the exchange and a buyer take them.
 *
 * Stateless: what has been withdrawn already is simply no longer in the bank.
 *
 * Done when the inventory is full as well as when the bank is empty of gathered things: a bot
 * with more kinds banked than it has slots takes a stack of each until it is full and goes with
 * that, rather than clicking Withdraw-All into a full inventory every tick for the rest of the
 * session - which is what a seeded bank of forty kinds produced. Anything that cannot be noted
 * and does not stack is left in the bank, since one such stack is up to twenty-eight slots.
 *
 * @param item one item to take out rather than everything gathered - what a buyer asked for.
 */
data class BotWithdrawResources(val item: String? = null) : BotAction {

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState? {
        val player = bot.player
        if (player.menu != BANK) {
            return BehaviourState.Failed(Reason.Invalid("The bank is not open."))
        }
        val next = if (player.inventory.isFull()) null else player.bank.items.firstOrNull { !it.isEmpty() && wanted(bot, it) && fitsAsOne(player, it) }
        if (next == null) {
            // Done - and the bank left as it was found. Note mode stays with the account, and a
            // bot that left it on came back from a sale to find the pickaxe resolver taking out a
            // noted pickaxe, depositing it, taking it out again, for the rest of the session.
            if (player[NOTES, false]) {
                return click(bot, world, frame, BotInterfaceOption(TOGGLE_NOTES, "bank:note_mode"))
            }
            return BehaviourState.Success
        }
        if (!player[NOTES, false]) {
            return click(bot, world, frame, BotInterfaceOption(TOGGLE_NOTES, "bank:note_mode"))
        }
        return click(bot, world, frame, BotInterfaceOption(WITHDRAW_ALL, "bank:inventory:${next.id}"))
    }

    /** The one thing asked for, or everything this sort of bot takes to the exchange. */
    private fun wanted(bot: Bot, item: Item): Boolean = if (this.item != null) item.id == this.item else item.id in BotResources.sellable(bot)

    /** Whether the whole stack comes out as one slot: a note, or something that stacks anyway. */
    private fun fitsAsOne(player: Player, item: Item): Boolean {
        val note = item.noted ?: return false
        return note.id != item.id || player.inventory.stackable(item.id)
    }

    private fun click(bot: Bot, world: BotWorld, frame: BehaviourFrame, option: BotInterfaceOption): BehaviourState? {
        val state = option.update(bot, world, frame)
        // The option's own success is "clicked"; ours is "nothing left to withdraw", next tick.
        return if (state is BehaviourState.Failed) state else BehaviourState.Wait(1, BehaviourState.Running)
    }

    private companion object {
        const val BANK = "bank"
        const val NOTES = "bank_notes"
        const val TOGGLE_NOTES = "Toggle item/note withdrawl"
        const val WITHDRAW_ALL = "Withdraw-All"
    }
}
