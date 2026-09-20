package content.bot.ai

import content.bot.BotManager
import content.bot.behaviour.Interruption
import content.bot.behaviour.action.BotCloseInterface
import content.bot.behaviour.action.BotFollowPlayer
import content.bot.behaviour.action.BotGoToNearest
import content.bot.behaviour.action.BotInteractObject
import content.bot.behaviour.action.BotTradePlayer
import content.bot.behaviour.action.BotWithdrawResources
import content.bot.behaviour.condition.BotInterfaceOpen
import content.bot.bot
import content.bot.isBot
import content.bot.trade.BotHoldings
import content.bot.trade.BotResources
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.client.update.view.Viewport.Companion.VIEW_RADIUS
import world.gregs.voidps.engine.entity.World
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import java.util.concurrent.ConcurrentHashMap

/**
 * Carries out what a player told bots to do.
 *
 * Deciding happens on an io thread in [BotChatReplies]; everything here is the other half of that,
 * handing the work to the game loop and touching bot state only once it arrives there. Split out so
 * the deciding side can be tested without a world, and so one order can reach any number of bots
 * without asking the model again for each of them.
 */
interface BotOrders {
    /**
     * Activities a player can ask for, id to what they would call it.
     *
     * Built once, since the table cannot change after startup, and sent verbatim as the criteria of
     * every order.
     */
    val activities: Map<String, String>

    /**
     * What a player can ask for, coarsely: a skill to train, or a task with no skill to it, to
     * what they would call it. Asked first, because sixty look-alike activities split the
     * model's reading so finely that "none of these" won by default.
     */
    val kinds: Map<String, String>

    /** The activities of one of [kinds], id to what a player would call it. */
    fun activities(kind: String): Map<String, String>

    /**
     * Put [bots] on the best of [ranked] each of them can actually do, for [ticks].
     *
     * [leader] is who said so, and has to still be standing with a bot when the order lands for
     * that bot to take it.
     */
    fun activity(bots: List<String>, ranked: List<String>, ticks: Int, heard: String, leader: String)

    /** Have [bots] walk after [leader], the player at index [target]. */
    fun follow(bots: List<String>, target: Int, leader: String, heard: String)

    /**
     * Stop bots following [leader], at index [target], whether or not they agreed to.
     *
     * Every one of them, or only [only] when the answer speaks for one bot rather than the room.
     */
    fun stopFollowing(target: Int, leader: String, heard: String, only: String? = null)

    /**
     * Have [bot] sell [item] to [leader], the player at index [target]: fetch it from the bank if
     * that is where it is, then open a trade and take the deal at guide price.
     */
    fun sell(bot: String, target: Int, leader: String, item: String, heard: String)

    /** Have [bot] take what [leader], at index [target], wants to give it - if it is worth having. */
    fun receive(bot: String, target: Int, leader: String, heard: String)

    /**
     * Bots that took up with [leader] and still answer to them.
     *
     * A bot that agreed to come along is that player's for a while: the next thing they say is said
     * to their own group, and having to name each bot again for every instruction would be worse
     * than having no group at all.
     */
    fun led(leader: String): List<String>
}

class GameBotOrders(
    private val manager: BotManager,
    private val descriptions: ActivityDescriptions,
    private val settings: JevSettings,
    /** Resolving a name to a player, so the applying half can be tested without a world. */
    private val find: (String) -> Player? = { Players.findByAccount(it) },
) : BotOrders {

    /**
     * Only ids the description table covers.
     *
     * The rest are the clan wars arena tiers, which exist to be pinned onto purpose-built bots and
     * mean nothing as an answer to "go and do this".
     */
    override val activities: Map<String, String> = manager.activityNames
        .filter { descriptions.contains(it) }
        .sorted()
        .associateWith { descriptions.text(it) }

    /** Activities by skill; one with no skill to it is a kind of its own, under its own words. */
    private val byKind: Map<String, Map<String, String>> = activities.keys
        .groupBy { descriptions.skill(it).ifEmpty { it } }
        .mapValues { (_, ids) -> ids.associateWith { descriptions.text(it) } }

    override val kinds: Map<String, String> = byKind.keys.sorted().associateWith { kind ->
        if (activities.containsKey(kind)) descriptions.text(kind) else "train $kind"
    }

    override fun activities(kind: String): Map<String, String> = byKind[kind].orEmpty()

    /**
     * Who each bot took up with, and when.
     *
     * Two windows over one record. Within the shorter one the bot is still walking after them and
     * can be called off; within the longer one it is still theirs to instruct, which outlives the
     * following itself so that being sent off to do something does not also end the arrangement.
     * Written from io threads.
     */
    private val following = ConcurrentHashMap<String, Followed>()

    private class Followed(val target: Int, val leader: String, val tick: Int)

    override fun led(leader: String): List<String> {
        val now = GameLoop.tick
        return following.entries
            .filter { it.value.leader == leader && now - it.value.tick <= settings.chatLeaderTicks }
            .map { it.key }
    }

    override fun activity(bots: List<String>, ranked: List<String>, ticks: Int, heard: String, leader: String) {
        if (ranked.isEmpty()) {
            return
        }
        for (name in bots) {
            World.queue(command(name)) {
                apply(name, ranked, ticks, heard, leader)
            }
        }
    }

    /**
     * Game thread. Each bot takes the best ranked activity it can do rather than the top one.
     *
     * Bots hearing the same order differ in level, kit and what they have already failed at, and the
     * model was asked once for all of them. Walking the ranking is what turns one answer into an
     * order each of them can follow, without asking again per bot.
     */
    private fun apply(name: String, ranked: List<String>, ticks: Int, heard: String, leader: String) {
        val player = find(name) ?: return
        if (!player.isBot) {
            return
        }
        // Out of earshot by the time the order lands. A bot that came along earlier is on this
        // player's list for ten minutes, and if it has since been sent off to mine somewhere else
        // it should no more hear an instruction than a stranger across the map would.
        val speaker = find(leader)
        if (speaker == null || !speaker.tile.within(player.tile, VIEW_RADIUS)) {
            BotAiLog.orderApplied(name, heard, "", "out_of_range")
            return
        }
        val bot = player.bot
        if (bot.pinned != null) {
            BotAiLog.orderApplied(name, heard, "", "pinned")
            return
        }
        for (id in ranked) {
            if (manager.order(bot, id, ticks)) {
                BotAiLog.orderApplied(name, heard, id, null)
                return
            }
        }
        BotAiLog.orderApplied(name, heard, "", "cannot_do_any")
    }

    override fun follow(bots: List<String>, target: Int, leader: String, heard: String) {
        for (name in bots) {
            // Recorded before queueing, so being told to stop in the moment before the game loop
            // picks this up still stops it.
            following[name] = Followed(target, leader, GameLoop.tick)
            World.queue(command(name)) {
                val follower = find(name)
                if (follower == null || !follower.isBot || !canFollow(follower)) {
                    following.remove(name)
                    return@queue
                }
                BotAiLog.chatFollow(name, heard, target, false)
                // Asked twice, or once by name and again as part of the room: the manager extends
                // the following already running rather than stacking a second one.
                val following = BotFollowPlayer(
                    targetIndex = target,
                    ticks = settings.chatFollowTicks,
                    leader = leader,
                    assist = settings.chatAssist,
                    assistTicks = settings.chatAssistTicks,
                    retreatAt = settings.chatAssistRetreat,
                )
                manager.interrupt(follower.bot, Interruption(FOLLOWING, settings.chatFollowTicks, listOf(following)))
            }
        }
    }

    override fun sell(bot: String, target: Int, leader: String, item: String, heard: String) {
        World.queue(command(bot)) {
            val player = find(bot)
            if (player == null || !player.isBot || !canFollow(player)) {
                BotAiLog.trade(bot, heard, item, "pinned")
                return@queue
            }
            if (item !in BotResources.sellable(player.bot)) {
                BotAiLog.trade(bot, heard, item, "not_for_sale")
                return@queue
            }
            if (BotHoldings.count(player, item) <= 0) {
                BotAiLog.trade(bot, heard, item, "none_left")
                return@queue
            }
            val trade = BotTradePlayer(target, leader, item, settings.chatTradeTicks)
            // Only the walk to the bank when what was asked for is in it; a bot carrying the ore
            // it was just mining trades where it stands.
            val actions = if (BotHoldings.banked(player, item) > 0) {
                listOf(
                    BotGoToNearest("bank"),
                    BotInteractObject("Use-quickly", "bank_booth*", success = BotInterfaceOpen("bank")),
                    BotWithdrawResources(item),
                    BotCloseInterface,
                    trade,
                )
            } else {
                listOf(trade)
            }
            BotAiLog.trade(bot, heard, item, null)
            // The frame's timeout is a hard failure. The trade holds it at zero while it runs, but
            // the walk to the bank before it does not, so the whole is given room for that.
            manager.interrupt(player.bot, Interruption(TRADING, settings.chatTradeTicks * TRIP_ALLOWANCE, actions))
        }
    }

    override fun receive(bot: String, target: Int, leader: String, heard: String) {
        World.queue(command(bot)) {
            val player = find(bot)
            if (player == null || !player.isBot || !canFollow(player)) {
                BotAiLog.trade(bot, heard, "", "pinned")
                return@queue
            }
            BotAiLog.trade(bot, heard, "", null)
            val trade = BotTradePlayer(target, leader, null, settings.chatTradeTicks)
            manager.interrupt(player.bot, Interruption(TRADING, settings.chatTradeTicks * TRIP_ALLOWANCE, listOf(trade)))
        }
    }

    /**
     * A bot holding a fixed role stays in it. Being in a fight is no longer a reason to refuse:
     * [Interruption] is exclusive, so the bot breaks off, comes along, and goes back to it after.
     */
    private fun canFollow(bot: Player): Boolean = bot.bot.pinned == null

    override fun stopFollowing(target: Int, leader: String, heard: String, only: String?) {
        val now = GameLoop.tick
        for ((name, followed) in following) {
            if (only != null && name != only) {
                continue
            }
            // Nothing tells us when an arrangement ends on its own, so records past the longer
            // window are dropped here rather than left to pile up for the session.
            if (now - followed.tick > settings.chatLeaderTicks) {
                following.remove(name)
                continue
            }
            if (followed.leader != leader) {
                continue
            }
            // Being told to leave somebody alone ends the arrangement as well as the walking, so a
            // bot that was sent off earlier stops taking their instructions too.
            following.remove(name)
            if (now - followed.tick > settings.chatFollowTicks) {
                continue
            }
            World.queue(command(name)) {
                val follower = find(name) ?: return@queue
                if (!follower.isBot) {
                    return@queue
                }
                BotAiLog.chatFollow(name, heard, target, true)
                manager.cancel(follower.bot, FOLLOWING)
            }
        }
    }

    private companion object {
        const val FOLLOWING = "follow_player"
        const val TRADING = "trade_player"

        /** How many times the trade's own clock the whole errand may take, bank trip included. */
        const val TRIP_ALLOWANCE = 3

        /**
         * One key for everything aimed at one bot, so a tick's worth of instructions is the last
         * one rather than an arbitrary one.
         *
         * World.queue holds a block per name in a hash map and drains it in whatever order that
         * map iterates, so "come with me" and "leave me alone" said in the same second used to be
         * able to apply the wrong way round - leaving a bot walking after somebody who had told it
         * to stop, and no record left to call it off with.
         */
        fun command(name: String) = "bot_command_$name"
    }
}
