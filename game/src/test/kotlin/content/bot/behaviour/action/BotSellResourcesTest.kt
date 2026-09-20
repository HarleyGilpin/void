package content.bot.behaviour.action

import KoinMock
import content.bot.Bot
import content.bot.FakeBehaviour
import content.bot.FakeWorld
import content.bot.ai.Archetype
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.activity.BotActivity
import content.bot.trade.BotResources
import content.social.trade.exchange.GrandExchange
import content.social.trade.exchange.history.ExchangeHistory
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.koin.test.mock.declareMock
import world.gregs.voidps.cache.config.data.InventoryDefinition
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.engine.client.ui.Interfaces
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.data.exchange.ExchangeOffer
import world.gregs.voidps.engine.data.exchange.OfferState
import world.gregs.voidps.engine.data.exchange.OpenOffers
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack

class BotSellResourcesTest : KoinMock() {

    private lateinit var player: Player
    private lateinit var bot: Bot
    private lateinit var interfaces: Interfaces
    private lateinit var exchange: GrandExchange
    private val openOffers: OpenOffers = mockk { every { active(any()) } returns true }

    @BeforeEach
    fun setup() {
        ItemDefinitions.set(
            arrayOf(
                ItemDefinition(id = 0, stringId = "copper_ore", noteId = 1, cost = 50, exchangeable = true),
                ItemDefinition(id = 1, stringId = "copper_ore_noted", noteId = 0, notedTemplateId = 799, stackable = 1, cost = 50, exchangeable = true),
                ItemDefinition(id = 2, stringId = "iron_ore", cost = 100, exchangeable = true),
                ItemDefinition(id = 3, stringId = "worthless", cost = 0, exchangeable = true),
                ItemDefinition(id = 4, stringId = "coins", stackable = 1),
            ),
            mapOf("copper_ore" to 0, "copper_ore_noted" to 1, "iron_ore" to 2, "worthless" to 3, "coins" to 4),
        )
        BotResources.load(
            listOf(
                BotActivity("mine", 1, 50, emptyList(), emptyList(), listOf(BotWait(1)), produces = setOf("item:copper_ore", "item:iron_ore", "item:worthless")),
            ),
        )
        player = Player()
        player.inventories.validItemRule = ValidItemRestriction()
        player.inventories.player = player
        player.inventories.normalStack = ItemDependentStack
        player.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        for (slot in 0 until 6) {
            player.inventories.inventory(InventoryDefinition(stringId = "collection_box_$slot", length = 2))
        }
        interfaces = mockk(relaxed = true)
        every { interfaces.get("main_screen") } returns "grand_exchange"
        player.interfaces = interfaces
        bot = Bot(player).apply { archetype = "miner" }
        BotResources.sells(listOf(Archetype("miner", "mines", 1, listOf("copper_ore", "iron_ore", "worthless"))))
        exchange = declareMock {
            every { history } returns ExchangeHistory()
            every { offers } returns openOffers
            every { offerSell(any(), any(), any(), any()) } returns true
            every { cancel(any(), any()) } just runs
            every { collect(any(), any(), any(), any()) } returns 1
        }
    }

    private fun update() = BotSellResources(slots = 6).update(bot, FakeWorld(), BehaviourFrame(FakeBehaviour()))

    private fun open(id: Int, item: String) = ExchangeOffer(id = id, item = item, amount = 10, price = 1, state = OfferState.OpenSell)

    @Test
    fun `A carried resource is listed in a free slot, as its item, above guide`() {
        player.inventory.add("copper_ore_noted", 30)

        val state = update()

        assertTrue(state is BehaviourState.Wait, state.toString())
        verify { exchange.offerSell(player, 0, Item("copper_ore", 30), 55) }
    }

    @Test
    fun `An offer already up for the same item is taken down to be relisted with the new stack`() {
        player.offers[2] = open(1, "copper_ore")
        player.inventory.add("copper_ore_noted", 30)

        update()

        verify { exchange.cancel(player, 2) }
        verify(exactly = 0) { exchange.offerSell(any(), any(), any(), any()) }
    }

    @Test
    fun `With every slot taken by other things, the trip is over`() {
        // Cancelling the oldest to make room churned: the returned stack was the next thing to
        // list and evicted the next oldest, for ever. What is left goes back to the bank instead.
        for (slot in 0 until 6) {
            player.offers[slot] = open(id = 10 - slot, item = "iron_ore")
        }
        player.inventory.add("copper_ore_noted", 30)

        assertEquals(BehaviourState.Success, update())

        verify(exactly = 0) { exchange.cancel(any(), any()) }
        verify(exactly = 0) { exchange.offerSell(any(), any(), any(), any()) }
    }

    @Test
    fun `With every slot taken, an offer the exchange no longer honours makes room`() {
        for (slot in 0 until 6) {
            player.offers[slot] = open(id = 10 - slot, item = "iron_ore")
        }
        every { openOffers.active(player.offers[4]) } returns false
        player.inventory.add("copper_ore_noted", 30)

        update()

        verify { exchange.cancel(player, 4) }
    }

    @Test
    fun `Whatever is waiting in a collection box is taken back before anything else`() {
        player.offers[3] = ExchangeOffer(id = 7, item = "iron_ore", amount = 10, price = 1, state = OfferState.CompletedSell)
        player.inventories.inventory("collection_box_3").add("coins", 500)
        player.inventory.add("copper_ore_noted", 30)

        update()

        verify { exchange.collect(player, 3, 0, true) }
        verify(exactly = 0) { exchange.offerSell(any(), any(), any(), any()) }
    }

    @Test
    fun `Something this sort of bot does not sell is not listed`() {
        BotResources.sells(listOf(Archetype("miner", "mines", 1, listOf("iron_ore"))))
        player.inventory.add("copper_ore_noted", 30)

        assertEquals(BehaviourState.Success, update())
        verify(exactly = 0) { exchange.offerSell(any(), any(), any(), any()) }
    }

    @Test
    fun `Nothing left to list is the end of it`() {
        assertEquals(BehaviourState.Success, update())
    }

    @Test
    fun `Something with no price is not listed, and not waited on either`() {
        player.inventory.add("worthless", 30)

        assertEquals(BehaviourState.Success, update())
        verify(exactly = 0) { exchange.offerSell(any(), any(), any(), any()) }
    }

    @Test
    fun `Nothing happens with the exchange closed`() {
        every { interfaces.get("main_screen") } returns null
        every { interfaces.get("underlay") } returns null

        assertTrue(update() is BehaviourState.Failed)
    }
}
