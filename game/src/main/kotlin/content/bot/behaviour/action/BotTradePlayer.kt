package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.bot.behaviour.Takeover
import content.bot.behaviour.condition.BotItem
import content.bot.trade.BotGear
import content.bot.trade.BotHoldings
import content.bot.trade.BotPrices
import content.bot.trade.BotTradePolicy
import content.bot.trade.BotTradePolicy.Verdict
import content.social.trade.Trade
import content.social.trade.exchange.GrandExchange
import content.social.trade.offer
import content.social.trade.offerTrade
import content.social.trade.otherOffer
import content.social.trade.withdrawOffer
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.client.ui.closeMenu
import world.gregs.voidps.engine.client.ui.menu
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.req.hasRequest
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.entity.item.slot
import world.gregs.voidps.engine.event.AuditLog
import world.gregs.voidps.engine.get
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.network.client.instruction.InteractPlayer
import world.gregs.voidps.network.login.protocol.visual.update.player.EquipSlot

/**
 * Trade with the player who asked, through the real trade screen.
 *
 * Both directions of a trade a player can propose in chat. Selling: the bot puts in everything it
 * carries of [selling], waits for the coins, and takes the deal at guide price - or trims its
 * stack to what was paid for. Receiving: the bot looks at what is offered and takes it only if it
 * is a tool it can use, or gear it can wear, that beats what it has - and puts the gear on once
 * the trade is done, since a sword left in the inventory is no upgrade. Either way the bot is the one to ask for the
 * trade, and keeps asking: a gift used to wait on the player's request, and a player who has
 * just been told "no problem" types "trade me" at a bot that is standing there waiting for them.
 *
 * The screen is driven as a player drives it, one click a tick: the "Trade with" option to open
 * or accept a request, Accept on each stage, Decline when the answer is no. Items go into the
 * offer through the same code as the side panel. Nothing is decided here: [BotTradePolicy] does,
 * from what is on the table.
 *
 * One instance per trade, like following, so it can keep its clock and remember which stage it
 * has accepted. Ends on its own when the trade completes, the player leaves, or the time is up,
 * so the interruption never has to fail hard and throw away the activity underneath.
 *
 * @param selling what to sell, or null when the bot is the one being given something.
 * @param ticks how long to give the whole thing, waiting on the player included.
 */
class BotTradePlayer(
    private val targetIndex: Int,
    private val leader: String,
    private val selling: String?,
    private val ticks: Int,
    /** Prices, resolved late because the exchange lives in the world. */
    private val prices: () -> BotPrices = { BotPrices(get<GrandExchange>().history) },
) : BotAction,
    Takeover {

    private var remaining = ticks

    /** Whether the bot has clicked Accept on the confirmation screen; after it, a closed screen is a done deal. */
    private var confirmed = false

    /** Whether Accept has been clicked on the current state of the other side's offer. */
    private var accepted = false

    /** What the other side's offer looked like when Accept was last clicked. */
    private var seen = 0

    private var lastRequest = NEVER

    /** What the other side had put in when Accept was clicked, so a gift can be put on after. */
    private var taken: List<Item> = emptyList()

    /** Putting on the gear that was taken, once the screen has closed on a done deal. */
    private var wearing: BotSwitchSetup? = null

    private var wearTries = 0

    override fun extend() {
        remaining = ticks
    }

    /** A trade screen left open would hold the other player as well; close it however this ends. */
    override fun release(player: Player) {
        if (Trade.isTradeInterface(player.menu)) {
            player.closeMenu()
        }
    }

    override fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        remaining = ticks
        confirmed = false
        accepted = false
        taken = emptyList()
        wearing = null
        wearTries = 0
        if (target() == null) {
            return BehaviourState.Failed(Reason.NoTarget)
        }
        if (selling != null && BotHoldings.carried(bot.player, selling) <= 0) {
            return BehaviourState.Failed(Reason.Invalid("Nothing carried to sell: $selling."))
        }
        return BehaviourState.Running
    }

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState? {
        val player = bot.player
        val target = target()
        if (target == null) {
            release(player)
            return BehaviourState.Success
        }
        if (--remaining <= 0) {
            release(player)
            AuditLog.event(player, "bot_trade", "timed_out", leader)
            return BehaviourState.Success
        }
        // The frame's own timeout is a hard failure, which would throw away the activity underneath;
        // [remaining] bounds the whole thing.
        frame.timeout = 0
        return when (player.menu) {
            CONFIRM -> confirm(bot, world, frame)
            MAIN -> negotiate(bot, world, frame)
            else -> outside(bot, world, frame, target)
        }
    }

    /** The second stage: everything has been agreed, so accept once and wait for the other side. */
    private fun confirm(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState? {
        if (confirmed) {
            return BehaviourState.Running
        }
        confirmed = true
        return click(bot, world, frame, ACCEPT, "trade_confirm:accept")
    }

    /** The first stage: put the goods in, judge what the other side put in, and answer. */
    private fun negotiate(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState? {
        val player = bot.player
        // Counted as notes too: the goods go in as notes, and a guard that counted only the item
        // saw an empty offer every tick, put the whole stack back in after every trim, and the
        // buyer watched twenty-seven and fifteen take turns.
        if (selling != null && offered(player, selling) == 0) {
            val carried = BotHoldings.carried(player, selling)
            val id = if (player.inventory.count(selling) > 0) selling else BotHoldings.noted(selling) ?: selling
            if (carried > 0 && player.offerTrade(id, carried)) {
                return BehaviourState.Wait(1, BehaviourState.Running)
            }
        }
        val theirs = player.otherOffer
        val state = theirs.items.sumOf { if (it.isEmpty()) 0 else it.id.hashCode() + it.amount }
        if (state != seen) {
            // They changed their side, so whatever was accepted was accepted for something else.
            seen = state
            accepted = false
        }
        val verdict = if (selling != null) {
            BotTradePolicy.sale(prices(), selling, offered(player, selling), theirs.count(COINS).toLong())
        } else {
            BotTradePolicy.gift(player, theirs.items.filter { !it.isEmpty() })
        }
        return when (verdict) {
            Verdict.Accept -> {
                if (accepted) {
                    return BehaviourState.Running
                }
                accepted = true
                taken = theirs.items.filter { !it.isEmpty() }
                AuditLog.event(player, "bot_trade", "accept", leader, selling ?: "")
                click(bot, world, frame, ACCEPT, "trade_main:accept")
            }
            Verdict.Wait -> BehaviourState.Running
            is Verdict.Trim -> {
                val id = selling!!
                val noted = BotHoldings.noted(id)
                val offered = player.offer.count(id) + (noted?.let { player.offer.count(it) } ?: 0)
                val excess = offered - verdict.amount
                val remove = if (noted != null && player.offer.count(noted) > 0) noted else id
                player.withdrawOffer(remove, excess)
                AuditLog.event(player, "bot_trade", "trim", leader, id, verdict.amount)
                BehaviourState.Wait(1, BehaviourState.Running)
            }
            is Verdict.Decline -> {
                AuditLog.event(player, "bot_trade", "decline", leader, verdict.reason)
                click(bot, world, frame, DECLINE, "trade_main:decline")
                BehaviourState.Success
            }
        }
    }

    /** How many of [id] the bot has on the table, as the item or as its note. */
    private fun offered(player: Player, id: String): Int = player.offer.count(id) + (BotHoldings.noted(id)?.let { player.offer.count(it) } ?: 0)

    /** No screen open: the deal is done, or it has not started, or the player is being waited on. */
    private fun outside(bot: Bot, world: BotWorld, frame: BehaviourFrame, target: Player): BehaviourState {
        val player = bot.player
        if (confirmed) {
            return wear(bot, world, frame)
        }
        // Their request is answered by making the same one back; the engine matches the pair.
        val asked = target.hasRequest(player, TRADE)
        // Checked against the sentinel first: tick minus Int.MIN_VALUE overflows negative and
        // would swallow the very first request.
        val mine = lastRequest == NEVER || GameLoop.tick - lastRequest >= REQUEST_EVERY
        if (asked || mine) {
            val option = player.options.indexOf(TRADE_WITH)
            if (option == -1) {
                return BehaviourState.Failed(Reason.Invalid("No '$TRADE_WITH' option."))
            }
            lastRequest = GameLoop.tick
            world.execute(player, InteractPlayer(targetIndex, option))
            return BehaviourState.Wait(1, BehaviourState.Running)
        }
        return BehaviourState.Running
    }

    /**
     * The deal is done; put on whatever gear it brought, then finish.
     *
     * Tools stay in the inventory, where mining and woodcutting look for them. A wield that does
     * not take - the option missing, the engine refusing - is given up on after a few tries rather
     * than holding the interruption until its clock runs out.
     */
    private fun wear(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        val player = bot.player
        val setup = wearing ?: run {
            val gear = taken.filter { it.slot != EquipSlot.None && BotGear.worth(it.def) > 0 && player.inventory.contains(it.id) }
            if (gear.isEmpty()) {
                return done(player)
            }
            BotSwitchSetup(gear.associate { it.slot to BotItem(setOf(it.id)) }).also { wearing = it }
        }
        if (++wearTries > WEAR_TRIES) {
            return done(player)
        }
        return when (setup.update(bot, world, frame)) {
            is BehaviourState.Wait -> BehaviourState.Wait(1, BehaviourState.Running)
            else -> done(player)
        }
    }

    private fun done(player: Player): BehaviourState {
        AuditLog.event(player, "bot_trade", "completed", leader, selling ?: "")
        return BehaviourState.Success
    }

    private fun click(bot: Bot, world: BotWorld, frame: BehaviourFrame, option: String, component: String): BehaviourState? {
        val state = BotInterfaceOption(option, component).update(bot, world, frame)
        return if (state is BehaviourState.Failed) state else BehaviourState.Wait(1, BehaviourState.Running)
    }

    /** The player this is trading with, if they are still the one at that index. */
    private fun target(): Player? {
        val target = Players.indexed(targetIndex) ?: return null
        if (leader.isNotEmpty() && target.accountName != leader) {
            return null
        }
        return target
    }

    override fun toString(): String = "BotTradePlayer(target=$targetIndex, selling=$selling)"

    private companion object {
        const val MAIN = "trade_main"
        const val CONFIRM = "trade_confirm"
        const val TRADE = "trade"
        const val TRADE_WITH = "Trade with"
        const val ACCEPT = "Accept"
        const val DECLINE = "Decline"
        const val COINS = "coins"

        /** How often to send a trade request a player has not answered. */
        const val REQUEST_EVERY = 15

        /** No request sent yet; never used in tick arithmetic. */
        const val NEVER = Int.MIN_VALUE

        /** How many ticks to spend trying to put a gift on before giving up on it. */
        const val WEAR_TRIES = 4
    }
}
