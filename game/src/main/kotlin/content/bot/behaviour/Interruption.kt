package content.bot.behaviour

import content.bot.behaviour.action.BotAction
import content.bot.behaviour.condition.Condition
import world.gregs.voidps.engine.entity.character.player.Player

/**
 * Something a bot has been made to do, on top of whatever it was already doing.
 *
 * Coming along with a player, waiting somewhere, going home when there is nowhere left to walk:
 * each of them stops the activity underneath, runs, and hands it back. That shape used to be
 * hand-built at every call site, and every bug it caused was a piece of the shape somebody forgot
 * - a mode left set so the bot kept walking after being told to stop, a second copy pushed on top
 * of the first, a clock left running that tore down the stack mid-fight, a step underneath left
 * waiting on a request that had been thrown away.
 *
 * So the whole shape lives here and in [content.bot.BotManager.interrupt]:
 * - pushing the same interruption twice **extends** it rather than stacking a second one, unless
 *   the one already there has finished and is only waiting to be popped;
 * - whatever its actions took over is **released** however it ends, including a hard failure;
 * - ending it by hand **finishes** it, rather than finishing the step it happened to be on;
 * - the step underneath is **started again** rather than resumed mid-flight;
 * - the activity's own reactives are held, except the ones that keep the bot alive - and they
 *   stay held even when something is pushed on top of this, which a survival reactive can do.
 *
 * Deliberately not a [content.bot.behaviour.activity.BotActivity]: activities own a capacity slot
 * the manager releases when they end, and an interruption was never given one.
 */
data class Interruption(
    override val id: String,
    override val timeout: Int,
    override val actions: List<BotAction>,
) : Behaviour {
    override val requires: List<Condition> = emptyList()
    override val setup: List<Condition> = emptyList()
    override val reactive: List<BotAction> = emptyList()
    override val produces: Set<String> = emptySet()
    override val exclusive: Boolean = true
}

/**
 * An action that takes something of the bot's over, and has to be told when it gets it back.
 *
 * Following is the example: it is a mode, not a step, so ending the behaviour that started it
 * leaves the bot walking after somebody until something else happens to replace it.
 */
interface Takeover {
    /** Asked for again while already running: start its time over rather than stack another. */
    fun extend() {}

    /** Give back whatever was taken over. Called however the interruption ends. */
    fun release(player: Player) {}
}
