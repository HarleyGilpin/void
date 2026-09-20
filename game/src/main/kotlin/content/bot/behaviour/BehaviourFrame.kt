package content.bot.behaviour

import content.bot.Bot
import content.bot.behaviour.action.BotAction

/**
 * Tracks an ongoing [behaviour], it's [state] which action [index] is in progress
 * [timeout] and any actions which are [blocked] from being retried.
 */
data class BehaviourFrame(
    val behaviour: Behaviour,
    var state: BehaviourState = BehaviourState.Pending,
    var index: Int = 0,
    var blocked: MutableSet<String> = mutableSetOf(),
    var timeout: Int = 0,
    /** How many times the current action has gone back to looking for its target. */
    var attempts: Int = 0,
) {

    fun action(): BotAction = behaviour.actions[index]

    fun completed() = index >= behaviour.actions.size

    /** Over, however it got there, and waiting to be popped rather than still doing anything. */
    val finished: Boolean
        get() = state is BehaviourState.Success || state is BehaviourState.Failed

    /**
     * Finish now, with nothing left to move on to.
     *
     * Setting the state alone is not enough for a behaviour with more than one action: the manager
     * reads [BehaviourState.Success] as "that step is done" and starts the next one, so a behaviour
     * told to stop halfway through would carry on into the step after it.
     */
    fun finish() {
        index = behaviour.actions.lastIndex
        state = BehaviourState.Success
    }

    fun start(bot: Bot, world: BotWorld) {
        val action = action()
        state = action.start(bot, world, this)
    }

    fun update(bot: Bot, world: BotWorld) {
        if (++timeout > behaviour.timeout) {
            fail(Reason.Timeout)
            return
        }
        val action = action()
        state = action.update(bot, world, this) ?: return
    }

    fun next(): Boolean {
        if (index >= behaviour.actions.lastIndex) {
            return false
        }
        index++
        attempts = 0
        state = BehaviourState.Running
        return true
    }

    fun fail(reason: Reason) {
        state = BehaviourState.Failed(reason)
    }

    fun success() {
        if (state is BehaviourState.Failed) {
            return
        }
        state = BehaviourState.Success
    }
}
