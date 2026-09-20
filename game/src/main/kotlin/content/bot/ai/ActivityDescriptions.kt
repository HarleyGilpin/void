package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import world.gregs.config.Config
import world.gregs.voidps.engine.timedLoad
import java.io.File

/**
 * A player-voiced description of one bot activity.
 *
 * Only [text] is sent to the selection model; [area], [skill] and [chain] exist so the selector and
 * the offline metrics can reason about geography and skill progression without parsing activity ids.
 */
data class ActivityDescription(
    val id: String,
    val text: String,
    val area: String = "any",
    val skill: String = "",
    val chain: String = "",
)

/**
 * One bot personality, stable for the lifetime of a bot.
 *
 * [text] is what the table calls it in prose. Nothing reads it now that activities are chosen from
 * a weight table rather than described to a model, but it is what makes the file readable, and the
 * weights are keyed by [id] beside it.
 */
data class Archetype(
    val id: String,
    val text: String,
    val weight: Int = 1,
    /**
     * What a bot of this sort takes to the exchange: at most six things, one per offer slot, so a
     * bot never has more kinds to list than it has room for and its offers read like one
     * player's rather than a shop's. Nothing listed means this sort never sells.
     */
    val sells: List<String> = emptyList(),
) {
    companion object {
        /** Offer slots on the exchange. */
        const val MAX_SELLS = 6
    }
}

/**
 * Loads the local-only description and archetype tables.
 *
 * Both files are optional; a missing file degrades to generated descriptions and a single archetype,
 * so an incomplete local checkout still runs.
 */
class ActivityDescriptions {
    private val descriptions = mutableMapOf<String, ActivityDescription>()
    private val archetypeList = mutableListOf<Archetype>()

    val archetypes: List<Archetype>
        get() = archetypeList

    fun load(descriptionsPath: String, archetypesPath: String): ActivityDescriptions {
        loadDescriptions(descriptionsPath)
        loadArchetypes(archetypesPath)
        return this
    }

    /**
     * The text sent to the model for [id], or a description generated from the activity id when the
     * table has no entry for it.
     */
    fun text(id: String): String = descriptions[id]?.text ?: generate(id)

    fun area(id: String): String = descriptions[id]?.area ?: "any"

    fun skill(id: String): String = descriptions[id]?.skill ?: ""

    fun chain(id: String): String = descriptions[id]?.chain ?: ""

    operator fun contains(id: String): Boolean = descriptions.containsKey(id)

    /**
     * Log the activities with no hand-written description once, after the activity list is known.
     * Generated text reads like an identifier, which is exactly what a zero-shot model reads worst,
     * so uncovered ids are worth knowing about.
     */
    fun warnUncovered(ids: Set<String>) {
        val uncovered = ids.filter { it !in descriptions }
        if (uncovered.isEmpty()) {
            return
        }
        logger.warn { "No bot activity description for ${uncovered.size} activities, using generated text: ${uncovered.sorted()}" }
    }

    private fun generate(id: String): String = id.replace('_', ' ')

    private fun loadDescriptions(path: String) {
        if (!File(path).exists()) {
            logger.warn { "No bot activity description file at '$path', using generated descriptions." }
            return
        }
        timedLoad("bot activity description") {
            Config.fileReader(path, MAX_TEXT) {
                while (nextSection()) {
                    val id = section()
                    var text = ""
                    var area = "any"
                    var skill = ""
                    var chain = ""
                    while (nextPair()) {
                        when (val key = key()) {
                            "text" -> text = string()
                            "area" -> area = string()
                            "skill" -> skill = string()
                            "chain" -> chain = string()
                            else -> throw IllegalArgumentException("Unexpected key: '$key' ${exception()}")
                        }
                    }
                    require(text.isNotBlank()) { "Bot activity description '$id' has no text." }
                    descriptions[id] = ActivityDescription(id, text, area, skill, chain)
                }
            }
            descriptions.size
        }
    }

    private fun loadArchetypes(path: String) {
        if (!File(path).exists()) {
            logger.warn { "No bot archetype file at '$path', all bots will share one personality." }
            archetypeList.add(default)
            return
        }
        timedLoad("bot archetype") {
            Config.fileReader(path, MAX_TEXT) {
                while (nextSection()) {
                    val id = section()
                    var text = ""
                    var weight = 1
                    val sells = mutableListOf<String>()
                    while (nextPair()) {
                        when (val key = key()) {
                            "text" -> text = string()
                            "weight" -> weight = int()
                            "sells" -> while (nextElement()) {
                                sells.add(string())
                            }
                            else -> throw IllegalArgumentException("Unexpected key: '$key' ${exception()}")
                        }
                    }
                    require(text.isNotBlank()) { "Bot archetype '$id' has no text." }
                    require(sells.size <= Archetype.MAX_SELLS) { "Bot archetype '$id' sells ${sells.size} things; the exchange has ${Archetype.MAX_SELLS} slots." }
                    archetypeList.add(Archetype(id, text, weight, sells))
                }
            }
            archetypeList.size
        }
        if (archetypeList.isEmpty()) {
            archetypeList.add(default)
        }
    }

    private companion object {
        /** Descriptions are prose; the reader's default hundred byte buffer is far too small. */
        private const val MAX_TEXT = 512
        private val logger = InlineLogger("ActivityDescriptions")
        private val default = Archetype("player", "plays without any strong preference between activities")
    }
}
