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
import world.gregs.voidps.engine.data.definition.AreaDefinition
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.type.Area
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.area.Rectangle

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
    fun `A bot refused the spell does not go`() {
        // What refuses is Teleport.takeOff, the handlers a click goes through - the tutorial, a
        // random event, a quest disguise - rather than the bot's own copy of the half hour, which
        // is what let bots out of all the rest of them. Stubbed here rather than registered,
        // since that registry is global and a unit test has no business emptying it.
        val state = update(BotHomeTeleport(allowed = { false }))

        assertTrue(state is BehaviourState.Failed)
    }
}
