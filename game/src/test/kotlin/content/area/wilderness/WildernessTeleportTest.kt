package content.area.wilderness

import WorldTest
import content.entity.combat.hit.damage
import content.skill.magic.book.modern.teleBlock
import interfaceOption
import itemOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.equipment
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.network.login.protocol.visual.update.player.EquipSlot
import world.gregs.voidps.type.Tile

/**
 * Nothing used to stop a teleport anywhere in the Wilderness, nor under Tele Block, except
 * obelisks and levers. Levels run (y - 3520) / 8 + 1: y 3672 is level 20, 3680 is 21, 3752 is 30,
 * 3760 is 31.
 */
class WildernessTeleportTest : WorldTest() {

    private fun breakTablet(player: Player) {
        player.inventory.add("varrock_teleport")
        player.itemOption("Break", "varrock_teleport")
        tick(5)
    }

    @Test
    fun `A tablet works at level 20`() {
        val player = createPlayer(Tile(3100, 3672))

        breakTablet(player)

        assertTrue(player.tile in Areas["varrock_teleport"])
    }

    @Test
    fun `A tablet does nothing at level 21, and is kept`() {
        val player = createPlayer(Tile(3100, 3680))

        breakTablet(player)

        assertEquals(Tile(3100, 3680), player.tile)
        assertTrue(player.inventory.contains("varrock_teleport"))
    }

    @Test
    fun `A spell does nothing at level 21, and its runes are kept`() {
        val player = createPlayer(Tile(3100, 3680))
        player.levels.set(Skill.Magic, 25)
        player.inventory.add("law_rune", 1)
        player.inventory.add("air_rune", 3)
        player.inventory.add("fire_rune", 1)

        player.interfaceOption("modern_spellbook", "varrock_teleport", "Cast")
        tick(5)

        assertEquals(Tile(3100, 3680), player.tile)
        assertEquals(1, player.inventory.count("law_rune"))
    }

    private fun rubGlory(player: Player) {
        player.equipment.set(EquipSlot.Amulet.index, "amulet_of_glory_4")
        player.interfaceOption("worn_equipment", "amulet_slot", "*", optionIndex = 1, player.equipment[EquipSlot.Amulet.index])
        tick(5)
    }

    @Test
    fun `Jewellery works at level 30`() {
        val player = createPlayer(Tile(3100, 3752))

        rubGlory(player)

        assertTrue(player.tile in Areas["edgeville_teleport"])
        assertEquals("amulet_of_glory_3", player.equipment[EquipSlot.Amulet.index].id)
    }

    @Test
    fun `Jewellery does nothing at level 31, and keeps its charge`() {
        val player = createPlayer(Tile(3100, 3760))

        rubGlory(player)

        assertEquals(Tile(3100, 3760), player.tile)
        assertEquals("amulet_of_glory_4", player.equipment[EquipSlot.Amulet.index].id)
    }

    @Test
    fun `Tele Block stops a tablet anywhere`() {
        val player = createPlayer(Tile(3100, 3560))
        player.teleBlock(player, 100)

        breakTablet(player)

        assertEquals(Tile(3100, 3560), player.tile)
        assertTrue(player.inventory.contains("varrock_teleport"))
    }

    // A hit on a player is queued Strong for the interfaces it closes, and teleporting refused
    // while anything Strong was queued: a dragon breathing on a farmer every few ticks kept its
    // tablet and its glory from ever working, and it died with both.

    @Test
    fun `A hit on the way does not stop a tablet`() {
        val player = createPlayer(Tile(3100, 3560))
        player.damage(1, delay = 3)

        breakTablet(player)

        assertTrue(player.tile in Areas["varrock_teleport"])
    }

    @Test
    fun `A hit on the way does not stop jewellery`() {
        val player = createPlayer(Tile(3100, 3560))
        player.damage(1, delay = 3)

        rubGlory(player)

        assertTrue(player.tile in Areas["edgeville_teleport"])
    }

    @Test
    fun `Outside the Wilderness nothing changes`() {
        val player = createPlayer(Tile(3222, 3218))

        breakTablet(player)

        assertTrue(player.tile in Areas["varrock_teleport"])
    }
}
