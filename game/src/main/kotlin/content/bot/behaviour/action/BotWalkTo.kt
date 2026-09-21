package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.entity.character.mode.EmptyMode
import world.gregs.voidps.engine.event.AuditLog
import world.gregs.voidps.network.client.instruction.Walk
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.random

/**
 * Walk to within [radius] of [x], [y].
 *
 * One click at the start, and the walk was over if anything stopped it: a giant rat biting the
 * bot on the road north of Varrock was enough to end a route and retire the activity for half an
 * hour, forty-two bites' worth in one evening. Halted and not there, the bot clicks again, a few
 * times, before it counts as stuck.
 */
data class BotWalkTo(val x: Int, val y: Int, val radius: Int = 4) : BotAction {
    override fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        walk(bot, world)
        return BehaviourState.Running
    }

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState = when {
        bot.tile.within(x, y, bot.tile.level, radius) -> BehaviourState.Success
        bot.mode is EmptyMode && GameLoop.tick - bot.steps.last > HALTED_TICKS -> {
            if (++frame.attempts <= RETRIES) {
                walk(bot, world)
                bot.steps.last = GameLoop.tick
                BehaviourState.Running
            } else {
                AuditLog.event(bot.player, "bot_stuck", Tile(x, y), bot.tile)
                BehaviourState.Failed(Reason.Stuck)
            }
        }
        else -> BehaviourState.Running
    }

    private fun walk(bot: Bot, world: BotWorld) {
        world.execute(bot.player, Walk(x + random.nextInt(-1, 1), y + random.nextInt(-1, 1)))
    }

    private companion object {
        /** Ticks without a step before the walk is clicked again. */
        const val HALTED_TICKS = 3

        /** Clicks again before a halted walk is given up on. */
        const val RETRIES = 3
    }
}
