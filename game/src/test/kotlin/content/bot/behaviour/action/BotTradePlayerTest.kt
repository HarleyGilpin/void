package content.bot.behaviour.action

import content.bot.Bot
import content.bot.FakeBehaviour
import content.bot.FakeWorld
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.trade.BotPrices
import content.social.trade.offer
import content.social.trade.otherOffer
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import set
import world.gregs.voidps.cache.config.data.InventoryDefinition
import world.gregs.voidps.cache.definition.Params
import world.gregs.voidps.cache.definition.data.InterfaceComponentDefinition
import world.gregs.voidps.cache.definition.data.InterfaceDefinition
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.engine.client.ui.Interfaces
import world.gregs.voidps.engine.data.definition.InterfaceDefinitions
import world.gregs.voidps.engine.data.definition.InventoryDefinitions
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.req.request
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.equipment
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack
import world.gregs.voidps.network.client.Instruction
import world.gregs.voidps.network.client.instruction.InteractInterface
import world.gregs.voidps.network.client.instruction.InteractPlayer
import world.gregs.voidps.network.login.protocol.visual.update.player.EquipSlot

class BotTradePlayerTest {

    private lateinit var bot: Bot
    private lateinit var player: Player
    private lateinit var buyer: Player
    private lateinit var interfaces: Interfaces
    private var menu: String? = null
    private val sent = mutableListOf<Instruction>()
    private val world = FakeWorld(execute = { _, instruction ->
        sent.add(instruction)
        true
    })
    private val prices = BotPrices({ if (it == "copper_ore") 40 else 0 }, markup = 10)

    private fun player(index: Int, name: String): Player {
        val player = Player(index = index, accountName = name)
        player.experience.player = player
        player.levels.link(player, PlayerLevels(player.experience))
        player.inventories.validItemRule = ValidItemRestriction()
        player.inventories.player = player
        player.inventories.normalStack = ItemDependentStack
        player.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        player.inventories.inventory(InventoryDefinition(stringId = "worn_equipment", length = 14))
        player.inventories.inventory(InventoryDefinition(stringId = "bank", length = 100))
        return player
    }

    @BeforeEach
    fun setup() {
        sent.clear()
        menu = null
        ItemDefinitions.set(
            arrayOf(
                ItemDefinition(id = 0, stringId = "copper_ore", noteId = 1, cost = 40),
                ItemDefinition(id = 1, stringId = "copper_ore_noted", noteId = 0, notedTemplateId = 799, stackable = 1, cost = 40),
                ItemDefinition(id = 2, stringId = "coins", stackable = 1),
                ItemDefinition(id = 3, stringId = "mithril_pickaxe"),
                ItemDefinition(id = 4, stringId = "lobster"),
                ItemDefinition(id = 5, stringId = "iron_sword", params = mapOf(Params.SLOT to EquipSlot.Weapon, Params.SLASH_ATTACK to 8)),
            ),
            mapOf("copper_ore" to 0, "copper_ore_noted" to 1, "coins" to 2, "mithril_pickaxe" to 3, "lobster" to 4, "iron_sword" to 5),
        )
        InventoryDefinitions.set(arrayOf(InventoryDefinition(id = 90, stringId = "trade_offer", length = 28)), mapOf("trade_offer" to 0))
        InterfaceDefinitions.set(
            arrayOf(
                InterfaceDefinition(id = 335, components = mutableMapOf(ACCEPT to InterfaceComponentDefinition(id = ACCEPT, options = arrayOf("Accept")), DECLINE to InterfaceComponentDefinition(id = DECLINE, options = arrayOf("Decline")))),
                InterfaceDefinition(id = 334, components = mutableMapOf(ACCEPT to InterfaceComponentDefinition(id = ACCEPT, options = arrayOf("Accept")))),
                InterfaceDefinition(id = 149, components = mutableMapOf(INVENTORY to InterfaceComponentDefinition(id = INVENTORY, options = arrayOf("Wield")))),
            ),
            mapOf("trade_main" to 0, "trade_confirm" to 1, "inventory" to 2),
            mapOf("trade_main:accept" to ACCEPT, "trade_main:decline" to DECLINE, "trade_confirm:accept" to ACCEPT, "inventory:inventory" to INVENTORY),
        )
        Players.clear()
        player = player(1, "bot")
        buyer = player(2, "buyer")
        Players.add(player)
        Players.add(buyer)
        interfaces = mockk(relaxed = true)
        every { interfaces.get("main_screen") } answers { menu }
        every { interfaces.get("underlay") } returns null
        player.interfaces = interfaces
        bot = Bot(player)
    }

    @AfterEach
    fun tearDown() {
        Players.clear()
    }

    private fun trade(selling: String? = "copper_ore", ticks: Int = 100) = BotTradePlayer(buyer.index, buyer.accountName, selling, ticks) { prices }

    private fun frame() = BehaviourFrame(FakeBehaviour())

    private fun clicks() = sent.filterIsInstance<InteractInterface>().map { it.componentId }

    @Test
    fun `A seller asks the player to trade`() {
        player.inventory.add("copper_ore_noted", 30)
        val action = trade()
        action.start(bot, world, frame())

        action.update(bot, world, frame())

        val request = sent.single() as InteractPlayer
        assertEquals(buyer.index, request.playerIndex)
    }

    @Test
    fun `A bot being given something asks for the trade too`() {
        // Golem said "No problem." to an iron sword and then stood there for five minutes while
        // the player typed "trade me": a gift waited on the player's request and nothing else.
        val action = trade(selling = null)
        action.start(bot, world, frame())

        action.update(bot, world, frame())

        val request = sent.single() as InteractPlayer
        assertEquals(buyer.index, request.playerIndex)
    }

    @Test
    fun `A player's own request is answered by making the same one back`() {
        buyer.request(player, "trade") { _, _ -> }
        val action = trade(selling = null)
        action.start(bot, world, frame())

        action.update(bot, world, frame())

        assertTrue(sent.single() is InteractPlayer)
    }

    @Test
    fun `Nothing to sell is nothing to start`() {
        assertTrue(trade().start(bot, world, frame()) is BehaviourState.Failed)
    }

    @Test
    fun `The goods go in, and the deal is taken once the coins cover them`() {
        player.inventory.add("copper_ore_noted", 10)
        val action = trade()
        action.start(bot, world, frame())
        menu = "trade_main"

        action.update(bot, world, frame())
        assertEquals(10, player.offer.count("copper_ore_noted"))
        assertTrue(clicks().isEmpty(), "accepted before any coins were put in")

        player.otherOffer.add("coins", 400)
        action.update(bot, world, frame())

        assertEquals(listOf(ACCEPT), clicks())
    }

    @Test
    fun `Paid for part of the stack, the rest comes back out of the offer`() {
        player.inventory.add("copper_ore_noted", 10)
        val action = trade()
        action.start(bot, world, frame())
        menu = "trade_main"
        action.update(bot, world, frame())
        player.otherOffer.add("coins", 300)

        action.update(bot, world, frame())

        assertEquals(7, player.offer.count("copper_ore_noted"))
        assertEquals(3, player.inventory.count("copper_ore_noted"))
    }

    @Test
    fun `A trimmed stack stays trimmed, and the deal is taken`() {
        // The reported bug: twenty-seven and fifteen taking turns on the table. The guard that put
        // the goods in counted the item, not its note, and saw an empty offer after every trim.
        player.inventory.add("copper_ore_noted", 10)
        val action = trade()
        action.start(bot, world, frame())
        menu = "trade_main"
        action.update(bot, world, frame())
        player.otherOffer.add("coins", 300)
        action.update(bot, world, frame())

        action.update(bot, world, frame())

        assertEquals(7, player.offer.count("copper_ore_noted"))
        assertEquals(listOf(ACCEPT), clicks())
    }

    @Test
    fun `A changed offer has to be accepted again`() {
        player.inventory.add("copper_ore_noted", 10)
        val action = trade()
        action.start(bot, world, frame())
        menu = "trade_main"
        action.update(bot, world, frame())
        player.otherOffer.add("coins", 400)
        action.update(bot, world, frame())
        action.update(bot, world, frame())
        assertEquals(1, clicks().size, "accepted once for one offer")

        player.otherOffer.add("coins", 1)
        action.update(bot, world, frame())

        assertEquals(2, clicks().size)
    }

    @Test
    fun `Confirming ends it once the screen closes`() {
        player.inventory.add("copper_ore_noted", 10)
        val action = trade()
        action.start(bot, world, frame())
        menu = "trade_confirm"
        assertTrue(action.update(bot, world, frame()) is BehaviourState.Wait)
        assertEquals(listOf(ACCEPT), clicks())

        menu = null

        assertEquals(BehaviourState.Success, action.update(bot, world, frame()))
    }

    @Test
    fun `A gift that is not a tool is declined, and that is the end of it`() {
        val action = trade(selling = null)
        action.start(bot, world, frame())
        menu = "trade_main"
        player.otherOffer.add("lobster", 5)

        val state = action.update(bot, world, frame())

        assertEquals(BehaviourState.Success, state)
        assertEquals(listOf(DECLINE), clicks())
    }

    @Test
    fun `A better pickaxe is taken`() {
        val action = trade(selling = null)
        action.start(bot, world, frame())
        menu = "trade_main"
        player.otherOffer.add("mithril_pickaxe", 1)

        action.update(bot, world, frame())

        assertEquals(listOf(ACCEPT), clicks())
    }

    @Test
    fun `A sword taken as a gift is wielded once the trade is done`() {
        val action = trade(selling = null)
        action.start(bot, world, frame())
        menu = "trade_main"
        player.otherOffer.add("iron_sword", 1)
        action.update(bot, world, frame())
        menu = "trade_confirm"
        action.update(bot, world, frame())
        // The engine moves the goods over and closes the screen.
        menu = null
        player.inventory.add("iron_sword", 1)

        val wielding = action.update(bot, world, frame())

        assertTrue(wielding is BehaviourState.Wait, wielding.toString())
        val wield = sent.last() as InteractInterface
        assertEquals(INVENTORY, wield.componentId)
        assertEquals(5, wield.itemId)
        player.equipment.set(EquipSlot.Weapon.index, "iron_sword")
        assertEquals(BehaviourState.Success, action.update(bot, world, frame()))
    }

    @Test
    fun `A wield that never takes is given up on`() {
        val action = trade(selling = null)
        action.start(bot, world, frame())
        menu = "trade_main"
        player.otherOffer.add("iron_sword", 1)
        action.update(bot, world, frame())
        menu = "trade_confirm"
        action.update(bot, world, frame())
        menu = null
        player.inventory.add("iron_sword", 1)

        var state: BehaviourState? = null
        repeat(10) {
            if (state != BehaviourState.Success) {
                state = action.update(bot, world, frame())
            }
        }

        assertEquals(BehaviourState.Success, state)
    }

    @Test
    fun `Waiting runs out`() {
        player.inventory.add("copper_ore_noted", 10)
        val action = trade(ticks = 2)
        action.start(bot, world, frame())

        action.update(bot, world, frame())

        assertEquals(BehaviourState.Success, action.update(bot, world, frame()))
        assertFalse(sent.size > 1)
    }

    private companion object {
        const val ACCEPT = 16
        const val DECLINE = 18
        const val INVENTORY = 0
    }
}
