package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.bot.behaviour.condition.Condition
import content.entity.combat.attacker
import content.entity.combat.dead
import content.entity.combat.underAttack
import world.gregs.voidps.engine.client.variable.hasClock
import world.gregs.voidps.engine.client.variable.start
import world.gregs.voidps.engine.entity.character.mode.EmptyMode
import world.gregs.voidps.engine.entity.character.mode.interact.PlayerOnFloorItemInteract
import world.gregs.voidps.engine.entity.character.mode.interact.PlayerOnNPCInteract
import world.gregs.voidps.engine.entity.character.npc.NPCs
import world.gregs.voidps.engine.entity.item.floor.FloorItems
import world.gregs.voidps.engine.event.wildcardEquals
import world.gregs.voidps.engine.map.Spiral
import world.gregs.voidps.network.client.instruction.InteractFloorItem
import world.gregs.voidps.network.client.instruction.InteractNPC

/**
 * Fight npcs matching [id], picking up the bot's own drops between fights.
 *
 * @param lootOverValue what a drop must be worth to be picked up, when [loot] is not given.
 * @param loot the drops to pick up, by id with wildcards, and no others: a dragon farmer takes
 * the bones and the hide and leaves the rune dagger and the runes where they fell, for whoever
 * comes by. Worth is not looked at when this is set.
 */
data class BotFightNpc(
    val id: String,
    val delay: Int = 0,
    val success: Condition? = null,
    val radius: Int = 10,
    val lootOverValue: Int = 0,
    val loot: Set<String>? = null,
) : BotAction {
    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame) = when {
        success?.check(bot.player) == true -> BehaviourState.Success
        bot.mode is PlayerOnNPCInteract -> {
            // The kill ends the fight a few ticks before the drops land, once the death animation
            // has played; remembered, so the search that follows waits for them.
            bot.player.start(AFTER_FIGHT, AFTER_FIGHT_TICKS)
            if (success == null) BehaviourState.Success else BehaviourState.Running
        }
        bot.mode is PlayerOnFloorItemInteract -> BehaviourState.Running
        bot.mode is EmptyMode -> search(bot, world)
        else -> null
    }

    /**
     * Drops first, anywhere within the radius, then something to fight. Searched a tile at a time
     * for both, the next dragon was nearer than the last one's bones more often than not, and
     * the bones were left where they fell for the two minutes they lasted.
     */
    private fun search(bot: Bot, world: BotWorld): BehaviourState {
        val player = bot.player
        for (tile in Spiral.spiral(player.tile, radius)) {
            for (item in FloorItems.at(tile)) {
                if (item.owner != player.accountName) {
                    continue
                }
                if (!wanted(item.id, item.def.cost)) {
                    continue
                }
                val index = item.def.floorOptions.indexOf("Take")
                val valid = world.execute(bot.player, InteractFloorItem(item.def.id, item.tile.x, item.tile.y, index))
                if (!valid) {
                    return BehaviourState.Failed(Reason.Invalid("Invalid floor item interaction: $item $index"))
                }
                return BehaviourState.Running
            }
        }
        if (player.hasClock(AFTER_FIGHT)) {
            return BehaviourState.Running
        }
        for (tile in Spiral.spiral(player.tile, radius)) {
            for (npc in NPCs.at(tile)) {
                if (!wildcardEquals(id, npc.id)) {
                    continue
                }
                val index = npc.def(player).options.indexOf("Attack")
                if (index == -1) {
                    continue
                }
                if (npc.dead || (npc.underAttack && npc.attacker != player)) {
                    continue
                }
                val valid = world.execute(bot.player, InteractNPC(npc.index, index + 1))
                if (!valid) {
                    return BehaviourState.Failed(Reason.Invalid("Invalid npc interaction: ${npc.index} ${index + 1}"))
                }
                bot.player.start("fight_starting", 5)
                return BehaviourState.Running
            }
        }
        return handleNoTarget()
    }

    /** Whether a drop of [id] worth [cost] is one to pick up. */
    private fun wanted(id: String, cost: Int): Boolean {
        val loot = loot ?: return cost > lootOverValue
        return loot.any { wildcardEquals(it, id) }
    }

    private fun handleNoTarget(): BehaviourState {
        if (success == null) {
            return BehaviourState.Failed(Reason.NoTarget)
        }
        if (delay > 0) {
            return BehaviourState.Wait(delay, BehaviourState.Running)
        }
        return BehaviourState.Running
    }

    companion object {
        /** Kept running while the bot is in a fight; a search this soon after one waits for the drops. */
        const val AFTER_FIGHT = "bot_after_fight"

        /** The death animation and the tick before it, with room to spare. */
        const val AFTER_FIGHT_TICKS = 10
    }
}
