package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.skill.magic.spell.Teleports
import world.gregs.voidps.engine.data.definition.Areas

/**
 * Go home, the way a stranded player would.
 *
 * Casts the same spell through the same code, so the bot stands there through the full cast and
 * cannot do it again for half an hour. Bot-only in that it is not clicked from a spellbook: a bot
 * has no interface open to click.
 */
data class BotHomeTeleport(val area: String = "lumbridge_teleport") : BotAction {

    override fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        if (arrived(bot)) {
            return BehaviourState.Success
        }
        if (!Teleports.canHomeTeleport(bot.player)) {
            return BehaviourState.Failed(Reason.Invalid("Home teleport is not ready."))
        }
        Teleports.lumbridgeHomeTeleport(bot.player)
        return BehaviourState.Running
    }

    /** The cast is a queued sequence; this waits it out. The frame's timeout bounds the wait. */
    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState = if (arrived(bot)) BehaviourState.Success else BehaviourState.Running

    private fun arrived(bot: Bot): Boolean {
        val definition = Areas.getOrNull(area) ?: return false
        return bot.tile in definition.area
    }
}
