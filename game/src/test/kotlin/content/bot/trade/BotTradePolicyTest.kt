package content.bot.trade

import content.bot.trade.BotTradePolicy.Verdict
import content.entity.player.bank.bank
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.cache.config.data.InventoryDefinition
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack

class BotTradePolicyTest {

    private lateinit var player: Player
    private val prices = BotPrices({ if (it == "copper_ore") 40 else 0 }, markup = 10)

    @BeforeEach
    fun setup() {
        ItemDefinitions.set(
            arrayOf(
                ItemDefinition(id = 0, stringId = "copper_ore", cost = 40),
                ItemDefinition(id = 1, stringId = "bronze_pickaxe"),
                ItemDefinition(id = 2, stringId = "mithril_pickaxe"),
                ItemDefinition(id = 3, stringId = "rune_pickaxe"),
                ItemDefinition(id = 4, stringId = "bronze_hatchet"),
                ItemDefinition(id = 5, stringId = "lobster"),
            ),
            mapOf("copper_ore" to 0, "bronze_pickaxe" to 1, "mithril_pickaxe" to 2, "rune_pickaxe" to 3, "bronze_hatchet" to 4, "lobster" to 5),
        )
        player = Player()
        player.experience.player = player
        player.levels.link(player, PlayerLevels(player.experience))
        player.inventories.validItemRule = ValidItemRestriction()
        player.inventories.player = player
        player.inventories.normalStack = ItemDependentStack
        player.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        player.inventories.inventory(InventoryDefinition(stringId = "worn_equipment", length = 14))
        player.inventories.inventory(InventoryDefinition(stringId = "bank", length = 100))
    }

    @Test
    fun `Coins at guide for the whole stack is a deal`() {
        assertEquals(Verdict.Accept, BotTradePolicy.sale(prices, "copper_ore", 10, 400))
    }

    @Test
    fun `Coins for part of the stack sells that part`() {
        assertEquals(Verdict.Trim(7), BotTradePolicy.sale(prices, "copper_ore", 10, 300))
    }

    @Test
    fun `Nothing on the table yet is nothing to answer`() {
        assertEquals(Verdict.Wait, BotTradePolicy.sale(prices, "copper_ore", 10, 0))
        // Something, but not even one ore's worth: they are still counting it out.
        assertEquals(Verdict.Wait, BotTradePolicy.sale(prices, "copper_ore", 10, 39))
    }

    @Test
    fun `Something with no price is not for sale at any`() {
        assertTrue(BotTradePolicy.sale(prices, "lobster", 10, 1_000_000) is Verdict.Decline)
    }

    @Test
    fun `A better pickaxe than any the bot owns is taken`() {
        player.bank.add("bronze_pickaxe", 1)

        assertEquals(Verdict.Accept, BotTradePolicy.gift(player, listOf(Item("mithril_pickaxe"))))
    }

    @Test
    fun `A pickaxe no better than one in the bank is not`() {
        player.bank.add("rune_pickaxe", 1)

        assertTrue(BotTradePolicy.gift(player, listOf(Item("mithril_pickaxe"))) is Verdict.Decline)
    }

    @Test
    fun `A bot is not a bin`() {
        assertTrue(BotTradePolicy.gift(player, listOf(Item("lobster", 5))) is Verdict.Decline)
        // One good thing does not carry the junk in with it.
        assertTrue(BotTradePolicy.gift(player, listOf(Item("mithril_pickaxe"), Item("lobster"))) is Verdict.Decline)
    }

    @Test
    fun `A hatchet counts as a tool too`() {
        assertEquals(Verdict.Accept, BotTradePolicy.gift(player, listOf(Item("bronze_hatchet"))))
    }

    @Test
    fun `Nothing offered yet is nothing to answer`() {
        assertEquals(Verdict.Wait, BotTradePolicy.gift(player, emptyList()))
    }
}
