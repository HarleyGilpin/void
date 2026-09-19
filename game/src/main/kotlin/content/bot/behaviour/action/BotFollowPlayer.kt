package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import world.gregs.voidps.engine.client.update.view.Viewport.Companion.VIEW_RADIUS
import world.gregs.voidps.engine.entity.character.mode.Follow
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.network.client.instruction.InteractPlayer

/**
 * Walk along with a player who asked the bot to come with them.
 *
 * Sent as the same interaction a person would click, so the bot follows exactly as a player does.
 * The activity underneath is left on the stack and resumes when this finishes.
 *
 * @param ticks how long to keep it up before going back to what it was doing.
 */
class BotFollowPlayer(
    private val targetIndex: Int,
    private val ticks: Int,
) : BotAction {

    private var remaining = ticks

    override fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        remaining = ticks
        if (!follow(bot, world)) {
            return BehaviourState.Failed(content.bot.behaviour.Reason.NoTarget)
        }
        return BehaviourState.Running
    }

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState? {
        if (--remaining <= 0) {
            return BehaviourState.Success
        }
        val target = Players.indexed(targetIndex)
        // Gone, logged out, or walked off further than the bot could have seen them go.
        if (target == null || !target.tile.within(bot.player.tile, GIVE_UP_RADIUS)) {
            return BehaviourState.Success
        }
        // Anything else the bot does replaces its mode, so following has to be re-asserted rather
        // than set once and assumed to hold.
        if (bot.player.mode !is Follow) {
            follow(bot, world)
        }
        return BehaviourState.Running
    }

    private fun follow(bot: Bot, world: BotWorld): Boolean {
        val option = bot.player.options.indexOf(FOLLOW)
        if (option == -1) {
            return false
        }
        Players.indexed(targetIndex) ?: return false
        return world.execute(bot.player, InteractPlayer(targetIndex, option))
    }

    override fun toString(): String = "BotFollowPlayer(target=$targetIndex, ticks=$ticks)"

    private companion object {
        const val FOLLOW = "Follow"

        /** Beyond chat range they are not really being followed any more. */
        const val GIVE_UP_RADIUS = VIEW_RADIUS
    }
}
