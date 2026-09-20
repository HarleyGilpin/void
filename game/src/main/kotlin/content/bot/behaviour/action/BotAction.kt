package content.bot.behaviour.action

import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import world.gregs.voidps.engine.get
import world.gregs.voidps.network.client.instruction.*
import kotlin.collections.iterator

sealed interface BotAction {
    fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState = BehaviourState.Running
    fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState? = null

    /**
     * Whether this is how the bot stays alive.
     *
     * An activity's reactive actions are held while the bot is doing something it was told to do
     * instead - otherwise a bot asked to come along would keep re-engaging whatever it was
     * fighting. Eating is not like that: a bot that cannot eat while following somebody around
     * simply dies, which is why following used to give up as soon as a bot got hurt.
     */
    val survival: Boolean
        get() = false
}
