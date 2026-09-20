package content.bot.trade

import content.entity.player.bank.bank
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.item.slot
import world.gregs.voidps.engine.inv.equipment
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.network.login.protocol.visual.update.player.EquipSlot

/**
 * How good a piece of wearable gear is, as one number, so that "better" can be decided in code.
 *
 * A weapon is its attack bonuses and strength; anything else is its defence bonuses. That is
 * crude next to the real combat formula, but it only has to rank an iron sword above a bronze one
 * and a steel platebody above leather, and it has to do it for a gift the bot is being handed and
 * for a setup that lists bronze but should be content with the iron the bot was given.
 */
object BotGear {

    private val attack = listOf("stab_attack", "slash_attack", "crush_attack", "magic_attack", "range_attack", "strength", "ranged_strength")
    private val defence = listOf("stab_defence", "slash_defence", "crush_defence", "magic_defence", "range_defence")

    /** Zero for anything that is not gear, or gear with nothing to it. */
    fun worth(definition: ItemDefinition): Int {
        val keys = when (definition.slot) {
            EquipSlot.None -> return 0
            EquipSlot.Weapon -> attack
            else -> defence
        }
        return keys.sumOf { definition[it, 0] }
    }

    fun worth(id: String): Int {
        val definition = ItemDefinitions.getOrNull(id) ?: return 0
        return worth(definition)
    }

    /** Whether [worn] is at least as good as the best of [ids], for a setup that lists a tier. */
    fun atLeast(worn: ItemDefinition, ids: Set<String>): Boolean {
        val own = worth(worn)
        return own > 0 && own >= ids.maxOf { worth(it) }
    }

    /** The worth of the best gear for [slot] the bot owns anywhere, or zero. */
    fun best(player: Player, slot: EquipSlot): Int {
        var best = 0
        for (inventory in listOf(player.inventory, player.equipment, player.bank)) {
            for (item in inventory.items) {
                if (item.isEmpty() || item.slot != slot) {
                    continue
                }
                best = maxOf(best, worth(item.def))
            }
        }
        return best
    }
}
