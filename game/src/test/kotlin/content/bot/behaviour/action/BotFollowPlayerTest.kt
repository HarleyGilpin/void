package content.bot.behaviour.action

import content.bot.Bot
import content.bot.FakeBehaviour
import content.bot.FakeWorld
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.entity.combat.dead
import content.entity.combat.target
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.cache.definition.data.NPCDefinition
import world.gregs.voidps.engine.data.definition.NPCDefinitions
import world.gregs.voidps.engine.entity.character.mode.interact.PlayerOnNPCInteract
import world.gregs.voidps.engine.entity.character.npc.NPC
import world.gregs.voidps.engine.entity.character.npc.NPCs
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.Level
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import world.gregs.voidps.network.client.Instruction
import world.gregs.voidps.network.client.instruction.InteractNPC
import world.gregs.voidps.network.client.instruction.InteractPlayer
import world.gregs.voidps.type.Tile

class BotFollowPlayerTest {

    private lateinit var bot: Bot
    private lateinit var player: Player
    private lateinit var leader: Player
    private val sent = mutableListOf<Instruction>()
    private val world = FakeWorld(
        execute = { _, instruction ->
            sent.add(instruction)
            true
        },
    )

    private fun levelled(player: Player) {
        player.experience.player = player
        player.levels.link(player, PlayerLevels(player.experience))
        player.experience.set(Skill.Constitution, Level.experience(Skill.Constitution, 10))
        player.levels.set(Skill.Constitution, player.levels.getMax(Skill.Constitution))
    }

    /**
     * The world registers are global. These players are bare enough that any later test iterating
     * them would throw on a lateinit, so they are taken out again rather than left lying around.
     */
    @AfterEach
    fun tearDown() {
        Players.clear()
        NPCs.clear()
    }

    @BeforeEach
    fun setup() {
        NPCs.clear()
        Players.clear()
        sent.clear()
        player = Player(index = 1, accountName = "bot", tile = Tile(10, 10))
        leader = Player(index = 2, accountName = "leader", tile = Tile(11, 10))
        levelled(player)
        levelled(leader)
        Players.add(player)
        Players.add(leader)
        bot = Bot(player)
        player["bot"] = bot
        NPCDefinitions.set(arrayOf(NPCDefinition(options = arrayOf("Attack"))), mapOf("cow" to 0))
    }

    private fun cow(multi: Boolean = true): NPC {
        NPCs.add("cow", Tile(11, 11))
        NPCs.run()
        val npc = NPCs.indexed(NPCs.first().index)!!
        if (multi) {
            npc["in_multi_combat"] = true
        }
        return npc
    }

    private fun multi() {
        player["in_multi_combat"] = true
        leader["in_multi_combat"] = true
    }

    private fun action(assist: Boolean = true, ticks: Int = 100, assistTicks: Int = 100, retreatAt: Double = 0.5, leaderName: String = "") = BotFollowPlayer(leader.index, ticks, leaderName, assist, assistTicks, retreatAt)

    private fun update(action: BotFollowPlayer, frame: BehaviourFrame = BehaviourFrame(FakeBehaviour())) = action.update(bot, world, frame)

    @Test
    fun `A bot weighs in against what the player is fighting`() {
        multi()
        leader.target = cow()

        val state = update(action())

        assertEquals(BehaviourState.Running, state)
        assertTrue(sent.single() is InteractNPC)
    }

    @Test
    fun `A bot sets off as soon as the player clicks, before any blow lands`() {
        multi()
        val cow = cow()
        // The interaction a click sets, with the fight itself yet to start.
        leader.mode = mockk<PlayerOnNPCInteract>(relaxed = true).also {
            every { it.target } returns cow
            every { it.option } returns "Attack"
        }

        update(action())

        assertTrue(sent.single() is InteractNPC)
    }

    @Test
    fun `A bot outside a multi-combat area only follows`() {
        leader.target = cow(multi = false)

        update(action())

        assertTrue(sent.single() is InteractPlayer)
    }

    @Test
    fun `A bot does not weigh in when the player is fighting nothing`() {
        multi()

        update(action())

        assertTrue(sent.single() is InteractPlayer)
    }

    @Test
    fun `A dead target is left alone and following resumes`() {
        multi()
        val cow = cow()
        cow.dead = true
        leader.target = cow

        update(action())

        assertTrue(sent.single() is InteractPlayer)
    }

    @Test
    fun `The same fight is only joined once`() {
        multi()
        val cow = cow()
        leader.target = cow
        val action = action()

        update(action)
        player.target = cow
        update(action)

        assertEquals(1, sent.size)
    }

    @Test
    fun `Fighting is spent from the following rather than added to it`() {
        // Counting only the ticks it was not fighting meant a minute of coming along plus five of
        // helping out ran to six minutes, with the frame's timeout held at zero throughout.
        multi()
        leader.target = cow()
        val action = action(ticks = 2)
        val frame = BehaviourFrame(FakeBehaviour(), timeout = 90)

        assertEquals(BehaviourState.Running, update(action, frame))
        assertEquals(BehaviourState.Success, update(action, frame))
        // The frame's own timeout is still held down: it is a hard failure, and it would throw
        // away the activity underneath along with the following.
        assertEquals(0, frame.timeout)
    }

    @Test
    fun `A bot only spends so long fighting`() {
        multi()
        leader.target = cow()
        val action = action(assistTicks = 1)

        update(action)
        sent.clear()
        update(action)

        assertTrue(sent.single() is InteractPlayer)
    }

    @Test
    fun `A hurt bot stops following and looks after itself`() {
        multi()
        leader.target = cow()
        player.levels.set(Skill.Constitution, 1)

        assertEquals(BehaviourState.Success, update(action()))
        assertFalse(sent.any { it is InteractNPC })
    }

    @Test
    fun `A bot asked to come along mid swing waits rather than refusing`() {
        // Every interaction handler drops instructions while a delay is set, and a bot in combat
        // has one most ticks - so the click was refused and the whole following gave up.
        val refused = FakeWorld(execute = { _, _ -> false })

        val state = action().start(bot, refused, BehaviourFrame(FakeBehaviour()))

        assertEquals(BehaviourState.Running, state)
    }

    @Test
    fun `A following with nobody to follow gives up`() {
        val state = BotFollowPlayer(999, 100).start(bot, world, BehaviourFrame(FakeBehaviour()))

        assertTrue(state is BehaviourState.Failed)
    }

    @Test
    fun `A bot led into trouble stops following, fight or no fight`() {
        // Following holds the activity underneath, eating and all, so until this ends the bot has
        // no other way to look after itself - and being led somewhere is the likelier way in.
        player.levels.set(Skill.Constitution, 1)

        assertEquals(BehaviourState.Success, update(action()))
    }

    @Test
    fun `A following does not carry over to whoever is at that index next`() {
        // Indexes are handed out again once the world has cycled through them, and a following
        // lasts long enough to outlive a logout.
        assertEquals(BehaviourState.Success, update(action(leaderName = "somebody else")))
    }

    @Test
    fun `Assisting can be switched off`() {
        multi()
        leader.target = cow()

        update(action(assist = false))

        assertTrue(sent.single() is InteractPlayer)
    }
}
