package content.bot.ai

import content.bot.Bot
import content.bot.BotManager
import content.bot.FakeWorld
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.action.BotWait
import content.bot.behaviour.activity.BotActivity
import content.bot.behaviour.condition.BotSkillLevel
import content.bot.bot
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.entity.World
import world.gregs.voidps.engine.entity.character.mode.EmptyMode
import world.gregs.voidps.engine.entity.character.mode.Follow
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import java.io.File

class BotOrdersTest {

    @TempDir
    lateinit var directory: File

    private val players = mutableMapOf<String, Player>()
    private var index = 0
    private lateinit var leader: Player

    private val mine = BotActivity("mine", 1, 50, listOf(BotSkillLevel(Skill.Mining, 50)), emptyList(), listOf(BotWait(1)))
    private val fish = BotActivity("fish", 1, 50, emptyList(), emptyList(), listOf(BotWait(1)))
    private val settings = JevSettings(chatEnabled = true)

    private lateinit var manager: BotManager
    private lateinit var orders: GameBotOrders

    private fun bot(name: String): Player = Player(index = ++index, accountName = name).also {
        it.experience.player = it
        it.levels.link(it, PlayerLevels(it.experience))
        it["bot"] = Bot(it)
        it.bot.available.addAll(listOf(mine.id, fish.id))
        players[name] = it
        manager.add(it.bot)
        World.clearQueue("bot_order_$name")
        World.clearQueue("bot_follow_$name")
        World.clearQueue("bot_unfollow_$name")
    }

    /** A real Follow needs the pathfinder from Koin; only its target matters here. */
    private fun following(target: Player): Follow = mockk<Follow>(relaxed = true).also { every { it.target } returns target }

    /** The queued work runs on a later tick, as it does in the loop. */
    private fun drain() {
        GameLoop.tick++
        World.run()
    }

    /**
     * The game tick is global and nothing else puts it back.
     *
     * These tests rewind it to drive timers, while [WorldTest] only ever advances it, so a class
     * that leaves it rewound strands every absolute tick a later test is holding.
     */
    private var ticks = 0

    @AfterEach
    fun restoreTick() {
        GameLoop.tick = ticks
    }

    @BeforeEach
    fun setup() {
        ticks = maxOf(ticks, GameLoop.tick)
        BotAiLog.enabled = false
        GameLoop.tick = 0
        index = 0
        players.clear()
        manager = BotManager(mutableMapOf(mine.id to mine, fish.id to fish), world = FakeWorld())
        val file = File(directory, "descriptions.toml")
        file.writeText("[mine]\ntext = \"mine copper\"\n[fish]\ntext = \"catch shrimp\"")
        val descriptions = ActivityDescriptions().load(file.absolutePath, File(directory, "none.toml").absolutePath)
        orders = GameBotOrders(manager, descriptions, settings) { name -> players[name] }
        leader = Player(index = ++index, accountName = LEADER)
    }

    @Test
    fun `Only described activities can be asked for`() {
        assertEquals(setOf("fish", "mine"), orders.activities.keys.toSet())
    }

    @Test
    fun `A bot takes the best ranked activity it can actually do`() {
        val bot = bot("Digger")

        orders.activity(listOf(bot.accountName), listOf(mine.id, fish.id), 100, "go mine")
        drain()

        assertEquals(fish.id, bot.bot.ordered)
    }

    @Test
    fun `A bot that can do none of them is left alone`() {
        val bot = bot("Digger")

        orders.activity(listOf(bot.accountName), listOf(mine.id), 100, "go mine")
        drain()

        assertNull(bot.bot.ordered)
    }

    @Test
    fun `A bot holding a fixed role ignores orders`() {
        val bot = bot("Warrior")
        bot.bot.pinned = "clan_wars"

        orders.activity(listOf(bot.accountName), listOf(fish.id), 100, "go fish")
        drain()

        assertNull(bot.bot.ordered)
    }

    @Test
    fun `One order reaches every bot it was given`() {
        val first = bot("One")
        val second = bot("Two")

        orders.activity(listOf(first.accountName, second.accountName), listOf(fish.id), 100, "everyone fish")
        drain()

        assertEquals(fish.id, first.bot.ordered)
        assertEquals(fish.id, second.bot.ordered)
    }

    @Test
    fun `Following is pushed on top of what the bot was doing`() {
        val bot = bot("Tagalong")
        manager.tick(bot.bot)

        orders.follow(listOf(bot.accountName), 7, LEADER, "follow me")
        drain()

        assertEquals("follow_player", bot.bot.frames.peek().behaviour.id)
        assertEquals(fish.id, bot.bot.frames.first().behaviour.id)
    }

    @Test
    fun `Being called off ends the following and nothing else`() {
        val bot = bot("Tagalong")
        manager.tick(bot.bot)
        orders.follow(listOf(bot.accountName), 7, LEADER, "follow me")
        drain()

        orders.stopFollowing(7, LEADER, "go away")
        drain()

        assertEquals(BehaviourState.Success, bot.bot.frames.peek().state)
        assertEquals(fish.id, bot.bot.frames.first().behaviour.id)
    }

    @Test
    fun `A bot that came along takes that player's later instructions`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), 7, LEADER, "follow me")
        drain()

        assertEquals(listOf(bot.accountName), orders.led(LEADER))
    }

    @Test
    fun `Somebody else's bots are not yours to instruct`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), 7, LEADER, "follow me")
        drain()

        assertEquals(emptyList<String>(), orders.led("Someone else"))
    }

    @Test
    fun `The arrangement outlives the following itself`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), 7, LEADER, "follow me")
        drain()

        GameLoop.tick += settings.chatFollowTicks + 1

        assertEquals(listOf(bot.accountName), orders.led(LEADER))
    }

    @Test
    fun `The arrangement runs out eventually`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), 7, LEADER, "follow me")
        drain()

        GameLoop.tick += settings.chatLeaderTicks + 1

        assertEquals(emptyList<String>(), orders.led(LEADER))
    }

    @Test
    fun `Being told to leave somebody alone ends the arrangement`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), 7, LEADER, "follow me")
        drain()

        orders.stopFollowing(7, LEADER, "leave me alone")
        drain()

        assertEquals(emptyList<String>(), orders.led(LEADER))
    }

    @Test
    fun `Asking twice does not pile up a second following`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), leader.index, LEADER, "follow me")
        drain()

        orders.follow(listOf(bot.accountName), leader.index, LEADER, "everyone follow me")
        drain()

        assertEquals(1, bot.bot.frames.count { it.behaviour.id == "follow_player" })
    }

    @Test
    fun `Asking again gives the following its full time back`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), leader.index, LEADER, "follow me")
        drain()
        val frame = bot.bot.frames.first { it.behaviour.id == "follow_player" }
        frame.timeout = 90

        orders.follow(listOf(bot.accountName), leader.index, LEADER, "follow me")
        drain()

        assertEquals(0, frame.timeout)
    }

    @Test
    fun `Being called off stops the walking, not only the behaviour`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), leader.index, LEADER, "follow me")
        drain()
        bot.mode = following(leader)

        orders.stopFollowing(leader.index, LEADER, "stop following me")
        drain()

        assertEquals(EmptyMode, bot.mode)
    }

    @Test
    fun `Being sent off somewhere stops the walking`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), leader.index, LEADER, "follow me")
        drain()
        bot.mode = following(leader)

        orders.activity(listOf(bot.accountName), listOf(fish.id), 100, "go fish")
        drain()

        assertEquals(EmptyMode, bot.mode)
    }

    @Test
    fun `Somebody else's following is left alone`() {
        val bot = bot("Tagalong")
        val other = bot("Bystander")
        orders.follow(listOf(bot.accountName), leader.index, LEADER, "follow me")
        drain()
        bot.mode = following(other)

        orders.stopFollowing(leader.index, LEADER, "stop following me")
        drain()

        assertTrue(bot.mode is Follow)
    }

    @Test
    fun `Bots following somebody else carry on`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), 7, LEADER, "follow me")
        drain()

        orders.stopFollowing(8, "Someone else", "go away")
        drain()

        assertEquals(BehaviourState.Pending, bot.bot.frames.peek().state)
    }

    @Test
    fun `A following that has run its course is forgotten`() {
        val bot = bot("Tagalong")
        orders.follow(listOf(bot.accountName), 7, LEADER, "follow me")
        drain()

        GameLoop.tick += settings.chatFollowTicks + 1
        orders.stopFollowing(7, LEADER, "go away")
        drain()

        assertEquals(BehaviourState.Pending, bot.bot.frames.peek().state)
    }

    private companion object {
        const val LEADER = "Human"
    }
}
