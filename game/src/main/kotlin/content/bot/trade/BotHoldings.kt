package content.bot.trade

import content.entity.player.bank.bank
import content.entity.player.bank.noted
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.inv.inventory

/**
 * What a bot has, counted the way a trade counts it.
 *
 * Every decision about trading reads this and nothing else: whether there is ore to sell, how
 * much, and where it is. Kept in code on purpose - the model that reads a player's message is
 * documented as unable to count, so nothing here is ever described to it.
 *
 * Noted and unnoted are one item to a buyer, so they are one item here. Equipment is not counted:
 * a bot's tools are not for sale.
 */
object BotHoldings {

    /** Carried or banked, noted or not. */
    fun count(player: Player, id: String): Int = carried(player, id) + banked(player, id)

    fun carried(player: Player, id: String): Int {
        val inventory = player.inventory
        return inventory.count(id) + noted(id)?.let { inventory.count(it) }.orZero()
    }

    fun banked(player: Player, id: String): Int {
        val bank = player.bank
        return bank.count(id) + noted(id)?.let { bank.count(it) }.orZero()
    }

    /** The note of an unnoted [id], or null when it has none or is one already. */
    fun noted(id: String): String? {
        val note = Item(id).noted ?: return null
        return if (note.id == id) null else note.id
    }

    private fun Int?.orZero(): Int = this ?: 0
}
