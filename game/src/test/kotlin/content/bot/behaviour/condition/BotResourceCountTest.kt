package content.bot.behaviour.condition

import content.bot.Bot
import content.bot.ai.Archetype
import content.bot.behaviour.action.BotWait
import content.bot.behaviour.activity.BotActivity
import content.bot.bot
import content.bot.trade.BotResources
import content.entity.player.bank.bank
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.cache.config.data.InventoryDefinition
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack

class BotResourceCountTest {

    private lateinit var player: Player

    @BeforeEach
    fun setup() {
        ItemDefinitions.set(
            arrayOf(
                ItemDefinition(id = 0, stringId = "copper_ore", noteId = 1),
                ItemDefinition(id = 1, stringId = "copper_ore_noted", noteId = 0, notedTemplateId = 799, stackable = 1),
                ItemDefinition(id = 2, stringId = "raw_shrimp"),
                ItemDefinition(id = 3, stringId = "bronze_pickaxe"),
            ),
            mapOf("copper_ore" to 0, "copper_ore_noted" to 1, "raw_shrimp" to 2, "bronze_pickaxe" to 3),
        )
        BotResources.load(
            listOf(
                BotActivity("mine", 1, 50, emptyList(), emptyList(), listOf(BotWait(1)), produces = setOf("item:copper_ore")),
                BotActivity("fish", 1, 50, emptyList(), emptyList(), listOf(BotWait(1)), produces = setOf("item:raw_shrimp")),
            ),
        )
        BotResources.sells(listOf(Archetype("skiller", "gathers", 1, listOf("copper_ore", "raw_shrimp"))))
        player = Player()
        player["bot"] = Bot(player).apply { archetype = "skiller" }
        player.inventories.validItemRule = ValidItemRestriction()
        player.inventories.player = player
        player.inventories.normalStack = ItemDependentStack
        player.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        player.inventories.inventory(InventoryDefinition(stringId = "bank", length = 100))
    }

    @Test
    fun `Everything gathered counts, wherever it is and however it is noted`() {
        // The test bank stacks nothing, so the amounts are what fit in it.
        player.bank.add("copper_ore", 60)
        player.inventory.add("copper_ore_noted", 30)
        player.inventory.add("raw_shrimp", 20)

        assertTrue(BotResourceCount(min = 110).check(player))
        assertFalse(BotResourceCount(min = 111).check(player))
    }

    @Test
    fun `Only what this sort of bot sells counts towards a trip`() {
        BotResources.sells(listOf(Archetype("fighter", "fights", 1, listOf("raw_shrimp"))))
        player.bot.archetype = "fighter"
        player.bank.add("copper_ore", 60)

        assertFalse(BotResourceCount(min = 1).check(player))
    }

    @Test
    fun `A bot of no particular sort has nothing to take to the exchange`() {
        player.bot.archetype = ""
        player.bank.add("copper_ore", 60)

        assertFalse(BotResourceCount(min = 1).check(player))
    }

    @Test
    fun `A pickaxe is not a resource however many there are`() {
        player.bank.add("bronze_pickaxe", 5)

        assertFalse(BotResourceCount(min = 1).check(player))
    }
}
