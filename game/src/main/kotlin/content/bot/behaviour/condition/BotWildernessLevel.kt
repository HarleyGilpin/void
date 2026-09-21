package content.bot.behaviour.condition

import content.area.wilderness.wildernessLevel
import world.gregs.voidps.engine.entity.character.player.Player

/**
 * The Wilderness level where the bot stands is within [min]..[max]. Outside the Wilderness the
 * level is nought, so `max = 20` is also "somewhere a tablet works".
 */
data class BotWildernessLevel(val min: Int? = null, val max: Int? = null) : Condition(1) {
    override fun keys() = emptySet<String>()
    override fun events() = emptySet<String>()
    override fun check(player: Player): Boolean {
        val level = player.wildernessLevel
        return (min == null || level >= min) && (max == null || level <= max)
    }
}
