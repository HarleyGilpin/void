package content.bot.behaviour.navigation

import WorldTest
import content.bot.behaviour.BotGameWorld
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.client.command.Commands
import world.gregs.voidps.engine.entity.character.player.PlayerRights
import world.gregs.voidps.engine.entity.character.player.rights
import world.gregs.voidps.engine.get
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ReloadNavGraphTest : WorldTest() {

    @Test
    fun `Reload nav replaces the graph bots use`() {
        val world = BotGameWorld()
        val before: NavigationGraph = get()
        assertSame(before, world.graph)
        val admin = createPlayer(name = "nav_admin")
        admin.rights = PlayerRights.Admin

        runTest { Commands.call(admin, "reload nav") }
        tick()

        val after: NavigationGraph = get()
        assertNotSame(before, after)
        assertSame(after, world.graph)
        assertTrue(after.nodeCount > 1)
    }
}
