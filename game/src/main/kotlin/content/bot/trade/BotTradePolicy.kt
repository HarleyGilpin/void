package content.bot.trade

import content.entity.player.bank.bank
import content.skill.mining.Pickaxe
import content.skill.woodcutting.Hatchet
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.level.Level.hasRequirements
import world.gregs.voidps.engine.entity.character.player.skill.level.Level.hasRequirementsToUse
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.entity.item.slot
import world.gregs.voidps.engine.inv.equipment
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.network.login.protocol.visual.update.player.EquipSlot

/**
 * Whether a bot takes a trade, decided from what is on the table and nothing else.
 *
 * Chat settles what a player *means* - buying, giving - and this settles the numbers, in code,
 * because the model that reads the message cannot count. A player who wants a bot's ore is judged
 * on the coins they put in against guide price; a player giving a bot something is judged on
 * whether the bot can use it and it is better than what the bot already has.
 */
object BotTradePolicy {

    sealed interface Verdict {
        /** Take it as it stands. */
        data object Accept : Verdict

        /** Not yet: the other side has not put enough in, or anything at all. */
        data object Wait : Verdict

        /** They have paid for fewer than were offered, so offer that many. */
        data class Trim(val amount: Int) : Verdict

        data class Decline(val reason: String) : Verdict
    }

    /**
     * Selling [amount] of [id], against [coins] the buyer has put in.
     *
     * Guide price is the floor. Below it is below market and a no, but a buyer who has paid for
     * some of the stack gets that many rather than a refusal.
     */
    fun sale(prices: BotPrices, id: String, amount: Int, coins: Long): Verdict {
        if (prices.guide(id) == null) {
            return Verdict.Decline("no price for $id")
        }
        if (amount <= 0 || coins <= 0) {
            return Verdict.Wait
        }
        val paidFor = prices.affords(id, coins)
        return when {
            paidFor >= amount -> Verdict.Accept
            paidFor <= 0 -> Verdict.Wait
            else -> Verdict.Trim(paidFor)
        }
    }

    /**
     * Being given [offered], with nothing asked in return.
     *
     * Only a tool the bot can use, or gear it has the levels to wear, and that is better than the
     * best it already has - so a player can upgrade a bot's pickaxe or hand it an iron sword, but
     * not fill its inventory with junk. Anything else declines the whole trade: a bot is not a bin.
     */
    fun gift(player: Player, offered: List<Item>): Verdict {
        if (offered.isEmpty()) {
            return Verdict.Wait
        }
        for (item in offered) {
            val tool = Tool.of(item.id)
            if (tool != null) {
                if (!player.hasRequirementsToUse(item)) {
                    return Verdict.Decline("cannot use ${item.id} yet")
                }
                if (tool.rank(item.id) >= best(player, tool)) {
                    return Verdict.Decline("already has as good as ${item.id}")
                }
                continue
            }
            val slot = item.slot
            if (slot == EquipSlot.None) {
                return Verdict.Decline("${item.id} is not a tool or gear")
            }
            if (!player.hasRequirements(item)) {
                return Verdict.Decline("cannot wear ${item.id} yet")
            }
            if (BotGear.worth(item.def) <= BotGear.best(player, slot)) {
                return Verdict.Decline("already has as good as ${item.id}")
            }
        }
        return Verdict.Accept
    }

    /** The rank of the best [tool] the bot owns anywhere, or a rank worse than any tool. */
    fun best(player: Player, tool: Tool): Int {
        var best = Int.MAX_VALUE
        for (inventory in listOf(player.inventory, player.equipment, player.bank)) {
            for (item in inventory.items) {
                if (item.isEmpty()) {
                    continue
                }
                val rank = tool.rank(item.id)
                if (rank != -1 && rank < best) {
                    best = rank
                }
            }
        }
        return best
    }

    /** The kinds of tool a bot will accept, and where each one stands among its kind. */
    enum class Tool(val rank: (String) -> Int) {
        Pickaxes(Pickaxe::rank),
        Hatchets(Hatchet::rank),
        ;

        companion object {
            fun of(id: String): Tool? = entries.firstOrNull { it.rank(id) != -1 }
        }
    }
}
