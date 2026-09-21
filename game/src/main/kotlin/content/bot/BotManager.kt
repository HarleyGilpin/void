package content.bot

import com.github.michaelbull.logging.InlineLogger
import content.bot.ai.ActivitySelector
import content.bot.ai.BotAiLog
import content.bot.ai.RandomActivitySelector
import content.bot.behaviour.Behaviour
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.BotGameWorld
import content.bot.behaviour.BotWorld
import content.bot.behaviour.HardReason
import content.bot.behaviour.Interruption
import content.bot.behaviour.Reason
import content.bot.behaviour.Takeover
import content.bot.behaviour.action.BotWait
import content.bot.behaviour.activity.ActivitySlots
import content.bot.behaviour.activity.BotActivity
import content.bot.behaviour.condition.BotInArea
import content.bot.behaviour.condition.Condition
import content.bot.behaviour.loadBehaviours
import content.bot.behaviour.perception.BotCombatContext
import content.bot.behaviour.setup.DynamicResolvers
import content.bot.behaviour.setup.Resolver
import content.bot.trade.BotResources
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.data.ConfigFiles
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.event.AuditLog
import world.gregs.voidps.engine.timer.toTicks
import java.util.concurrent.TimeUnit
import kotlin.collections.filter

/**
 * Manages [Bot] behaviour execution and activity scheduling
 * - Assigns [activities] to idle bots when possible.
 * - Advances the current [BehaviourFrame].
 * - Resolves unmet [BotActivity.setup] requirements.
 * - Handles activity completion, failure, and slot allocation.
 */
class BotManager(
    private val activities: MutableMap<String, BotActivity> = mutableMapOf(),
    val resolvers: MutableMap<String, MutableList<Resolver>> = mutableMapOf(),
    private val groups: MutableMap<String, MutableList<String>> = mutableMapOf(),
    private val world: BotWorld = BotGameWorld(),
    private val selector: ActivitySelector = RandomActivitySelector(),
) : Runnable {
    internal val slots = ActivitySlots()
    val bots = mutableListOf<Bot>()

    /** Reused between decisions to keep [assignRandom] allocation-free. */
    private val candidates = ArrayList<BotActivity>(64)
    private val logger = InlineLogger("BotManager")

    val activityNames: Set<String>
        get() = activities.keys

    fun activity(id: String): BotActivity? = activities[id]

    fun load(files: ConfigFiles): BotManager {
        loadBehaviours(files, activities, resolvers)
        reloadGroups()
        BotResources.load(activities.values)
        selector.loaded(activities.keys)
        return this
    }

    internal fun reloadGroups() {
        groups.clear()
        // Group activities by requirement types
        var total = 0
        for (activity in activities.values) {
            for (req in activity.requires) {
                for (key in req.events()) {
                    groups.getOrPut(key) { mutableListOf() }.add(activity.id)
                }
            }
            total += activity.capacity
        }
        logger.info { "Total bot activity capacity: $total" }
    }

    fun add(bot: Bot) {
        bots.add(bot)
        // Update all available activities
        bot.available.clear()
        for (activity in activities.values) {
            if (activity.requires.any { !it.check(bot.player) }) {
                continue
            }
            bot.available.add(activity.id)
        }
        selector.added(bot)
    }

    fun remove(bot: Bot): Boolean {
        if (bots.remove(bot)) {
            stop(bot)
            selector.removed(bot)
            return true
        }
        return false
    }

    override fun run() {
        BotAiLog.tick()
        selector.tick()
        BotMetrics.beginRun()
        for (bot in bots) {
            if (BotMetrics.measuring) {
                val start = System.nanoTime()
                tick(bot)
                BotMetrics.recordBotTick(System.nanoTime() - start)
            } else {
                tick(bot)
            }
        }
        BotMetrics.endRun(bots.size)
    }

    fun tick(bot: Bot) {
        try {
            if (bot.noTask()) {
                assignRandom(bot)
                return
            }
            updateCombatContext(bot)
            runReactive(bot)
            execute(bot)
        } catch (exception: Exception) {
            logger.error(exception) { "Error in bot '${bot.player.accountName}' tick ${bot.frames.map { it.behaviour.id }}." }
        }
    }

    private fun runReactive(bot: Bot) {
        val rootFrame = bot.frames.firstOrNull() ?: return
        val reactive = rootFrame.behaviour.reactive
        if (reactive.isEmpty()) return
        // While the bot is doing something it was told to do, its own activity is held - all of it
        // except staying alive. Holding that too is what made a following bot unable to eat.
        val held = interrupted(bot)
        for (action in reactive) {
            if (held && !action.survival) {
                continue
            }
            try {
                action.update(bot, world, rootFrame)
            } catch (exception: Exception) {
                logger.error(exception) { "Reactive action failed for bot '${bot.player.accountName}' activity=${rootFrame.behaviour.id} action=$action." }
            }
        }
    }

    /** Something the bot was told to do is on the stack, holding what is underneath. */
    private fun interrupted(bot: Bot): Boolean = bot.interrupted

    /**
     * Make [bot] do [interruption] instead of what it is doing, or keep it doing it.
     *
     * Asking twice extends the one already running rather than stacking a second: each one holds
     * the activity underneath and gives back the mode as it ends, so a pile of them leaves a bot
     * starting and stopping on the spot. Both clocks are reset, because the frame's own timeout is
     * a hard failure that would throw away the activity underneath along with the interruption.
     */
    fun interrupt(bot: Bot, interruption: Interruption): Boolean {
        // A frame that has already returned and is only waiting to be popped is not something to
        // extend: extending it kept the record saying the bot was coming along while nothing was
        // pushed, and the bot carried on with its activity.
        val running = bot.frames.firstOrNull { it.behaviour.id == interruption.id && !it.finished }
        if (running != null) {
            running.timeout = 0
            for (action in running.behaviour.actions) {
                (action as? Takeover)?.extend()
            }
            return false
        }
        bot.queue(BehaviourFrame(interruption))
        return true
    }

    /**
     * End the interruption [id] now.
     *
     * Marked done rather than cancelled, because cancelling is a hard failure and would throw away
     * the activity underneath along with it. What it took over is given back here and not a tick
     * later when the frame pops: being told to stop and taking one more step first is precisely
     * what being told to stop means not to do.
     */
    fun cancel(bot: Bot, id: String) {
        for (frame in bot.frames) {
            if (frame.behaviour.id != id || frame.finished) {
                continue
            }
            // Finished rather than marked done: an interruption with more than one action would
            // read a bare [BehaviourState.Success] as "that step is over" and start the next one,
            // so being called off halfway through would carry on into the step after it.
            frame.finish()
            ended(bot, frame.behaviour)
        }
    }

    /**
     * A behaviour is off the stack, however it got there.
     *
     * Everything an interruption took over is given back here, in one place, rather than at each
     * of the several points a frame can end - which is where the bot that kept walking after being
     * told to stop came from. Safe to call twice: giving back what you no longer hold does nothing.
     */
    private fun ended(bot: Bot, behaviour: Behaviour) {
        for (action in behaviour.actions) {
            (action as? Takeover)?.release(bot.player)
        }
    }

    /**
     * Kept up to date while the bot is interrupted as well.
     *
     * The reactives that keep a bot alive still run while it does as it was told, and they read
     * this. Without it [content.bot.behaviour.condition.BotAttackerStyle] reads no attacker, and
     * the prayer reactive takes that as "should be off" and switches protection prayers off in the
     * middle of the fight the carve-out exists to survive.
     */
    private fun updateCombatContext(bot: Bot) {
        val activity = bot.frames.firstOrNull()?.behaviour
        if (activity != null && activity.reactive.isNotEmpty()) {
            bot.combatContext = BotCombatContext(bot)
        } else if (bot.combatContext != null) {
            bot.combatContext = null
        }
    }

    /**
     * Assign activity [id] to [bot]
     * Useful for debugging
     */
    fun assign(bot: Bot, id: String): Boolean {
        val activity = activities[id] ?: return false
        assign(bot, activity)
        return true
    }

    /**
     * Do [id] now, ahead of the selector, for the next [ticks].
     *
     * Whatever the bot was doing is dropped rather than failed, so it stays choosable afterwards. The
     * order is honoured every time the bot needs something to do until it expires, so a player who
     * says "go mine" gets a bot that mines rather than one that mines once.
     *
     * @return false when the bot cannot: no such activity, no free slot, or requirements unmet.
     */
    fun order(bot: Bot, id: String, ticks: Int): Boolean {
        // A bot holding a fixed role is not free to be sent anywhere: without this '::bot_order
        // all' tore down every clan wars bot, and reported that it had ordered them.
        if (bot.pinned != null) {
            return false
        }
        val activity = activities[id] ?: return false
        // A player asking for something the bot gave up on earlier outranks that failure.
        val blocked = bot.blocked.remove(id)
        if (!hasRequirements(bot, activity)) {
            if (blocked) {
                bot.blocked.add(id)
            }
            return false
        }
        bot.ordered = id
        bot.orderedUntil = GameLoop.tick + ticks
        AuditLog.event(bot, "ordered", id, ticks)
        interrupt(bot)
        return true
    }

    /**
     * Drop everything the bot is doing without retiring any of it.
     *
     * Not [Bot.stop], which fails the frame with a [HardReason] and blacklists the activity, and not
     * bare [stop]: [start] blocks an activity's own id while it runs and only completion clears it,
     * so stopping mid-run would retire that activity for the rest of the bot's session.
     */
    private fun interrupt(bot: Bot) {
        for (frame in bot.frames) {
            val behaviour = frame.behaviour
            if (behaviour is BotActivity) {
                slots.release(behaviour)
            }
            bot.blocked.remove(behaviour.id)
            ended(bot, behaviour)
        }
        bot.reset()
    }

    /**
     * Assign an activity to the [bot] via the configured [selector].
     */
    private fun assignRandom(bot: Bot) {
        val pinned = bot.pinned
        if (pinned != null) {
            bot.evaluate.clear()
            val pinnedActivity = activities[pinned]
            if (pinnedActivity != null && hasRequirements(bot, pinnedActivity)) {
                assign(bot, pinnedActivity)
            } else {
                assign(bot, activityFallback(bot))
            }
            return
        }
        expireBlocks(bot)
        if (bot.evaluate.isNotEmpty()) {
            updateAvailable(bot)
        }
        val ordered = orderedActivity(bot)
        if (ordered != null) {
            assign(bot, ordered)
            return
        }
        if (bot.player["debug", false]) {
            logger.trace { "Picking new activity from ${bot.available} for bot ${bot.player.accountName}." }
        }
        candidates.clear()
        for (id in bot.available) {
            val available = activities[id] ?: continue
            if (!hasRequirements(bot, available)) {
                continue
            }
            candidates.add(available)
        }
        var activity = selector.select(bot, candidates, bot.previous?.takeIf { hasRequirements(bot, it) })
        if (activity == null) {
            if (bot.player["debug", false]) {
                logger.debug { "No activities with requirements met for bot: ${bot.player.accountName}." }
                debugActivities(bot)
            }
            activity = activityFallback(bot)
        }
        assign(bot, activity)
    }

    /**
     * Give back the activities this bot gave up on long enough ago.
     *
     * Swept here rather than on a clock, because this is the only place a block is read for: a bot
     * with nothing to do is exactly when it is worth asking whether something is still impossible.
     * The cost of being wrong is one failed attempt per bot per `bots.blockedMinutes`; the cost of
     * never asking is a bot that idles for the rest of the session because it was a level short an
     * hour ago.
     */
    private fun expireBlocks(bot: Bot) {
        if (bot.blockedUntil.isEmpty()) {
            return
        }
        val now = GameLoop.tick
        val iterator = bot.blockedUntil.entries.iterator()
        while (iterator.hasNext()) {
            val (id, until) = iterator.next()
            if (now < until) {
                continue
            }
            iterator.remove()
            bot.blocked.remove(id)
            AuditLog.event(bot, "unblocked", id)
        }
    }

    /** Retired for a while rather than for the session. Activities only; see [Bot.blockedUntil]. */
    private fun block(bot: Bot, id: String) {
        bot.blocked.add(id)
        bot.blockedUntil[id] = GameLoop.tick + blockTicks
    }

    /**
     * What a player told this bot to do, while that still holds.
     *
     * Cleared as soon as it expires or stops being possible, so an order that hard-fails is dropped
     * rather than retried until it runs out.
     */
    private fun orderedActivity(bot: Bot): BotActivity? {
        val ordered = bot.ordered ?: return null
        val activity = activities[ordered]
        if (GameLoop.tick < bot.orderedUntil && hasRequirements(bot, activity)) {
            return activity
        }
        bot.ordered = null
        return null
    }

    /**
     * When no available activity is found either idle or spawn requirements for a bot
     */
    private fun activityFallback(bot: Bot): BotActivity {
        if (bot.pinned != null || !bot.wanders) {
            return idle
        }
        if (!Settings["bots.spawnRequirements", false] || bot.player.networked) {
            return idle
        }
        for (activity in activities.values) {
            if (!activity.fallback || !slots.hasFree(activity)) {
                continue
            }
            for (requirement in activity.requires) {
                Condition.grant(bot.player, requirement)
            }
            for (requirement in activity.setup) {
                Condition.grant(bot.player, requirement)
            }
            if (hasRequirements(bot, activity)) {
                return activity
            }
        }
        return idle
    }

    /**
     * Remove invalid activities, check for new valid activities based on recent state changes ready to [Bot.evaluate].
     */
    internal fun updateAvailable(bot: Bot) {
        // Remove activities which are no longer available
        val iterator = bot.available.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            val activity = activities[id] ?: continue
            if (activity.requires.any { !it.check(bot.player) }) {
                iterator.remove()
            }
        }
        // Permanent groups to always re-evaluate (often no way to listen for changes)
        for (group in setOf("clock", "tile", "mode", "queue", "timer", "object")) {
            makeAvailable(bot, group)
        }
        // Add activities which have become available
        for (group in bot.evaluate) {
            makeAvailable(bot, group)
        }
        bot.evaluate.clear()
    }

    private fun makeAvailable(bot: Bot, group: String) {
        for (id in groups[group] ?: return) {
            val activity = activities[id] ?: continue
            if (activity.requires.any { !it.check(bot.player) }) {
                continue
            }
            bot.available.add(activity.id)
        }
    }

    /** How long an activity a bot gave up on stays given up on. */
    private val blockTicks = TimeUnit.MINUTES.toTicks(Settings["bots.blockedMinutes", 30])

    private val idle = BotActivity("idle", 2048, timeout = TimeUnit.HOURS.toTicks(1), actions = listOf(BotWait(TimeUnit.SECONDS.toTicks(30))))

    private fun hasRequirements(bot: Bot, activity: BotActivity?): Boolean = activity != null && slots.hasFree(activity) && !bot.blocked.contains(activity.id) && activity.requires.all { it.check(bot.player) }

    private fun assign(bot: Bot, activity: BotActivity) {
        AuditLog.event(bot, "assigned", activity.id)
        if (bot.player["debug", false]) {
            logger.info { "Assigned task '${activity.id}' to bot '${bot.player.accountName}'." }
        }
        slots.occupy(activity)
        bot.previous = activity
        bot.queue(BehaviourFrame(activity))
    }

    /**
     * Check and update [bot]'s current activity and action state
     */
    private fun execute(bot: Bot) {
        val frame = bot.frame()
        when (val state = frame.state) {
            BehaviourState.Running -> frame.update(bot, world)
            BehaviourState.Pending -> start(bot, frame)
            BehaviourState.Success -> nextAction(bot, frame)
            is BehaviourState.Failed -> handleFail(bot, frame, state)
            is BehaviourState.Wait -> {
                val behaviour = frame.behaviour
                if (bot.player["debug", false]) {
                    logger.trace { "Bot wait: ${behaviour.id} state: ${frame.state} action: ${frame.action()}." }
                    bot["previous_state"] = frame.state
                }
                if (--state.ticks <= 0) {
                    frame.state = state.next
                }
            }
        }
    }

    /**
     * Check [bot] has requirements to start the current activity
     * Find [resolvers] if activity has set up [Condition]s
     */
    private fun start(bot: Bot, frame: BehaviourFrame) {
        val behaviour = frame.behaviour
        for (requirement in behaviour.requires) {
            if (requirement.check(bot.player)) {
                continue
            }
            frame.fail(Reason.Requirement(requirement))
            return
        }
        val debug = bot.player["debug", false]
        for (requirement in behaviour.setup) {
            if (requirement.check(bot.player)) {
                continue
            }
            if (bot.pinned == behaviour.id && requirement !is BotInArea) {
                continue
            }
            frame.blocked.removeAll(DynamicResolvers.ids())
            val resolvers = buildList {
                DynamicResolvers.resolver(bot.player, requirement)?.also { add(it) }
                requirement.keys()
                    .flatMap { resolvers[it].orEmpty() }
                    .forEach(::add)
            }
            val resolver = resolvers
                .filter { !frame.blocked.contains(it.id) && it.requires.none { fact -> !fact.check(bot.player) } }
                .minByOrNull { it.weight }
            if (resolver == null) {
                if (debug) {
                    debugResolvers(behaviour, requirement, resolvers, frame, bot)
                }
                frame.fail(Reason.Requirement(requirement)) // No way to resolve
                return
            }
            // Attempt resolution
            AuditLog.event(bot, "start_resolver", resolver.id, behaviour.id)
            if (debug) {
                logger.info { "Starting ${resolver.id} for ${behaviour.id} requirement: $requirement." }
            }
            frame.blocked.add(resolver.id)
            val resolverFrame = BehaviourFrame(resolver)
            bot.queue(resolverFrame)
            return
        }
        AuditLog.event(bot, "start_activity", behaviour.id)
        if (debug) {
            logger.info { "Starting activity: ${behaviour.id}." }
        }
        bot.blocked.add(behaviour.id)
        frame.start(bot, world)
    }

    /**
     * Move onto the next action in a behaviour or remove the behaviour from the stack if it is completed
     */
    private fun nextAction(bot: Bot, frame: BehaviourFrame) {
        val debug = bot.player["debug", false]
        if (frame.next()) {
            if (debug) {
                logger.debug { "Next action: ${frame.action()} for ${frame.behaviour.id}." }
            }
            frame.start(bot, world)
            return
        }
        val behaviour = frame.behaviour
        if (debug) {
            logger.debug { "Completed action: ${frame.action()} for ${behaviour.id}." }
        }
        AuditLog.event(bot, "completed", frame.behaviour.id)
        bot.frames.pop()
        ended(bot, behaviour)
        if (!bot.noTask()) {
            bot.frame().blocked.remove(behaviour.id)
            resume(bot, behaviour)
        }
        // Every behaviour blocks its own id while it runs, so every behaviour clears it again.
        // Leaving that to activities alone left a bot's blocked set holding the id of every
        // resolver and every interruption it had ever finished, with nothing to take them out.
        bot.blocked.remove(behaviour.id)
        if (behaviour is BotActivity) {
            slots.release(behaviour)
        }
    }

    /**
     * Stop the current activity or remove the current resolver
     */
    private fun handleFail(bot: Bot, frame: BehaviourFrame, state: BehaviourState.Failed) {
        val behaviour = frame.behaviour
        val action = frame.action()
        if (bot.player["debug", false]) {
            logger.warn { "Failed ${behaviour.id} action=${action::class.simpleName}, reason=${state.reason}, bot=${bot.player.accountName}." }
        }
        // With where it was: a walk that fails names its leg, and the leg is only findable from a tile.
        AuditLog.event(bot, "failed", behaviour.id, state.reason, frame.index, action::class.simpleName, bot.player.tile)
        val hard = state.reason is HardReason
        // Nothing is unblocked anywhere below. A behaviour that failed is one not to try again:
        // that is the activity blacklist, and it is also how a navigation shortcut that did not
        // work stops being offered as a way out, since NavigationGraph reads the same set.
        if (hard && behaviour !is BotActivity) {
            unreachable(bot, state.reason)
        }
        if (hard) {
            stop(bot)
        } else {
            bot.frames.pop()
            ended(bot, behaviour)
            if (!bot.noTask()) {
                resume(bot, behaviour)
            }
        }
        if (behaviour is BotActivity) {
            val pinnedSoft = bot.pinned == behaviour.id && state.reason !is Reason.Cancelled
            if (!pinnedSoft) {
                block(bot, behaviour.id)
            } else {
                bot.blocked.remove(behaviour.id)
            }
            // A hard failure went through stop(), which already released every slot on the stack.
            // Releasing again here floors an activity's occupancy at zero and lets extra bots in.
            if (!hard) {
                slots.release(behaviour)
            }
        }
    }

    /**
     * A setup step the bot cannot finish makes the activity that wanted it impossible from here.
     *
     * Requirements are re-checked on every pick, but setup is not: it is only tried once the
     * activity starts. So without this the manager hands back the same activity, which asks for the
     * same resolver, which fails the same way, and the bot spends the session doing that on the
     * spot. Blocking it is what a failed activity already does, and it moves on to something else.
     */
    private fun unreachable(bot: Bot, reason: Reason) {
        val activity = bot.frames.lastOrNull { it.behaviour is BotActivity }?.behaviour ?: return
        AuditLog.event(bot, "unreachable", activity.id, reason)
        block(bot, activity.id)
    }

    /**
     * Pick the interrupted behaviour back up.
     *
     * An [Behaviour.exclusive] behaviour paused what was underneath it, and whatever that was in the
     * middle of is long gone: the walk was replaced, the interaction answered somebody else, the
     * mode was taken over. Left Running it would wait for a reply that is never coming until the
     * timeout kills it, which is what standing still looks like. Starting its current step again
     * re-issues that request instead.
     */
    private fun resume(bot: Bot, ended: Behaviour) {
        if (!ended.exclusive) {
            return
        }
        val frame = bot.frame()
        if (frame.state !is BehaviourState.Running && frame.state !is BehaviourState.Wait) {
            return
        }
        // The step again, not the behaviour again. Going back through [start] would re-check
        // `requires`, and a failed requirement is a hard failure that retires the activity for the
        // session - which for the several activities whose requirement is the thing they consume
        // (bury_bones wants 28 bones and buries them) means being followed once costs a bot that
        // activity for good.
        frame.start(bot, world)
    }

    /**
     * Remove all behaviours and free up activity slots
     */
    fun stop(bot: Bot) {
        for (frame in bot.frames) {
            val behaviour = frame.behaviour
            if (behaviour is BotActivity) {
                slots.release(behaviour)
            }
            // Blocks are left where they are: everything on the stack is being torn down by a
            // hard failure, and not trying the thing that failed again is the point of them.
            ended(bot, behaviour)
        }
        bot.reset()
    }

    private fun debugResolvers(behaviour: Behaviour, requirement: Condition, resolvers: List<Resolver>, frame: BehaviourFrame, bot: Bot) {
        logger.warn { "No resolver found for keys=${requirement.keys()} id=${behaviour.id}, requirement=$requirement." }
        for (resolver in resolvers) {
            if (frame.blocked.contains(resolver.id)) {
                logger.debug { "Resolver ${resolver.id} - Blocked by frame behaviour: ${frame.behaviour.id}." }
                break
            }
            for (requirement in resolver.requires) {
                if (!requirement.check(bot.player)) {
                    logger.debug { "Resolver ${resolver.id} - Failed requirement: $requirement." }
                    return
                }
            }
            logger.debug { "Resolver ${resolver.id} - Available." }
        }
    }

    private fun debugActivities(bot: Bot) {
        logger.info { "Failed to find activity for bot ${bot.player.accountName}." }
        for (id in bot.available) {
            val activity = activities[id] ?: continue
            if (!slots.hasFree(activity)) {
                logger.trace { "Activity: $id - No available slots." }
            } else if (bot.blocked.contains(activity.id)) {
                logger.trace { "Activity: $id - Blocked." }
            } else {
                for (requirement in activity.requires) {
                    if (!requirement.check(bot.player)) {
                        logger.trace { "Activity: $id - Failed requirement: $requirement" }
                        break
                    }
                }
            }
        }
    }
}
