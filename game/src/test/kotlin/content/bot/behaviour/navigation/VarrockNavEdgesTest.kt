package content.bot.behaviour.navigation

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.area.Rectangle

/**
 * The shipped Varrock graph, as loaded, rather than one built by hand.
 *
 * A bot sent to sell at the exchange lands on the teleport tile and has to find a chain of edges
 * to the clerks. The edges were added by reading coordinates off a map; a typo in one leaves a bot
 * that can only reach the exchange on foot from Lumbridge, which shows up in play as a bot standing
 * on the teleport spot. Whether each edge is actually walkable is the pathfinder's business and is
 * checked in play; this checks the graph is joined up.
 */
class VarrockNavEdgesTest {

    private val graph = NavigationGraph.loadGraph(listOf("../data/bot/varrock.nav-edges.toml"), emptyList())

    /** The exchange floor around the clerks. */
    private val exchange = Rectangle(3145, 3469, 3189, 3513)

    @Test
    fun `The teleport spot joins up to the exchange`() {
        val player = Player(tile = Tile(3213, 3428))
        val starts = graph.startingPoints(player)
        assertTrue(starts.isNotEmpty(), "no node within reach of the teleport tile")

        val route = mutableListOf<Int>()
        val found = graph.find(player, route, starts) { node -> graph.tile(node) in exchange }

        assertTrue(found, "no chain of edges from the teleport tile to the exchange")
        assertTrue(route.isNotEmpty())
    }

    @Test
    fun `The exchange joins back up to the west bank`() {
        val player = Player(tile = Tile(3164, 3486))
        val starts = graph.startingPoints(player)
        val bank = Rectangle(3179, 3432, 3194, 3446)

        val found = graph.find(player, mutableListOf(), starts) { node -> graph.tile(node) in bank }

        assertTrue(found, "a bot that sold up cannot get back to the bank on foot")
    }
}
