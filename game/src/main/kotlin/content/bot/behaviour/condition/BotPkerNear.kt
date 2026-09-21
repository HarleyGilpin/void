package content.bot.behaviour.condition

import content.area.wilderness.Wilderness
import content.area.wilderness.inWilderness
import content.bot.isBot
import content.entity.combat.dead
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.combatLevel

/**
 * A player who could attack the bot is within [radius] tiles: not a bot, alive, in the Wilderness
 * with it, and within the combat-level band the level allows. What a wary farm script watched for.
 */
data class BotPkerNear(val radius: Int) : Condition(1) {
    override fun keys() = emptySet<String>()
    override fun events() = emptySet<String>()
    override fun check(player: Player): Boolean {
        if (!player.inWilderness) {
            return false
        }
        val range = Wilderness.combatRange(player)
        return Players.any { other -> other !== player && !other.isBot && !other.dead && other.combatLevel in range && other.tile.within(player.tile, radius) }
    }
}
