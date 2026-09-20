package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.player.Teleport
import world.gregs.voidps.engine.map.collision.random

/**
 * A spellbook teleport, cast without the runes.
 *
 * Goes through [Teleport.teleport] as the spell does - the same take-off restrictions, the same
 * animation and landing - with no spell named, which is what skips the rune check. Bots are not
 * made to hold runes for every destination they need: a bot that has to fetch law runes before it
 * can sell its ore is a bot that mostly fetches law runes. The restrictions stay, so a bot can no
 * more teleport out of a random event this way than by clicking.
 *
 * Stateless, like every action parsed from a table: one instance serves every bot on the activity.
 * A cast that is refused shows as a bot still standing where it was once the queue has run, and is
 * simply cast again; the frame's timeout is what gives up.
 */
data class BotTeleport(val area: String, val type: String = "modern") : BotAction {

    override fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState = arrived(bot) ?: cast(bot)

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        arrived(bot)?.let { return it }
        // The cast is a queued sequence a few ticks long; wait it out rather than stack another.
        if (bot.player.queue.contains(QUEUE)) {
            return BehaviourState.Running
        }
        return cast(bot)
    }

    private fun arrived(bot: Bot): BehaviourState? {
        val definition = Areas.getOrNull(area) ?: return BehaviourState.Failed(Reason.Invalid("Unknown area '$area'."))
        return if (bot.tile in definition.area) BehaviourState.Success else null
    }

    private fun cast(bot: Bot): BehaviourState {
        val tile = Areas[area].random(bot.player) ?: return BehaviourState.Failed(Reason.Invalid("Nowhere to land in '$area'."))
        // False means something strong is already queued - a cast under way, a cutscene - and the
        // teleport was not. Nothing to do but ask again once it has cleared.
        if (!Teleport.teleport(bot.player, tile, type, spell = null)) {
            return BehaviourState.Wait(1, BehaviourState.Running)
        }
        return BehaviourState.Wait(CAST_TICKS, BehaviourState.Running)
    }

    private companion object {
        /** The queue [Teleport.teleport] runs the cast on. */
        const val QUEUE = "teleport"

        /** Cast animation, the move, and the landing animation. */
        const val CAST_TICKS = 5
    }
}
