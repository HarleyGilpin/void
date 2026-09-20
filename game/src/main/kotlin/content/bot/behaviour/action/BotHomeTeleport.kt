package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.skill.magic.spell.Teleports
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.player.Player

/**
 * Go home, the way a stranded player would.
 *
 * Casts the same spell through the same code, so the bot stands there through the full cast and
 * cannot do it again for half an hour. Bot-only in that it is not clicked from a spellbook: a bot
 * has no interface open to click.
 */
class BotHomeTeleport(
    private val area: String = "lumbridge_teleport",
    /**
     * Whether the spell would go off right now.
     *
     * The handlers a click goes through, by default, rather than a copy of one of them: every
     * restriction on teleporting is registered there - the tutorial, a random event, a quest
     * disguise - and a bot with its own copy of the timer was exempt from all of the rest. Taken
     * as a parameter only so a test can refuse without reaching into the global handler registry.
     */
    private val allowed: (Player) -> Boolean = { Teleports.canHomeTeleport(it) },
) : BotAction {

    override fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        if (arrived(bot)) {
            return BehaviourState.Success
        }
        if (!allowed(bot.player)) {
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

    override fun toString(): String = "BotHomeTeleport(area=$area)"
}
