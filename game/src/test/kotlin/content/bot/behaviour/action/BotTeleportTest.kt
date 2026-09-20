package content.bot.behaviour.action

import KoinMock
import content.bot.Bot
import content.bot.FakeBehaviour
import content.bot.FakeWorld
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.koin.test.mock.declareMock
import org.rsmod.game.pathfinder.StepValidator
import org.rsmod.game.pathfinder.collision.CollisionStrategies
import world.gregs.voidps.engine.client.ui.closeInterfaces
import world.gregs.voidps.engine.data.definition.AreaDefinition
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.area.Rectangle

class BotTeleportTest : KoinMock() {

    private lateinit var bot: Bot
    private lateinit var player: Player
    private val varrock = Rectangle(3210, 3424, 3216, 3430)

    @BeforeEach
    fun setup() {
        player = Player(tile = Tile(3000, 3000))
        // The cast closes whatever is open first, which drags in client scripts and font tables;
        // none of that is what is being tested, so the closing is stubbed out whole.
        player.interfaces = mockk(relaxed = true)
        mockkStatic("world.gregs.voidps.engine.client.ui.InterfacesKt")
        every { player.closeInterfaces() } returns true
        // Landing picks a free tile in the area, which asks the player how it collides and the
        // step validator whether that tile is free.
        player.collision = CollisionStrategies.Normal
        declareMock<StepValidator> {
            every { canTravel(any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        }
        bot = Bot(player)
        Areas.set(mapOf("varrock_teleport" to AreaDefinition(name = "varrock_teleport", area = varrock)))
    }

    private fun frame() = BehaviourFrame(FakeBehaviour())

    @Test
    fun `A bot casts the spell and waits the cast out`() {
        val state = BotTeleport("varrock_teleport").start(bot, FakeWorld(), frame())

        // Queued rather than instant, through the same code as a click, and without naming a
        // spell - which is what leaves the runes out of it.
        assertTrue(player.queue.contains("teleport"))
        assertTrue(state is BehaviourState.Wait, state.toString())
    }

    @Test
    fun `A bot already there has nothing to do`() {
        player.tile = Tile(3212, 3426)

        assertEquals(BehaviourState.Success, BotTeleport("varrock_teleport").start(bot, FakeWorld(), frame()))
    }

    @Test
    fun `Landing ends it`() {
        val action = BotTeleport("varrock_teleport")
        action.start(bot, FakeWorld(), frame())
        player.tile = Tile(3212, 3426)

        assertEquals(BehaviourState.Success, action.update(bot, FakeWorld(), frame()))
    }

    @Test
    fun `A cast under way is not stacked with another`() {
        val action = BotTeleport("varrock_teleport")
        action.start(bot, FakeWorld(), frame())

        assertEquals(BehaviourState.Running, action.update(bot, FakeWorld(), frame()))
    }

    @Test
    fun `An unknown destination fails rather than casting`() {
        assertTrue(BotTeleport("nowhere").start(bot, FakeWorld(), frame()) is BehaviourState.Failed)
    }
}
