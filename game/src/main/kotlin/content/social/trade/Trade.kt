package content.social.trade

import world.gregs.voidps.engine.client.ui.closeMenu
import world.gregs.voidps.engine.client.ui.menu
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.inv.Inventory
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.transact.operation.AddItem.add
import world.gregs.voidps.engine.inv.transact.operation.AddItemLimit.addToLimit
import world.gregs.voidps.engine.inv.transact.operation.RemoveItemLimit.removeToLimit

object Trade {

    fun isTradeInterface(id: String?) = id == "trade_main" || id == "trade_confirm"

    fun isTrading(player: Player, amount: Int): Boolean {
        val interfaceId = player.menu ?: return false
        if (!isTradeInterface(interfaceId)) {
            return false
        }
        if (amount < 1) {
            return false
        }
        return true
    }

    fun getPartner(player: Player): Player? {
        val partner: Player? = player["trade_partner"]
        if (partner == null && isTradeInterface(player.menu)) {
            player.closeMenu()
        }
        return partner
    }
}

fun Inventory.calculateValue(): Long {
    var value = 0L
    for (item in items) {
        if (item.isNotEmpty() && item.amount > 0) {
            value += (item.def.cost * item.amount)
        }
    }
    return value
}

val Player.offer: Inventory
    get() = inventories.inventory("trade_offer", false)

val Player.otherOffer: Inventory
    get() = inventories.inventory("trade_offer", true)

val Player.loanReturnedItems: Inventory
    get() = inventories.inventory("returned_lent_items", false)

val Player.loan: Inventory
    get() = inventories.inventory("item_loan", false)

val Player.otherLoan: Inventory
    get() = inventories.inventory("item_loan", true)

/**
 * Put [amount] of [id] from the inventory into the offer, or as many as are carried.
 *
 * What the offer buttons do once the amount is known, so a bot trades through the same path as a
 * player at the side panel.
 *
 * @return false when nothing could be offered: not trading, or the item is not tradeable.
 */
fun Player.offerTrade(id: String, amount: Int): Boolean {
    if (!Trade.isTrading(this, amount)) {
        return false
    }
    return inventory.transaction {
        val added = removeToLimit(id, amount)
        link(offer).add(id, added)
    }
}

/**
 * Take [amount] of [id] back out of the offer into the inventory.
 *
 * @return false when nothing could be taken back.
 */
fun Player.withdrawOffer(id: String, amount: Int): Boolean {
    if (!Trade.isTrading(this, amount)) {
        return false
    }
    return offer.transaction {
        // Qualified: inside the transaction, a bare `inventory` is the offer itself.
        val added = link(this@withdrawOffer.inventory).addToLimit(id, amount)
        removeToLimit(id, added)
    }
}
