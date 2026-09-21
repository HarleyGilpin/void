package content.bot.behaviour.condition

import content.skill.magic.book.modern.teleBlocked
import world.gregs.voidps.engine.entity.character.player.Player

/** Whether the bot is under Tele Block, [equals] true or false. */
data class BotTeleBlocked(val equals: Boolean = true) : Condition(1) {
    override fun keys() = emptySet<String>()
    override fun events() = emptySet<String>()
    override fun check(player: Player): Boolean = player.teleBlocked == equals
}
