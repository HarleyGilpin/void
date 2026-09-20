package content.bot.behaviour.action

import content.bot.Bot
import content.bot.FakeBehaviour
import content.bot.FakeWorld
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.client.variable.start
import world.gregs.voidps.engine.data.definition.AreaDefinition
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.timer.epochSeconds
import world.gregs.voidps.type.Area
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.area.Rectangle
import java.util.concurrent.TimeUnit

class BotHomeTeleportTest {

    private lateinit var bot: Bot
    private lateinit var player: Player

    private val home: Area = Rectangle(3220, 3218, 3224, 3222)

    @BeforeEach
    fun setup() {
        player = Player(tile = Tile(3000, 3000))
        bot = Bot(player)
        Areas.set(mapOf("lumbridge_teleport" to AreaDefinition(name = "lumbridge_teleport", area = home)))
    }

    private fun update(action: BotHomeTeleport) = action.start(bot, FakeWorld(), BehaviourFrame(FakeBehaviour()))

    @Test
    fun `A bot already home has nothing to do`() {
        player.tile = Tile(3221, 3219)

        assertEquals(BehaviourState.Success, update(BotHomeTeleport()))
    }

    @Test
    fun `A stranded bot casts the spell and waits it out`() {
        val state = update(BotHomeTeleport())

        assertEquals(BehaviourState.Running, state)
        // The cast is queued rather than instant, exactly as a player's is.
        assertTrue(player.queue.contains("home_teleport"))
    }

    @Test
    fun `A bot that went home recently cannot go again`() {
        player.start("home_teleport_timeout", TimeUnit.MINUTES.toSeconds(30).toInt(), epochSeconds())

        val state = update(BotHomeTeleport())

        assertTrue(state is BehaviourState.Failed)
    }
}
