package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.bot.trade.BotResources
import content.entity.player.bank.bank
import world.gregs.voidps.engine.client.ui.menu

/**
 * At an open bank, take out everything the bot gathers, as notes.
 *
 * One click a tick, through the same interface options a player uses: note mode on if it is off,
 * then Withdraw-All on each resource in turn, until there is nothing gathered left in the bank.
 * Noted so that twenty kinds of ore are twenty slots and not twenty trips, and because that is
 * how both the exchange and a buyer take them.
 *
 * Stateless: what has been withdrawn already is simply no longer in the bank.
 */
object BotWithdrawResources : BotAction {

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState? {
        val player = bot.player
        if (player.menu != BANK) {
            return BehaviourState.Failed(Reason.Invalid("The bank is not open."))
        }
        if (!player[NOTES, false]) {
            return click(bot, world, frame, BotInterfaceOption(TOGGLE_NOTES, "bank:note_mode"))
        }
        val next = player.bank.items.firstOrNull { !it.isEmpty() && it.id in BotResources } ?: return BehaviourState.Success
        return click(bot, world, frame, BotInterfaceOption(WITHDRAW_ALL, "bank:inventory:${next.id}"))
    }

    private fun click(bot: Bot, world: BotWorld, frame: BehaviourFrame, option: BotInterfaceOption): BehaviourState? {
        val state = option.update(bot, world, frame)
        // The option's own success is "clicked"; ours is "nothing left to withdraw", next tick.
        return if (state is BehaviourState.Failed) state else BehaviourState.Wait(1, BehaviourState.Running)
    }

    private const val BANK = "bank"
    private const val NOTES = "bank_notes"
    private const val TOGGLE_NOTES = "Toggle item/note withdrawl"
    private const val WITHDRAW_ALL = "Withdraw-All"
}
