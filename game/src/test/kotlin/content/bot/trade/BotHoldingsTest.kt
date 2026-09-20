package content.bot.trade

import content.entity.player.bank.bank
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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

class BotHoldingsTest {

    private lateinit var player: Player

    @BeforeEach
    fun setup() {
        ItemDefinitions.set(
            arrayOf(
                ItemDefinition(id = 0, stringId = "copper_ore", noteId = 1),
                ItemDefinition(id = 1, stringId = "copper_ore_noted", noteId = 0, notedTemplateId = 799, stackable = 1),
                ItemDefinition(id = 2, stringId = "bronze_pickaxe"),
            ),
            mapOf("copper_ore" to 0, "copper_ore_noted" to 1, "bronze_pickaxe" to 2),
        )
        player = Player()
        player.inventories.validItemRule = ValidItemRestriction()
        player.inventories.player = player
        player.inventories.normalStack = ItemDependentStack
        player.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        player.inventories.inventory(InventoryDefinition(stringId = "bank", length = 100))
    }

    @Test
    fun `Noted and unnoted, carried and banked, are one count to a buyer`() {
        player.inventory.add("copper_ore", 5)
        player.inventory.add("copper_ore_noted", 3)
        player.bank.add("copper_ore", 20)

        assertEquals(8, BotHoldings.carried(player, "copper_ore"))
        assertEquals(20, BotHoldings.banked(player, "copper_ore"))
        assertEquals(28, BotHoldings.count(player, "copper_ore"))
    }

    @Test
    fun `Something that cannot be noted is counted once`() {
        player.inventory.add("bronze_pickaxe", 1)

        assertNull(BotHoldings.noted("bronze_pickaxe"))
        assertEquals(1, BotHoldings.count(player, "bronze_pickaxe"))
    }
}
