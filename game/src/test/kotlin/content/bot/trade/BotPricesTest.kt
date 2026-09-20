package content.bot.trade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.cache.definition.Params
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.engine.data.definition.ItemDefinitions

class BotPricesTest {

    @BeforeEach
    fun setup() {
        ItemDefinitions.set(
            arrayOf(
                ItemDefinition(id = 0, cost = 50),
                ItemDefinition(id = 1, cost = 0),
                ItemDefinition(id = 2, cost = 1000, params = mapOf(Params.TRADEABLE to false)),
            ),
            mapOf("copper_ore" to 0, "worthless" to 1, "fire_cape" to 2),
        )
    }

    private val guide = mapOf("copper_ore" to 40, "fire_cape" to 5000)

    private fun prices(markup: Int = 10) = BotPrices({ guide[it] ?: 0 }, markup)

    @Test
    fun `The guide price is the exchange's, and nothing of the bot's own`() {
        assertEquals(40, prices().guide("copper_ore"))
    }

    @Test
    fun `Something with no price has no price`() {
        assertNull(prices().guide("worthless"))
        assertNull(prices().guide("no_such_item"))
    }

    @Test
    fun `Something untradeable has no price however valuable`() {
        assertNull(prices().guide("fire_cape"))
    }

    @Test
    fun `A listing sits above guide so a bot never undercuts a player`() {
        assertEquals(44, prices().listing("copper_ore"))
        // Rounded up: a bot that lists one coin under the mark-up is one coin cheaper than meant.
        assertEquals(45, prices(11).listing("copper_ore"))
    }

    @Test
    fun `An offer at guide is fair, and one coin under is not`() {
        assertTrue(prices().fair("copper_ore", 10, 400))
        assertFalse(prices().fair("copper_ore", 10, 399))
        assertFalse(prices().fair("worthless", 1, 1_000_000))
    }

    @Test
    fun `Coins buy whole items at guide`() {
        assertEquals(9, prices().affords("copper_ore", 399))
        assertEquals(0, prices().affords("worthless", 1_000_000))
    }
}
