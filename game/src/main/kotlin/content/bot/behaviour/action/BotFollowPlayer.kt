package content.bot.behaviour.action

import content.area.wilderness.inMultiCombat
import content.bot.Bot
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotWorld
import content.bot.behaviour.Takeover
import content.entity.combat.Target
import content.entity.combat.dead
import content.entity.combat.target
import world.gregs.voidps.engine.client.update.view.Viewport.Companion.VIEW_RADIUS
import world.gregs.voidps.engine.entity.character.mode.EmptyMode
import world.gregs.voidps.engine.entity.character.mode.Follow
import world.gregs.voidps.engine.entity.character.mode.combat.CombatMovement
import world.gregs.voidps.engine.entity.character.mode.interact.PlayerOnNPCInteract
import world.gregs.voidps.engine.entity.character.npc.NPC
import world.gregs.voidps.engine.entity.character.npc.NPCs
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.network.client.instruction.InteractNPC
import world.gregs.voidps.network.client.instruction.InteractPlayer

/**
 * Walk along with a player who asked the bot to come with them, and weigh in when they fight.
 *
 * Sent as the same interaction a person would click, so the bot follows exactly as a player does.
 * The activity underneath is left on the stack and resumes when this finishes.
 *
 * @param ticks how long this lasts, fighting alongside them included.
 * @param leader the account name of the player being followed, checked against the index every
 * tick: indexes are handed out again once the world has cycled through them, and a following
 * outlives several logins.
 * @param assist join in against whatever they are fighting, where the rules allow it.
 * @param assistTicks how much of the following may be spent fighting.
 * @param retreatAt the share of its life points below which the bot stops helping and looks after
 * itself, since [content.bot.behaviour.Interruption] holds its own activity's eating and praying
 * while it lasts.
 */
class BotFollowPlayer(
    private val targetIndex: Int,
    private val ticks: Int,
    private val leader: String = "",
    private val assist: Boolean = false,
    private val assistTicks: Int = 0,
    private val retreatAt: Double = 0.5,
) : BotAction,
    Takeover {

    private var remaining = ticks

    private var assisted = 0

    /** Asked again while already coming along: start their time over rather than queue a second one. */
    override fun extend() {
        remaining = ticks
        assisted = 0
    }

    /**
     * Following is a mode rather than a step, so it outlives the behaviour that started it: ending
     * the frame leaves the bot pathing after the player until something else replaces the mode,
     * which is why a bot told to stop said so and carried on. The manager calls this however the
     * interruption ends, so no caller has to remember to.
     */
    override fun release(player: Player) {
        release(player, targetIndex)
    }

    override fun start(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState {
        remaining = ticks
        assisted = 0
        if (target() == null || bot.player.options.indexOf(FOLLOW) == -1) {
            return BehaviourState.Failed(content.bot.behaviour.Reason.NoTarget)
        }
        // The click itself can be refused for a tick or two: every interaction handler drops
        // instructions while the player has a delay set, and a bot mid-swing has one most ticks.
        // [update] re-issues it, so being asked to come along in a fight is a wait, not a no.
        follow(bot, world)
        return BehaviourState.Running
    }

    override fun update(bot: Bot, world: BotWorld, frame: BehaviourFrame): BehaviourState? {
        val target = target()
        // Gone, logged out, or walked off further than the bot could have seen them go.
        if (target == null || !target.tile.within(bot.player.tile, GIVE_UP_RADIUS)) {
            release(bot.player, targetIndex)
            return BehaviourState.Success
        }
        // Checked whatever the player they are with is up to, not only while helping them fight.
        // Following holds the activity underneath, eating and all, so until this ends the bot has
        // no other way to look after itself - and being led into trouble is the likelier way in.
        if (hurt(bot.player)) {
            release(bot.player, targetIndex)
            return BehaviourState.Success
        }
        // Spent from the following rather than added to it. Fighting used to stop this clock
        // altogether, so a minute of coming along plus five of helping out ran to six minutes.
        if (--remaining <= 0) {
            release(bot.player, targetIndex)
            return BehaviourState.Success
        }
        val fighting = fighting(bot, target)
        if (fighting != null) {
            assisted++
            // The frame's own timeout is a hard failure, which would throw away the activity
            // underneath along with the following; [remaining] above bounds the whole thing.
            frame.timeout = 0
            attack(bot, world, fighting)
            return BehaviourState.Running
        }
        // Anything else the bot does replaces its mode, so following has to be re-asserted rather
        // than set once and assumed to hold. That includes the end of a fight it joined in on.
        if (bot.player.mode !is Follow) {
            follow(bot, world)
        }
        return BehaviourState.Running
    }

    /**
     * What the player they are with is fighting, when the bot may join in.
     *
     * Both have to be somewhere that allows it: outside a multi-combat area the engine would refuse
     * the attack with "Someone else is fighting that", and a bot repeatedly asking for something it
     * cannot have is worse than a bot that just follows.
     */
    private fun fighting(bot: Bot, target: Player): NPC? {
        if (!assist || assisted >= assistTicks) {
            return null
        }
        val npc = fighting(target) ?: return null
        if (npc.dead || NPCs.indexed(npc.index) !== npc) {
            return null
        }
        if (!bot.player.inMultiCombat || !npc.inMultiCombat) {
            return null
        }
        if (!npc.tile.within(bot.player.tile, GIVE_UP_RADIUS)) {
            return null
        }
        if (option(bot.player, npc) == -1) {
            return null
        }
        // The same check the click itself would go through: slayer requirements, an npc somebody
        // else owns, one that is paused or already gone. Quietly, because the bot is not a player
        // clicking and has nobody to show a refusal to.
        if (!Target.attackable(bot.player, npc, message = false)) {
            return null
        }
        return npc
    }

    /**
     * What a player is fighting.
     *
     * Their interaction is set the moment they click, before any blow is struck, so reading that
     * first is what lets the bot set off with them rather than a few ticks behind.
     */
    private fun fighting(player: Player): NPC? {
        val mode = player.mode
        return when {
            mode is PlayerOnNPCInteract && mode.option == ATTACK -> mode.target
            mode is CombatMovement -> mode.target as? NPC
            else -> player.target as? NPC
        }
    }

    /** Sent once: the engine keeps the bot on its target until one of them stops. */
    private fun attack(bot: Bot, world: BotWorld, npc: NPC) {
        if (bot.player.target === npc) {
            return
        }
        world.execute(bot.player, InteractNPC(npc.index, option(bot.player, npc) + 1))
    }

    private fun option(player: Player, npc: NPC): Int = npc.def(player).options.indexOf(ATTACK)

    private fun hurt(player: Player): Boolean {
        val max = player.levels.getMax(Skill.Constitution)
        if (max <= 0) {
            return false
        }
        return player.levels.get(Skill.Constitution).toDouble() / max < retreatAt
    }

    private fun follow(bot: Bot, world: BotWorld): Boolean {
        val option = bot.player.options.indexOf(FOLLOW)
        if (option == -1) {
            return false
        }
        target() ?: return false
        return world.execute(bot.player, InteractPlayer(targetIndex, option))
    }

    /**
     * The player this is following, if they are still the one at that index.
     *
     * Indexes are handed back out once the world has cycled through them, and a following lasts
     * long enough to outlive a logout, so an index on its own would eventually attach a bot to
     * whoever arrived next.
     */
    private fun target(): Player? {
        val target = Players.indexed(targetIndex) ?: return null
        if (leader.isNotEmpty() && target.accountName != leader) {
            return null
        }
        return target
    }

    override fun toString(): String = "BotFollowPlayer(target=$targetIndex, ticks=$ticks)"

    companion object {
        private const val FOLLOW = "Follow"
        private const val ATTACK = "Attack"

        /** Beyond chat range they are not really being followed any more. */
        private const val GIVE_UP_RADIUS = VIEW_RADIUS

        /**
         * Stop walking after somebody.
         *
         * @param target the player being followed, or null to stop following whoever it is.
         */
        fun release(player: Player, target: Int? = null) {
            val mode = player.mode
            if (mode is Follow && (target == null || mode.target.index == target)) {
                player.mode = EmptyMode
            }
        }
    }
}
