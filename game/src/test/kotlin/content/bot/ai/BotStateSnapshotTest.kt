package content.bot.ai

import content.bot.Bot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import world.gregs.voidps.cache.config.data.InventoryDefinition
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.remove
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack
import world.gregs.voidps.type.Tile

class BotStateSnapshotTest {

    private val descriptions = ActivityDescriptions()
    private val archetype = Archetype("skiller", "prefers gathering and crafting skills")

    private fun bot(): Bot {
        val player = Player(accountName = "Mika", tile = Tile.EMPTY)
        player.experience.player = player
        player.levels.link(player, PlayerLevels(player.experience))
        player.inventories.validItemRule = ValidItemRestriction()
        player.inventories.player = player
        player.inventories.normalStack = ItemDependentStack
        player.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        ItemDefinitions.set(arrayOf(ItemDefinition(id = 0)), mapOf("copper_ore" to 0))
        return Bot(player)
    }

    private fun memory(spawnTick: Int = 0) = BotAiMemory(archetype, spawnTick)

    @Test
    fun `Skill level buckets change at the documented boundaries`() {
        val boundaries = listOf(
            1 to "novice", 9 to "novice", 10 to "beginner", 29 to "beginner",
            30 to "competent", 49 to "competent", 50 to "skilled", 69 to "skilled",
            70 to "expert", 89 to "expert", 90 to "master", 99 to "master",
        )
        for ((level, expected) in boundaries) {
            assertEquals(expected, BotStateSnapshot.level(level), "level $level")
        }
    }

    @Test
    fun `Inventory space buckets change at the documented boundaries`() {
        val bot = bot()
        val expected = mapOf(28 to "empty", 27 to "mostly empty", 20 to "mostly empty", 19 to "half full", 10 to "half full", 9 to "nearly full", 1 to "nearly full", 0 to "full")
        for ((free, description) in expected) {
            val used = 28 - free
            bot.player.inventory.remove("copper_ore", bot.player.inventory.count)
            repeat(used) { bot.player.inventory.add("copper_ore") }

            assertEquals(description, BotStateSnapshot.space(bot.player), "$free free")
        }
    }

    @Test
    fun `Elapsed and run length read as words`() {
        assertEquals("only a moment", BotStateSnapshot.elapsed(0))
        assertEquals("a few minutes", BotStateSnapshot.elapsed(100))
        assertEquals("about half an hour", BotStateSnapshot.elapsed(3000))
        assertEquals("several hours", BotStateSnapshot.elapsed(100000))
        assertEquals("just started", BotStateSnapshot.runLength(0))
        assertEquals("a long time", BotStateSnapshot.runLength(5000))
    }

    @Test
    fun `Serialised state contains no digits`() {
        // The model is documented as unreliable at arithmetic and at reading magnitudes, so nothing
        // numeric may reach it. This guards every future change to the snapshot.
        val bot = bot()
        repeat(19) { bot.player.inventory.add("copper_ore") }
        val memory = memory().apply {
            lastActivity = "lumbridge_copper_mining"
            activityStartTick = 200
            lastLevelled = "mining"
            lastLevelledTick = 500
            remember("mined copper ore at the Lumbridge swamp mine")
        }

        val state = BotStateSnapshot.snapshot(bot, memory, descriptions, setOf(Skill.Mining, Skill.Smithing), 1000)
        val body = JevRequest("Mika", "jev-latest", state, emptyMap()).body()

        assertFalse(body.any { it.isDigit() }, "state must contain no digits: $body")
    }

    @Test
    fun `Only the requested skills are included`() {
        val state = BotStateSnapshot.snapshot(bot(), memory(), descriptions, setOf(Skill.Mining, Skill.Smithing), 0)

        assertEquals(setOf("mining", "smithing"), state.skills.keys)
    }

    @Test
    fun `Recent activities are capped`() {
        val memory = memory()
        repeat(12) { index -> memory.remember("did thing $index") }

        assertEquals(BotAiMemory.RECENT, memory.recent.size)
        assertEquals("did thing 11", memory.recent.last())
        assertEquals("did thing 7", memory.recent.first())
    }

    @Test
    fun `Current activity is described in words a player would use`() {
        val memory = memory().apply { lastActivity = "lumbridge_copper_mining" }

        val state = BotStateSnapshot.snapshot(bot(), memory, descriptions, emptySet(), 0)

        assertEquals("lumbridge copper mining", state.activity)
        assertTrue("current_activity" in state.fields())
    }

    @Test
    fun `No current activity leaves the activity fields out entirely`() {
        val state = BotStateSnapshot.snapshot(bot(), memory(), descriptions, emptySet(), 0)

        assertFalse("current_activity" in state.fields())
        assertFalse("how_long_on_it" in state.fields())
    }
}
