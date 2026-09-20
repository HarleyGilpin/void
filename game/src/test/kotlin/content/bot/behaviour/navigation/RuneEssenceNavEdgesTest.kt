package content.bot.behaviour.navigation

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.area.Rectangle

/**
 * The route to the essence mine and back, as shipped.
 *
 * An essence bot at Varrock east bank has to find Aubury's teleport, and a bot with a full
 * inventory anywhere in the mine has to find the portal and then the bank. Whether each edge is
 * walkable is the pathfinder's business, checked in play; this checks the graph is joined up and
 * that the teleport edge is closed to a bot without the quest.
 */
class RuneEssenceNavEdgesTest {

    private val graph = NavigationGraph.loadGraph(listOf("../data/bot/varrock.nav-edges.toml", "../data/bot/rune_essence_mine.nav-edges.toml"), emptyList())

    private val mine = Rectangle(2880, 4800, 2943, 4863)

    private val bank = Rectangle(3250, 3416, 3257, 3424)

    private fun reaches(from: Tile, quest: Boolean, target: Rectangle): Boolean {
        val player = Player(tile = from)
        if (quest) {
            player.variables.set("rune_mysteries", "completed", false)
        }
        val starts = graph.startingPoints(player)
        assertTrue(starts.isNotEmpty(), "no node within reach of $from")
        return graph.find(player, mutableListOf(), starts) { node -> graph.tile(node) in target }
    }

    @Test
    fun `The bank joins up to the mine for a bot with the quest done`() {
        assertTrue(reaches(Tile(3254, 3422), quest = true, target = mine))
    }

    @Test
    fun `Without the quest the mine is out of reach`() {
        assertFalse(reaches(Tile(3254, 3422), quest = false, target = mine))
    }

    @Test
    fun `Anywhere on the ring joins back up to the bank`() {
        // Landing tiles off the collision map, the last the farthest from any node.
        for (tile in listOf(Tile(2910, 4832), Tile(2888, 4812), Tile(2931, 4853), Tile(2900, 4810), Tile(2925, 4820), Tile(2914, 4838))) {
            assertTrue(reaches(tile, quest = false, target = bank), "no way back to the bank from $tile")
        }
    }
}
