package content.bot.trade

import content.bot.Bot
import content.bot.ai.Archetype
import content.bot.behaviour.action.BotWait
import content.bot.behaviour.activity.BotActivity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.entity.character.player.Player

class BotResourcesTest {

    private fun activity(id: String, vararg produces: String) = BotActivity(id, 1, 50, emptyList(), emptyList(), listOf(BotWait(1)), produces = produces.toSet())

    @Test
    fun `A resource is whatever an activity produces as an item`() {
        val resources = BotResources.load(
            listOf(
                activity("mine_copper", "item:copper_ore", "skill:mining"),
                activity("catch_shrimp", "item:raw_shrimp", "skill:fishing"),
                activity("kill_cows", "skill:attack"),
            ),
        )

        assertEquals(setOf("copper_ore", "raw_shrimp"), resources.ids)
        assertTrue("copper_ore" in resources)
        assertFalse("mining" in resources)
        assertFalse("bronze_pickaxe" in resources)
    }

    @Test
    fun `Placeholders, wildcards and coins are not resources`() {
        val resources = BotResources.load(
            listOf(
                activity("smelt", "item:\$bar", "item:bronze_bar"),
                activity("brew", "item:overload_*"),
                activity("pickpocket", "item:coins"),
            ),
        )

        assertEquals(setOf("bronze_bar"), resources.ids)
    }

    @Test
    fun `What a bot may sell is its sort's list, and nothing for a bot of no sort`() {
        BotResources.load(listOf(activity("mine_copper", "item:copper_ore", "item:tin_ore")))
        BotResources.sells(listOf(Archetype("skiller", "gathers", 1, listOf("copper_ore"))))

        assertEquals(setOf("copper_ore"), BotResources.sellable(Bot(Player()).apply { archetype = "skiller" }))
        assertEquals(emptySet<String>(), BotResources.sellable(Bot(Player())))
    }

    @Test
    fun `Reloading replaces rather than accumulates`() {
        val resources = BotResources.load(listOf(activity("mine_copper", "item:copper_ore")))

        resources.load(listOf(activity("chop_trees", "item:logs")))

        assertEquals(setOf("logs"), resources.ids)
    }
}
