package content.bot.behaviour.navigation

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.area.Rectangle

/**
 * The Seers' Village graph as shipped: the bank to the flax field and back, and the Camelot
 * teleport spot to the bank, so a bot back from the exchange can find its way. Whether each edge
 * is walkable is the pathfinder's business, checked in play; this checks the graph is joined up.
 */
class SeersNavEdgesTest {

    private val graph = NavigationGraph.loadGraph(listOf("../data/area/kandarin/seers_village/seers_village.nav-edges.toml"), emptyList())

    private val bank = Rectangle(2721, 3489, 2730, 3494)

    private val flax = Rectangle(2737, 3437, 2751, 3452)

    private fun reaches(from: Tile, target: Rectangle): Boolean {
        val player = Player(tile = from)
        val starts = graph.startingPoints(player)
        assertTrue(starts.isNotEmpty(), "no node within reach of $from")
        return graph.find(player, mutableListOf(), starts) { node -> graph.tile(node) in target }
    }

    @Test
    fun `The bank joins up to the flax`() {
        assertTrue(reaches(Tile(2725, 3492), flax))
    }

    @Test
    fun `The flax joins back up to the bank`() {
        assertTrue(reaches(Tile(2744, 3444), bank))
    }

    @Test
    fun `The Camelot teleport spot joins up to the bank`() {
        assertTrue(reaches(Tile(2757, 3477), bank))
    }
}
