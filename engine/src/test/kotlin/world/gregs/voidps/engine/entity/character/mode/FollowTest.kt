package world.gregs.voidps.engine.entity.character.mode

import io.mockk.every
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.koin.test.mock.declareMock
import org.rsmod.game.pathfinder.LineValidator
import org.rsmod.game.pathfinder.PathFinder
import org.rsmod.game.pathfinder.Route
import org.rsmod.game.pathfinder.RouteCoordinates
import org.rsmod.game.pathfinder.StepValidator
import org.rsmod.game.pathfinder.collision.CollisionStrategies
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack
import world.gregs.voidps.engine.script.KoinMock
import world.gregs.voidps.type.Tile

internal class FollowTest : KoinMock() {

    private lateinit var player: Player
    private lateinit var leader: Player
    private lateinit var stepValidator: StepValidator

    @BeforeEach
    fun setup() {
        player = Player(index = 1, tile = Tile(5, 5))
        player.collision = CollisionStrategies.Normal
        player.inventories.normalStack = ItemDependentStack
        player.inventories.player = player
        player.inventories.validItemRule = ValidItemRestriction()
        leader = Player(index = 2, tile = Tile(10, 10))
        // Where the leader was standing last tick, which is the tile a follower walks onto. The
        // reset task sets this every tick from the target's previous tile.
        leader.steps.follow = Tile(6, 5)
        Areas.clear()
        declareMock<PathFinder> {
            every { findPath(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns Route(
                listOf(RouteCoordinates(6, 6)),
                alternative = false,
                success = true,
            )
        }
        stepValidator = declareMock {
            every { canTravel(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        }
        declareMock<LineValidator> {}
    }

    private fun blocked(blocked: Boolean) {
        every { stepValidator.canTravel(any(), any(), any(), any(), any(), any(), any(), any()) } returns !blocked
    }

    @Test
    fun `A follower whose way is blocked for a tick picks it up again`() {
        // Every step queued is thrown away when one is refused, so a follower that walks into a
        // doorway, a table, or another bot has an empty queue and nothing to recalculate it.
        val follow = Follow(player, leader)
        blocked(true)
        follow.tick()
        assertTrue(player.steps.isEmpty())
        assertFalse(player.visuals.moved)

        blocked(false)
        follow.tick()

        assertTrue(player.visuals.moved, "still standing still a tick after the way was clear")
    }
}
