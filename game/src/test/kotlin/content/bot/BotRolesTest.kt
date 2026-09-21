package content.bot

import content.entity.player.bank.bank
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import world.gregs.voidps.cache.config.data.InventoryDefinition
import world.gregs.voidps.cache.definition.Params
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.equip.equipped
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.Level
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack
import world.gregs.voidps.network.login.protocol.visual.update.player.EquipSlot
import world.gregs.voidps.type.Tile
import java.io.File

class BotRolesTest {

    @TempDir
    lateinit var directory: File

    private lateinit var player: Player

    @BeforeEach
    fun setup() {
        ItemDefinitions.set(
            arrayOf(
                ItemDefinition(id = 0, stringId = "rune_pickaxe", params = mapOf(Params.SLOT to EquipSlot.Weapon)),
                ItemDefinition(id = 1, stringId = "coins", stackable = 1),
            ),
            mapOf("rune_pickaxe" to 0, "coins" to 1),
        )
        player = Player(accountName = "made")
        player.experience.player = player
        player.levels.link(player, PlayerLevels(player.experience))
        player.inventories.validItemRule = ValidItemRestriction()
        player.inventories.player = player
        player.inventories.normalStack = ItemDependentStack
        player.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        player.inventories.inventory(InventoryDefinition(stringId = "worn_equipment", length = 14))
    }

    @AfterEach
    fun tearDown() {
        Settings.clear()
    }

    private fun table(contents: String): BotRoles {
        val file = File(directory, "roles.toml")
        file.writeText(contents)
        return BotRoles().load(file.absolutePath, archetypes = setOf("essence_miner"))
    }

    private val essence = """
        [essence_miner]
        count = 5
        tile = [3253, 3421, 0]
        skills = { mining = 50, attack = 40 }
        equipment = { weapon = "rune_pickaxe" }
        inventory = { coins = 100 }
        variables = { rune_mysteries = "completed" }
    """.trimIndent()

    @Test
    fun `A sort is read with where it appears and what it appears with`() {
        val kind = table(essence)["essence_miner"]!!

        assertEquals(Tile(3253, 3421, 0), kind.tile)
        assertEquals(5, kind.count)
        assertEquals(mapOf(Skill.Mining to 50, Skill.Attack to 40), kind.skills)
        assertEquals(mapOf(EquipSlot.Weapon to "rune_pickaxe"), kind.equipment)
        assertEquals(mapOf("rune_mysteries" to "completed"), kind.variables)
    }

    @Test
    fun `A made bot is given its levels, kit, quest state and sort, and does not wander`() {
        val kind = table(essence)["essence_miner"]!!
        val bot = Bot(player)

        kind.prepare(player, bot)

        assertEquals(50, player.levels.getMax(Skill.Mining))
        // Experience as well, or the level would drain back like a boost.
        assertEquals(Level.experience(Skill.Mining, 50), player.experience.get(Skill.Mining))
        assertEquals(40, player.levels.getMax(Skill.Attack))
        assertEquals("rune_pickaxe", player.equipped(EquipSlot.Weapon).id)
        assertEquals(100, player.inventory.count("coins"))
        assertEquals("completed", player.variables.get("rune_mysteries", "unstarted"))
        assertEquals("essence_miner", bot.archetype)
        assertFalse(bot.wanders)
    }

    @Test
    fun `A role's bank is stocked at spawn`() {
        player.inventories.inventory(InventoryDefinition(stringId = "bank", length = 100))
        val kind = table("[farmer]\ncount = 1\ntile = [3093, 3490]\nbank = { coins = 500, rune_pickaxe = 1 }")["farmer"]!!

        kind.prepare(player, Bot(player))

        assertEquals(500, player.bank.count("coins"))
        assertEquals(1, player.bank.count("rune_pickaxe"))
    }

    @Test
    fun `Rolls are drawn once per bot`() {
        val kind = table("[farmer]\ncount = 1\ntile = [3093, 3490]\nroll = { flee_delay = [3, 3], anti_pk = 100, tb_spam = 0 }")["farmer"]!!

        kind.prepare(player, Bot(player))

        assertEquals(3, player.variables.get("flee_delay", 0))
        assertEquals(true, player.variables.get("anti_pk", false))
        assertEquals(false, player.variables.get("tb_spam", true))
    }

    @Test
    fun `A role can ask for a farm's name and its made look`() {
        val kind = table("[farmer]\ncount = 1\ntile = [3093, 3490]\nnames = \"farm\"\nappearance = \"default\"")["farmer"]!!

        assertEquals("farm", kind.names)
        assertEquals("default", kind.appearance)
        assertEquals("table", table("[miner]\ncount = 1\ntile = [1, 1]")["miner"]!!.names)
    }

    @Test
    fun `The count can be overridden by a setting`() {
        Settings.load(mapOf("bots.roles.essence_miner.count" to "2"))
        val kind = table(essence)["essence_miner"]!!

        assertEquals(2, kind.count())
    }

    @Test
    fun `A sort with nothing but a tile is fine`() {
        val kind = table("[flax_picker]\ncount = 5\ntile = [2725, 3492]")["flax_picker"]!!
        val bot = Bot(player)

        kind.prepare(player, bot)

        assertEquals(Tile(2725, 3492, 0), kind.tile)
        assertTrue(player.equipped(EquipSlot.Weapon).isEmpty())
        assertEquals("flax_picker", bot.archetype)
    }

    @Test
    fun `The shipped table loads, and every role has somewhere to be and something to do`() {
        val roles = BotRoles().load("../data/bot/roles.toml")

        assertTrue(roles.ids.containsAll(setOf("essence_miner", "flax_picker", "green_dragons_west_fresh_a", "green_dragons_east_veteran_b")), roles.ids.toString())
        for (role in roles.all) {
            assertTrue(role.count > 0, "${role.id} has no count")
            assertTrue(role.tile.x > 0 && role.tile.y > 0, "${role.id} has no tile")
        }
    }

    @Test
    fun `A missing table is no sorts at all`() {
        assertTrue(BotRoles().load(File(directory, "absent.toml").absolutePath).all.isEmpty())
    }

    @Test
    fun `A sort without a tile is refused`() {
        try {
            table("[nowhere]\ncount = 1")
            assertTrue(false, "loaded without a tile")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("tile"), e.message)
        }
    }
}
