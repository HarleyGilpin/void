package content.bot.behaviour.action

import content.bot.Bot
import content.bot.FakeBehaviour
import content.bot.FakeWorld
import content.bot.ai.Archetype
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.activity.BotActivity
import content.bot.trade.BotResources
import content.entity.player.bank.bank
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.cache.config.data.InventoryDefinition
import world.gregs.voidps.cache.definition.data.InterfaceComponentDefinition
import world.gregs.voidps.cache.definition.data.InterfaceDefinition
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.engine.client.ui.Interfaces
import world.gregs.voidps.engine.data.definition.InterfaceDefinitions
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack
import world.gregs.voidps.network.client.Instruction
import world.gregs.voidps.network.client.instruction.InteractInterface

class BotWithdrawResourcesTest {

    private lateinit var player: Player
    private lateinit var bot: Bot
    private lateinit var interfaces: Interfaces
    private val sent = mutableListOf<Instruction>()
    private val world = FakeWorld(execute = { _, instruction ->
        sent.add(instruction)
        true
    })

    @BeforeEach
    fun setup() {
        sent.clear()
        ItemDefinitions.set(
            arrayOf(
                ItemDefinition(id = 0, stringId = "copper_ore", noteId = 3),
                ItemDefinition(id = 1, stringId = "bronze_pickaxe"),
                ItemDefinition(id = 2, stringId = "raw_shrimp"),
                ItemDefinition(id = 3, stringId = "copper_ore_noted", noteId = 0, notedTemplateId = 799, stackable = 1),
            ),
            mapOf("copper_ore" to 0, "bronze_pickaxe" to 1, "raw_shrimp" to 2, "copper_ore_noted" to 3),
        )
        InterfaceDefinitions.set(
            arrayOf(
                InterfaceDefinition(
                    id = 762,
                    components = mutableMapOf(
                        NOTE_MODE to InterfaceComponentDefinition(id = NOTE_MODE, options = arrayOf("Toggle item/note withdrawl")),
                        ITEMS to InterfaceComponentDefinition(id = ITEMS, options = arrayOf("Withdraw-1", "Withdraw-5", "Withdraw-10", "Withdraw-*", "Withdraw-X", "Withdraw-All")),
                    ),
                ),
            ),
            mapOf("bank" to 0),
            mapOf("bank:note_mode" to NOTE_MODE, "bank:inventory" to ITEMS),
        )
        BotResources.load(
            listOf(
                BotActivity("mine", 1, 50, emptyList(), emptyList(), listOf(BotWait(1)), produces = setOf("item:copper_ore", "item:raw_shrimp")),
            ),
        )
        player = Player()
        player.inventories.validItemRule = ValidItemRestriction()
        player.inventories.player = player
        player.inventories.normalStack = ItemDependentStack
        player.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        player.inventories.inventory(InventoryDefinition(stringId = "bank", length = 100))
        interfaces = mockk(relaxed = true)
        every { interfaces.get("main_screen") } returns "bank"
        player.interfaces = interfaces
        bot = Bot(player).apply { archetype = "skiller" }
        BotResources.sells(listOf(Archetype("skiller", "gathers", 1, listOf("copper_ore", "raw_shrimp"))))
    }

    private fun update(item: String? = null) = BotWithdrawResources(item).update(bot, world, BehaviourFrame(FakeBehaviour()))

    private fun clicked(): InteractInterface = sent.single() as InteractInterface

    @Test
    fun `Notes are switched off again once everything is out`() {
        // Left on, the pickaxe resolver took out a noted pickaxe, deposited it, took it out again.
        player["bank_notes"] = true

        val state = update()

        assertEquals(NOTE_MODE, clicked().componentId)
        assertTrue(state is BehaviourState.Wait)
    }

    @Test
    fun `With nothing to take out and notes off, nothing is clicked`() {
        assertEquals(BehaviourState.Success, update())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `Notes are switched on before anything is withdrawn`() {
        player.bank.add("copper_ore", 20)

        update()

        assertEquals(NOTE_MODE, clicked().componentId)
    }

    @Test
    fun `Each resource in the bank is withdrawn whole, and nothing else is`() {
        player["bank_notes"] = true
        player.bank.add("bronze_pickaxe", 1)
        player.bank.add("copper_ore", 20)

        val state = update()

        assertTrue(state is BehaviourState.Wait, state.toString())
        val click = clicked()
        assertEquals(ITEMS, click.componentId)
        assertEquals(0, click.itemId, "the ore, not the pickaxe")
        assertEquals(5, click.option, "Withdraw-All")
    }

    @Test
    fun `Asked for one item, only that item comes out`() {
        player["bank_notes"] = true
        player.bank.add("bronze_pickaxe", 1)
        player.bank.add("copper_ore", 20)

        update("copper_ore")

        assertEquals(0, clicked().itemId, "the ore, not the pickaxe")
    }

    @Test
    fun `A full inventory is done, however much is left in the bank`() {
        // A seeded bank held forty kinds; the twenty-ninth Withdraw-All hit a full inventory every
        // tick for the rest of the session.
        player["bank_notes"] = false
        player.bank.add("copper_ore", 20)
        repeat(28) { player.inventory.add("bronze_pickaxe", 1) }

        assertEquals(BehaviourState.Success, update())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `Something that cannot be noted and does not stack is left in the bank`() {
        // It would come out as up to twenty-eight slots, which is not one stack of each.
        player["bank_notes"] = false
        player.bank.add("raw_shrimp", 20)

        assertEquals(BehaviourState.Success, update())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `Something this sort of bot does not sell stays in the bank`() {
        BotResources.sells(listOf(Archetype("skiller", "gathers", 1, listOf("raw_shrimp"))))
        player["bank_notes"] = false
        player.bank.add("copper_ore", 20)

        assertEquals(BehaviourState.Success, update())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `A bank with nothing gathered left in it is done`() {
        player["bank_notes"] = false
        player.bank.add("bronze_pickaxe", 1)

        assertEquals(BehaviourState.Success, update())
    }

    @Test
    fun `Nothing happens with the bank closed`() {
        every { interfaces.get("main_screen") } returns null
        every { interfaces.get("underlay") } returns null

        assertTrue(update() is BehaviourState.Failed)
    }

    private companion object {
        const val NOTE_MODE = 19
        const val ITEMS = 93
    }
}
