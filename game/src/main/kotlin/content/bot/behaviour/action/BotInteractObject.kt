package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.bot.behaviour.condition.Condition
import world.gregs.voidps.engine.entity.character.mode.EmptyMode
import world.gregs.voidps.engine.entity.character.mode.interact.PlayerOnObjectInteract
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.obj.GameObject
import world.gregs.voidps.engine.entity.obj.GameObjects
import world.gregs.voidps.engine.event.AuditLog
import world.gregs.voidps.engine.event.wildcardEquals
import world.gregs.voidps.engine.map.Spiral
import world.gregs.voidps.network.client.instruction.InteractObject
import kotlin.collections.indexOf
import kotlin.collections.iterator

data class BotInteractObject(
    val option: String,
    val id: String,
    val delay: Int = 0,
    val success: Condition? = null,
    val radius: Int = 10,
    val x: Int? = null,
    val y: Int? = null,
    val condition: Condition? = null,
) : BotAction {
    override fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        if (condition != null && !condition.check(bot.player)) {
            return BehaviourState.Success
        }
        if (success != null && success.check(bot.player)) {
            return BehaviourState.Success
        }
        return BehaviourState.Running
    }

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame) = when {
        condition != null && !condition.check(bot.player) -> BehaviourState.Success
        success?.check(bot.player) == true -> BehaviourState.Success
        bot.mode is PlayerOnObjectInteract -> if (success == null) BehaviourState.Success else BehaviourState.Running
        bot.mode is EmptyMode -> search(bot, world, frame)
        else -> null
    }

    private fun search(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        val player = bot.player
        val start = if (x != null && y != null) player.tile.copy(x = x, y = y) else player.tile
        for (tile in Spiral.spiral(start, radius)) {
            for (obj in GameObjects.at(tile)) {
                return interact(player, obj, world, frame) ?: continue
            }
        }
        return handleNoTarget(player, frame)
    }

    /**
     * Every tenth go at the same thing is written to the audit log: which object, where it is and
     * where the bot is. An interaction that keeps ending without its [success] - a rock it cannot
     * reach, an option that does nothing for it - used to run its frame out in silence and leave
     * "stuck" as the whole of the report.
     */
    private fun interact(player: Player, obj: GameObject, world: BotWorld, frame: BehaviourFrame): BehaviourState? {
        if (!wildcardEquals(id, obj.id)) {
            return null
        }
        val index = obj.def(player).options?.indexOf(option)
        if (index == null || index == -1) {
            return null
        }
        if (++frame.attempts % REPORT_EVERY == 0) {
            AuditLog.event(player, "bot_object", "retry", obj.id, "${obj.x},${obj.y}", player.tile, frame.attempts)
        }
        val valid = world.execute(player, InteractObject(obj.intId, obj.x, obj.y, index + 1))
        if (!valid) {
            return BehaviourState.Failed(Reason.Invalid("Invalid object interaction: $obj ${index + 1}"))
        }
        return BehaviourState.Running
    }

    private fun handleNoTarget(player: Player, frame: BehaviourFrame): BehaviourState {
        if (success == null) {
            return BehaviourState.Failed(Reason.NoTarget)
        }
        if (++frame.attempts % REPORT_EVERY == 0) {
            AuditLog.event(player, "bot_object", "no_target", id, radius, player.tile, frame.attempts)
        }
        if (delay > 0) {
            return BehaviourState.Wait(delay, BehaviourState.Running)
        }
        return BehaviourState.Running
    }

    private companion object {
        /** Attempts between audit lines, so a long wait on a depleted rock is a line, not a flood. */
        const val REPORT_EVERY = 10
    }
}
