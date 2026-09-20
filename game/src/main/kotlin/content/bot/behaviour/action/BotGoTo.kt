package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.bot.behaviour.navigation.NavigationShortcut
import content.bot.behaviour.setup.Resolver
import content.skill.magic.spell.Teleports
import world.gregs.voidps.engine.client.variable.hasClock
import world.gregs.voidps.engine.client.variable.start
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.mode.EmptyMode
import world.gregs.voidps.engine.get
import world.gregs.voidps.engine.timer.toTicks
import java.util.concurrent.TimeUnit

/** Marks that a bot has tried going home recently, so it does not keep trying. */
private const val HOME_TELEPORT = "bot_home_teleport"

data class BotGoTo(val target: String) : BotAction {
    override fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        val def = Areas.getOrNull(target) ?: return BehaviourState.Failed(Reason.Invalid("No areas found with id '$target'."))
        if (bot.tile in def.area) {
            return BehaviourState.Success
        }
        return BehaviourState.Running
    }

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        if (bot.mode != EmptyMode) {
            return BehaviourState.Running
        }
        val def = Areas.getOrNull(target) ?: return BehaviourState.Failed(Reason.Invalid("No areas found with id '$target'."))
        if (bot.tile in def.area) {
            return BehaviourState.Success
        }

        val list = mutableListOf<Int>()
        val success = world.find(bot.player, list, target)
        return queueRoute(success, list, world, bot, target)
    }

    companion object {
        /**
         * Nowhere to walk to from here.
         *
         * The graph only sets off from nodes within ten tiles, so a bot led somewhere off it -
         * dragged along by a player, or spawned where they were standing - can never route
         * anywhere again, and keeps asking for the same route for the rest of the session.
         * Going home is what a player does about that, and Lumbridge is well covered.
         *
         * Nothing is retried on the spot: the half-hour the spell imposes, and the wait below it,
         * are what stop a bot that is still stuck from casting over and over.
         */
        private fun stranded(bot: Bot): BehaviourState? {
            val player = bot.player
            if (!Settings["bots.homeTeleport", true] || player.hasClock(HOME_TELEPORT)) {
                return null
            }
            if (!Teleports.canHomeTeleport(player)) {
                return null
            }
            val home = Areas.getOrNull("lumbridge_teleport") ?: return null
            if (player.tile in home.area) {
                // Already there and still stuck, so this is not what is wrong.
                return null
            }
            player.start(HOME_TELEPORT, TimeUnit.MINUTES.toTicks(5))
            bot.queue(BehaviourFrame(Resolver("home_teleport", 0, TimeUnit.MINUTES.toTicks(1), actions = listOf(BotHomeTeleport()))))
            return BehaviourState.Running
        }

        internal fun queueRoute(success: Boolean, list: MutableList<Int>, world: BotWorld, bot: Bot, target: String): BehaviourState {
            if (!success) {
                return stranded(bot) ?: BehaviourState.Failed(Reason.NoRoute)
            }
            val actions = mutableListOf<BotAction>()
            var nav: NavigationShortcut? = null
            for (edge in list) {
                val shortcut = world.shortcut(edge)
                if (shortcut != null) {
                    nav = shortcut
                } else {
                    actions.addAll(world.actions(edge) ?: continue)
                }
            }
            if (actions.isNotEmpty()) {
                bot.queue(BehaviourFrame(Resolver("go_to_$target", 0, TimeUnit.SECONDS.toTicks(60), actions = actions)))
            }
            if (nav != null) {
                bot.queue(BehaviourFrame(nav))
            }
            if (bot.frames.isEmpty()) {
                return BehaviourState.Failed(Reason.NoRoute)
            }
            return BehaviourState.Running
        }
    }
}
