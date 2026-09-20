package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import content.bot.Bot
import content.bot.behaviour.activity.BotActivity
import content.bot.trade.BotResources
import content.entity.death.weightedSample
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.type.random
import kotlin.math.sqrt

/**
 * Picks what a bot does next from a table of preferences rather than by asking a model.
 *
 * Measured against nineteen hours of the model selector's own decision log, the model guided two
 * percent of assignments, its favourite was gone by the time the plan was used two thirds of the
 * time, and the one thing it reliably produced - a fighter fighting and a skiller gathering - is a
 * table this size. The median choice it was paid to reason about was between three activities.
 *
 * What it replaces is not really random either: the old selector drew once and then repeated
 * itself until something broke, so a bot never changed its mind while it was succeeding. The
 * boredom clock below is the part that reads differently in game.
 */
class WeightedActivitySelector(
    private val descriptions: ActivityDescriptions,
    private val weights: ActivityWeights,
    private val now: () -> Int = { GameLoop.tick },
) : ActivitySelector {

    private val logger = InlineLogger("WeightedActivitySelector")

    private val bots = HashMap<String, BotPreferences>()

    /**
     * Held up against the table, once, while somebody is still reading the log.
     *
     * A misspelled skill in the weight table is silent otherwise: it weighs nothing, the activity
     * it was meant for falls to `other_skills`, and the archetype quietly stops preferring the one
     * thing it was written to prefer.
     */
    override fun loaded(activities: Set<String>) {
        descriptions.warnUncovered(activities)
        BotResources.sells(descriptions.archetypes)
        val skills = activities.mapTo(mutableSetOf()) { descriptions.skill(it) }
        val uncovered = weights.uncovered(skills)
        if (uncovered.isNotEmpty()) {
            logger.warn { "No bot archetype mentions ${uncovered.sorted()}; activities training them are as likely as anything else." }
        }
    }

    private class BotPreferences(val archetype: Archetype) {
        var started = 0
        var stickTicks = 0
        var current = ""
        val recent = ArrayDeque<String>()

        fun remember(id: String) {
            if (recent.size >= RECENT) {
                recent.removeFirst()
            }
            recent.addLast(id)
        }
    }

    override fun added(bot: Bot) {
        // A sort the spawn chose is kept: the essence miners are made, not rolled.
        val preset = descriptions.archetypes.firstOrNull { it.id == bot.archetype }
        val preferences = BotPreferences(preset ?: archetype())
        bots[bot.player.accountName] = preferences
        bot.archetype = preferences.archetype.id
    }

    override fun removed(bot: Bot) {
        bots.remove(bot.player.accountName)
    }

    /** The personality is drawn here rather than described to anything, and lasts the session. */
    private fun archetype(): Archetype {
        val all = descriptions.archetypes
        if (all.isEmpty()) {
            return Archetype("player", "plays without any strong preference between activities")
        }
        return weightedSample(all.map { it to it.weight }) ?: all.first()
    }

    override fun select(bot: Bot, candidates: List<BotActivity>, previous: BotActivity?): BotActivity? {
        val preferences = bots.getOrPut(bot.player.accountName) { BotPreferences(archetype()) }
        bot.archetype = preferences.archetype.id
        val current = now()
        // Still interested in what it was doing.
        if (previous != null && previous.id == preferences.current && current - preferences.started < preferences.stickTicks) {
            return previous
        }
        // No fall through to a uniform draw. `other_skills = 0` is the one way of saying "not
        // this sort of player", and picking uniformly over everything when it ruled everything out
        // was the exact opposite of what the table said. The bot keeps what it had, or the manager
        // falls back for it.
        val chosen = choose(bot.player.accountName, preferences, candidates, previous) ?: previous ?: return null
        if (chosen.id != preferences.current) {
            if (preferences.current.isNotEmpty()) {
                preferences.remember(preferences.current)
            }
            preferences.current = chosen.id
        }
        // Wound again on every fresh choice, including one that lands on the same activity.
        // Only winding it when the activity changed left a bot that re-picked what it was already
        // doing with an expired clock, and it then re-drew every time its stack emptied - seconds
        // apart - until an unlucky draw took it somewhere else.
        preferences.started = current
        preferences.stickTicks = nextStick(preferences.archetype)
        return chosen
    }

    private fun choose(name: String, preferences: BotPreferences, candidates: List<BotActivity>, previous: BotActivity?): BotActivity? {
        if (candidates.isEmpty()) {
            return null
        }
        val here = descriptions.area(preferences.current)
        val next = if (previous == null) "" else descriptions.chain(previous.id)
        val scores = ArrayList<Pair<BotActivity, Double>>(candidates.size)
        var total = 0.0
        for (candidate in candidates) {
            val weight = weight(preferences, candidate, here, next, previous)
            if (weight <= 0.0) {
                continue
            }
            scores.add(candidate to weight)
            total += weight
        }
        if (scores.isEmpty() || total <= 0.0) {
            return null
        }
        val chosen = weightedSample(scores) ?: return null
        BotAiLog.selection(
            bot = name,
            archetype = preferences.archetype.id,
            previous = previous?.id ?: "",
            chosen = chosen.id,
            considered = scores.map { it.first.id to it.second / total }.sortedByDescending { it.second },
            stickTicks = preferences.stickTicks,
            candidates = candidates.size,
        )
        return chosen
    }

    /**
     * Everything that makes one activity likelier than another, multiplied together.
     *
     * Each part is a number a person can argue with in the table, which is the point of doing this
     * without a model: when a bot does something odd, the reason is a line you can read.
     */
    private fun weight(preferences: BotPreferences, candidate: BotActivity, here: String, next: String, previous: BotActivity?): Double {
        val archetype = weights.of(preferences.archetype.id)
        var weight = archetype.weight(candidate.id, descriptions.skill(candidate.id))
        val area = descriptions.area(candidate.id)
        if (here.isNotEmpty() && area != "any" && area == here) {
            weight *= weights.sameArea
        }
        if (next.isNotEmpty() && candidate.id == next) {
            weight *= weights.chained
        }
        if (previous != null && candidate.id == previous.id) {
            weight *= weights.repeat
        }
        if (candidate.id in preferences.recent) {
            weight *= weights.recent
        }
        // A activity that holds eight bots is a busier place than one that holds one, but not
        // eight times busier.
        return weight * sqrt(candidate.capacity.toDouble())
    }

    /** Somewhere between the shortest and longest this sort of player sticks at something. */
    private fun nextStick(archetype: Archetype): Int {
        val range = weights.of(archetype.id)
        if (range.maxStickTicks <= range.minStickTicks) {
            return range.minStickTicks
        }
        return random.nextInt(range.minStickTicks, range.maxStickTicks)
    }

    private companion object {
        /** How many activities back a bot remembers, for damping repeats. */
        private const val RECENT = 4
    }
}
