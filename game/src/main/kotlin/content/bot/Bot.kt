package content.bot

import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.Reason
import content.bot.behaviour.action.BotAction
import content.bot.behaviour.activity.BotActivity
import content.bot.behaviour.perception.BotCombatContext
import world.gregs.voidps.engine.entity.character.Character
import world.gregs.voidps.engine.entity.character.player.Player
import java.util.Stack

data class Bot(val player: Player) : Character by player {
    /**
     * Ids this bot will not be given: activities it gave up on, shortcuts that did not work, and
     * whatever is running right now.
     *
     * Read as a plain set by [content.bot.behaviour.navigation.NavigationGraph] too, which is why
     * it holds more than activities.
     */
    val blocked: MutableSet<String> = mutableSetOf()

    /**
     * When each activity this bot gave up on may be tried again.
     *
     * A block used to last the session, so an activity that failed once because the bot was a
     * level short, or had just spent the thing it needed, was gone until the bot logged out.
     * Only activities wear off: a navigation shortcut that failed is a fact about the graph.
     */
    internal val blockedUntil: MutableMap<String, Int> = mutableMapOf()

    /** Which sort of player this is, as the archetype table names it; empty until a selector says. */
    var archetype: String = ""
    var previous: BotActivity? = null
    val frames = Stack<BehaviourFrame>()
    val available = mutableSetOf<String>()
    var evaluate = mutableSetOf<String>()
    var combatContext: BotCombatContext? = null

    /**
     * Forces the manager to always (re)assign this activity id instead of picking from [available] or [previous].
     *
     * Used by bots that are designed for a single role (e.g. PvP clan-war tiers) where the normal pick/reuse
     * path would drift to another activity after a hard-fail, timeout, or death. Read by:
     * - [content.bot.BotManager.assignRandom]: skips random selection, always assigns the pinned id.
     * - [content.bot.BotManager.start]: if a non-area setup requirement fails, invokes [refresh] instead of
     *   spawning a resolver frame (bots shouldn't wander off to "fetch" missing kit).
     * - [content.bot.BotManager.handleFail]: soft-fail on the pinned activity does not blacklist it.
     */
    var pinned: String? = null

    /**
     * An activity a player asked this bot for, honoured ahead of selection until [orderedUntil].
     *
     * Unlike [pinned] this is a passing instruction rather than a role: it is dropped the moment it
     * expires or stops being possible, and the bot goes back to choosing for itself. Set through
     * [content.bot.BotManager.order], read by [content.bot.BotManager.assignRandom].
     */
    var ordered: String? = null

    /** Tick [ordered] stops being honoured. */
    var orderedUntil: Int = 0

    /**
     * Whether a bot with nothing it can do may be given anything at all.
     *
     * The manager's fallback grants a random activity's requirements and sends the bot off to
     * it, which is right for a rolled bot and wrong for a made one: an essence miner whose mine
     * trip has just been retired for half an hour is not a magic tutor's pupil for the duration.
     * A bot made for one thing idles until it can do that thing again.
     */
    var wanders: Boolean = true

    fun noTask() = frames.isEmpty()

    internal fun action(): BotAction = frames.peek().action()

    internal fun frame(): BehaviourFrame = frames.peek()

    internal fun reset() {
        frames.clear()
    }

    internal fun queue(frame: BehaviourFrame) {
        frames.add(frame)
    }

    fun stop() {
        if (noTask()) {
            return
        }
        frame().state = BehaviourState.Failed(Reason.Cancelled)
    }

    override fun toString(): String = "BOT ${player.accountName}"
}

/**
 * Something a player told this bot to do is on the stack, holding its own activity underneath.
 *
 * Any frame rather than the top one. A survival reactive can push a route, or a way home, above an
 * interruption, and reading only the top meant that the moment it did, every held reactive resumed
 * and the bot that had agreed to come along wandered off mid-follow.
 */
val Bot.interrupted: Boolean
    get() {
        for (i in frames.indices) {
            if (frames[i].behaviour.exclusive) {
                return true
            }
        }
        return false
    }

val Player.isBot: Boolean
    get() = contains("bot")

val Player.bot: Bot
    get() = get("bot")!!
