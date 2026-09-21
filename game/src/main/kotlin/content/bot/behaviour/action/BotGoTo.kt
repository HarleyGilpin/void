package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Reason
import content.bot.behaviour.navigation.NavigationShortcut
import content.bot.behaviour.setup.Resolver
import content.bot.interrupted
import content.quest.instance
import content.skill.magic.spell.Teleports
import world.gregs.voidps.engine.client.variable.hasClock
import world.gregs.voidps.engine.client.variable.start
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.mode.EmptyMode
import world.gregs.voidps.engine.get
import world.gregs.voidps.engine.timer.toTicks
import world.gregs.voidps.type.Distance
import java.util.concurrent.TimeUnit
import world.gregs.voidps.type.random as rng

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
        /** Roughly how many failed routes a stranded bot takes before it gives up and goes home. */
        private const val STAGGER = 20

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
            // Doing as it was told. Vanishing to Lumbridge in the middle of walking along with the
            // player who asked for company is worse than standing still for the minute it lasts.
            if (bot.interrupted) {
                return null
            }
            // Inside a dungeon, a cutscene, or anything else built around one player: the way out
            // of those is their own, and the spell would leave everything they set up behind.
            if (player.instance() != null) {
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
            // Spread out rather than all together. Bots spawn on whoever typed ::bots, so fifty of
            // them can be stranded on the same tile in the same tick, and one gate would have all
            // fifty cast at once - and again together when the half hour was up.
            if (rng.nextInt(STAGGER) != 0) {
                return null
            }
            player.start(HOME_TELEPORT, TimeUnit.MINUTES.toTicks(5))
            bot.queue(BehaviourFrame(Resolver("home_teleport", 0, TimeUnit.MINUTES.toTicks(1), actions = listOf(BotHomeTeleport()))))
            return BehaviourState.Running
        }

        /**
         * How long a route gets: as many ticks as it has tiles, and a half again, with something
         * for each door and gate on the way.
         *
         * A minute, whatever the route, covered the graph until the Wilderness: the exchange to
         * the east dragons is three hundred tiles and a gate, and every bot sent along it was
         * timed out on the last leg but one, wherever it was standing. A tile a tick is a walk;
         * a bot with the run left to do it is early.
         */
        internal fun routeTimeout(bot: Bot, actions: List<BotAction>): Int {
            var ticks = 0
            var x = bot.tile.x
            var y = bot.tile.y
            for (action in actions) {
                if (action is BotWalkTo) {
                    ticks += Distance.manhattan(x, y, action.x, action.y)
                    x = action.x
                    y = action.y
                } else {
                    ticks += ACTION_TICKS
                }
            }
            return maxOf(MIN_ROUTE_TICKS, ticks + ticks / 2)
        }

        /** The least any route gets, the minute they all used to. */
        private const val MIN_ROUTE_TICKS = 100

        /** For a leg that is not a walk: opening something, crossing something, and a click again. */
        private const val ACTION_TICKS = 20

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
                bot.queue(BehaviourFrame(Resolver("go_to_$target", 0, routeTimeout(bot, actions), actions = actions)))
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
