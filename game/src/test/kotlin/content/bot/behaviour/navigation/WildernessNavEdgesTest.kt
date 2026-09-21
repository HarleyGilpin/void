package content.bot.behaviour.navigation

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.area.Rectangle

/**
 * The low-level Wilderness graph as shipped, joined to Varrock's: both banks to both dragon
 * fields and back, and the exchange to Edgeville. Whether each leg is walkable and each ditch
 * crossing lands where its edge says is the pathfinder's business, checked in play.
 */
class WildernessNavEdgesTest {

    private val graph = NavigationGraph.loadGraph(listOf("../data/bot/varrock.nav-edges.toml", "../data/bot/wilderness.nav-edges.toml"), emptyList())

    private val west = Rectangle(2966, 3604, 2990, 3628)

    private val east = Rectangle(3325, 3668, 3355, 3712)

    private val eastExit = Rectangle(3325, 3672, 3355, 3679)

    private val edgevilleBank = Rectangle(3090, 3487, 3098, 3500)

    private val varrockEastBank = Rectangle(3250, 3416, 3257, 3424)

    private fun reaches(from: Tile, target: Rectangle): Boolean {
        val player = Player(tile = from)
        val starts = graph.startingPoints(player)
        assertTrue(starts.isNotEmpty(), "no node within reach of $from")
        return graph.find(player, mutableListOf(), starts) { node -> graph.tile(node) in target }
    }

    @Test
    fun `Edgeville bank joins up to the west dragons and back`() {
        assertTrue(reaches(Tile(3094, 3492), west))
        assertTrue(reaches(Tile(2978, 3615), edgevilleBank))
    }

    @Test
    fun `The exchange joins up to the east dragons, and the field back to Varrock east bank`() {
        assertTrue(reaches(Tile(3164, 3486), east))
        assertTrue(reaches(Tile(3339, 3690), varrockEastBank))
    }

    @Test
    fun `The east field reaches the level 20 band on its way out`() {
        assertTrue(reaches(Tile(3339, 3690), eastExit))
    }

    @Test
    fun `The exchange does not walk to Edgeville bank, a glory being the way home`() {
        // The route taken off the map crossed Varrock's west wall, and a west bot wears a glory.
        assertFalse(reaches(Tile(3164, 3486), edgevilleBank))
    }

    @Test
    fun `Varrock east bank reaches the east dragons`() {
        assertTrue(reaches(Tile(3254, 3422), east))
    }
}
