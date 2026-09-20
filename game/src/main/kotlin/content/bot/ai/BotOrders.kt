package content.bot.ai

import content.bot.BotManager
import content.bot.behaviour.Interruption
import content.bot.behaviour.action.BotFollowPlayer
import content.bot.bot
import content.bot.isBot
import world.gregs.voidps.engine.GameLoop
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

    /** Put [bots] on the best of [ranked] each of them can actually do, for [ticks]. */
    fun activity(bots: List<String>, ranked: List<String>, ticks: Int, heard: String)

    /** Have [bots] walk after [leader], the player at index [target]. */
    fun follow(bots: List<String>, target: Int, leader: String, heard: String)

    /**
     * Stop bots following [leader], at index [target], whether or not they agreed to.
     *
     * Every one of them, or only [only] when the answer speaks for one bot rather than the room.
     */
    fun stopFollowing(target: Int, leader: String, heard: String, only: String? = null)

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
    descriptions: ActivityDescriptions,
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

    override fun activity(bots: List<String>, ranked: List<String>, ticks: Int, heard: String) {
        if (ranked.isEmpty()) {
            return
        }
        for (name in bots) {
            // Keyed per bot: World.queue is a map, and one key would mean one bot obeying.
            World.queue("bot_order_$name") {
                apply(name, ranked, ticks, heard)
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
    private fun apply(name: String, ranked: List<String>, ticks: Int, heard: String) {
        val player = find(name) ?: return
        if (!player.isBot) {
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
            World.queue("bot_follow_$name") {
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
                    assist = settings.chatAssist,
                    assistTicks = settings.chatAssistTicks,
                    retreatAt = settings.chatAssistRetreat,
                )
                manager.interrupt(follower.bot, Interruption(FOLLOWING, settings.chatFollowTicks, listOf(following)))
            }
        }
    }

    /**
     * A bot holding a fixed role stays in it. Being in a fight is no longer a reason to refuse:
     * [FollowBehaviour] is exclusive, so the bot breaks off, comes along, and goes back to it after.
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
            World.queue("bot_unfollow_$name") {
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
    }
}
