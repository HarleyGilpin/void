package content.bot.trade

import com.github.michaelbull.logging.InlineLogger
import content.bot.Bot
import content.bot.ai.Archetype
import content.bot.behaviour.activity.BotActivity

/**
 * What bots gather: every item an activity says it produces.
 *
 * This is the whole definition of "a resource" for trading and for the exchange. It is derived
 * from the activity table rather than written down again because the table is the thing that
 * changes: add a fishing spot and the fish it yields is a resource with no second list to update.
 * Tools, runes and kit come from resolvers, which are not activities, so they never qualify - a
 * bot sells its ore, not its pickaxe.
 *
 * One table for the process, like the areas or the resolvers, so an action or a condition can ask
 * without being handed a manager.
 */
object BotResources {
    private val logger = InlineLogger("BotResources")
    private val items = mutableSetOf<String>()

    /** Archetype id to what a bot of that sort takes to the exchange. */
    private val sells = mutableMapOf<String, Set<String>>()

    /** Item ids, unnoted. */
    val ids: Set<String>
        get() = items

    fun load(activities: Collection<BotActivity>): BotResources {
        items.clear()
        for (activity in activities) {
            for (produced in activity.produces) {
                if (!produced.startsWith(ITEM)) {
                    continue
                }
                val id = produced.removePrefix(ITEM)
                // A template's own placeholder, a wildcard over several potions, or coins: none
                // of them is a thing a bot can carry to the exchange.
                if (id.contains('$') || id.contains('*') || id == COINS) {
                    continue
                }
                items.add(id)
            }
        }
        return this
    }

    operator fun contains(id: String): Boolean = id in items

    /**
     * What each sort of bot may sell at the exchange, from the archetype table.
     *
     * Checked against what activities actually produce, so a typo in the table is a line in the
     * log rather than a bot that quietly never sells the thing.
     */
    fun sells(archetypes: Collection<Archetype>) {
        sells.clear()
        for (archetype in archetypes) {
            val unknown = archetype.sells.filter { it !in items }
            if (unknown.isNotEmpty()) {
                logger.warn { "Bot archetype '${archetype.id}' sells $unknown, which no activity produces." }
            }
            sells[archetype.id] = archetype.sells.toSet()
        }
    }

    /** What [bot] may take to the exchange; nothing, for a bot of no particular sort. */
    fun sellable(bot: Bot): Set<String> = sells[bot.archetype] ?: emptySet()

    private const val ITEM = "item:"
    private const val COINS = "coins"
}
