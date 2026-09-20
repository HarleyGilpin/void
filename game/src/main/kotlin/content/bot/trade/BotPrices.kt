package content.bot.trade

import content.social.trade.exchange.history.ExchangeHistory
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import kotlin.math.ceil

/**
 * What a bot thinks things are worth.
 *
 * One source: the exchange's guide price, which is the price history where there is any and the
 * item's own value where there is not. Bots never hold an opinion of their own, so a player who
 * checks the exchange sees the same number the bot is judging their offer against.
 *
 * @param guide the guide price of an item id, in coins; zero or less means it has none.
 * @param markup the percentage over guide a bot lists at on the exchange, so that a bot is never
 * the cheapest seller and only fills when there is nobody else to buy from.
 */
class BotPrices(
    private val guide: (String) -> Int,
    private val markup: Int = Settings["bots.trade.markupPercent", DEFAULT_MARKUP],
) {
    constructor(history: ExchangeHistory) : this(history::marketPrice)

    /**
     * The guide price of [id], or null for anything a bot should not put a price on: something
     * untradeable, or something with no value even the item table can name.
     */
    fun guide(id: String): Int? {
        val definition = ItemDefinitions.getOrNull(id) ?: return null
        if (!definition["tradeable", true]) {
            return null
        }
        val price = guide.invoke(id)
        return if (price <= 0) null else price
    }

    /** What a bot lists [id] at on the exchange. */
    fun listing(id: String): Int? {
        val guide = guide(id) ?: return null
        return ceil(guide * (100 + markup) / 100.0).toInt()
    }

    /** Whether [coins] pays for [amount] of [id] at guide. Below guide is below market, and a no. */
    fun fair(id: String, amount: Int, coins: Long): Boolean {
        val guide = guide(id) ?: return false
        return coins >= guide.toLong() * amount
    }

    /** How many of [id] [coins] pays for at guide; zero when it has no price. */
    fun affords(id: String, coins: Long): Int {
        val guide = guide(id) ?: return 0
        return (coins / guide).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    }

    private companion object {
        const val DEFAULT_MARKUP = 10
    }
}
