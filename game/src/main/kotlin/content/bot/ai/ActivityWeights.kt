package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import world.gregs.config.Config
import world.gregs.voidps.engine.timedLoad
import world.gregs.voidps.engine.timer.toTicks
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * How much one sort of player likes each skill, and how long they stay with one thing.
 *
 * Weights are percentages so the file needs no decimals: 300 means three times as likely as a skill
 * the table does not mention, matching the way the model settings already read fractions. Zero
 * means never, and `other_skills = 0` therefore means an archetype that will only ever do the
 * skills it names - a bot with nothing else left idles rather than falling back to anything.
 */
class ArchetypeWeights(
    val id: String,
    private val skills: Map<String, Int>,
    val minStickTicks: Int,
    val maxStickTicks: Int,
    private val other: Int,
) {
    fun skill(skill: String): Double = (skills[skill.lowercase()] ?: other) / 100.0

    /**
     * The weight of one activity: an entry under its own id, else the entry for its skill, else
     * [other]. Naming activities is how a sort made for one thing is kept to it - an essence
     * miner has the levels for coal, and must not go and mine it.
     */
    fun weight(activity: String, skill: String): Double = (skills[activity.lowercase()] ?: skills[skill.lowercase()] ?: other) / 100.0

    val mentions: Set<String>
        get() = skills.keys
}

/**
 * The table behind [WeightedActivitySelector].
 *
 * Optional, like the other local bot tables. Without it there is nothing to weigh activities by, and
 * the factory keeps the plain random selector rather than inventing preferences of its own.
 */
class ActivityWeights {
    private val archetypes = mutableMapOf<String, ArchetypeWeights>()

    var sameArea: Double = 1.0
        private set
    var chained: Double = 1.0
        private set
    var repeat: Double = 1.0
        private set
    var recent: Double = 1.0
        private set

    val isEmpty: Boolean
        get() = archetypes.isEmpty()

    /** Falls back to no preference at all, so an archetype missing from the file still plays. */
    fun of(archetype: String): ArchetypeWeights = archetypes[archetype] ?: NEUTRAL

    /** Skills no archetype mentions, so a gap in the table is visible rather than silent. */
    fun uncovered(skills: Set<String>): Set<String> {
        val known = archetypes.values.flatMapTo(mutableSetOf()) { it.mentions }
        return skills.filterTo(mutableSetOf()) { it.isNotEmpty() && it.lowercase() !in known }
    }

    fun load(path: String): ActivityWeights {
        if (!File(path).exists()) {
            logger.warn { "No bot activity weight table at '$path'; bots will pick without preference." }
            return this
        }
        timedLoad("bot activity weight") {
            Config.fileReader(path) {
                while (nextSection()) {
                    val id = section()
                    if (id == FACTORS) {
                        while (nextPair()) {
                            when (val key = key()) {
                                "same_area" -> sameArea = int() / 100.0
                                "chain" -> chained = int() / 100.0
                                "repeat" -> repeat = int() / 100.0
                                "recent" -> recent = int() / 100.0
                                else -> throw IllegalArgumentException("Unexpected factor: '$key' ${exception()}")
                            }
                        }
                        continue
                    }
                    val skills = mutableMapOf<String, Int>()
                    var shortest = DEFAULT_STICK
                    var longest = DEFAULT_STICK
                    var other = DEFAULT_WEIGHT
                    while (nextPair()) {
                        when (val key = key()) {
                            STICK -> {
                                val minutes = mutableListOf<Int>()
                                while (nextElement()) {
                                    minutes.add(int())
                                }
                                require(minutes.size == 2) { "'$id' $STICK wants a shortest and a longest, e.g. [5, 25]." }
                                shortest = minutes[0]
                                longest = minutes[1]
                            }
                            OTHER -> other = int()
                            // Everything else is a skill name. Skills come from the description
                            // table and change with the activities, so naming them here as well
                            // would be one more thing to keep in step.
                            else -> skills[key.lowercase()] = int()
                        }
                    }
                    require(longest >= shortest) { "'$id' $STICK is the wrong way round." }
                    archetypes[id] = ArchetypeWeights(id, skills, ticks(shortest), ticks(longest), other)
                }
            }
            archetypes.size
        }
        return this
    }

    private companion object {
        private val logger = InlineLogger("ActivityWeights")
        private const val FACTORS = "factors"
        private const val STICK = "stick_minutes"
        private const val OTHER = "other_skills"
        private const val DEFAULT_WEIGHT = 100
        private const val DEFAULT_STICK = 15

        private fun ticks(minutes: Int) = TimeUnit.MINUTES.toTicks(minutes)

        private val NEUTRAL = ArchetypeWeights("player", emptyMap(), ticks(DEFAULT_STICK), ticks(DEFAULT_STICK), DEFAULT_WEIGHT)
    }
}
