package content.bot.trade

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
    private val items = mutableSetOf<String>()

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

    private const val ITEM = "item:"
    private const val COINS = "coins"
}
