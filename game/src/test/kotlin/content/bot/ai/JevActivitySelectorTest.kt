package content.bot.ai

import FakeRandom
import content.bot.Bot
import content.bot.behaviour.action.BotWait
import content.bot.behaviour.activity.BotActivity
import content.bot.behaviour.condition.BotSkillLevel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.cache.config.data.InventoryDefinition
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack
import world.gregs.voidps.type.setRandom

class JevActivitySelectorTest {

    private lateinit var client: FakeJevClient
    private lateinit var selector: JevActivitySelector

    private val mine = activity("lumbridge_copper_mining")
    private val chop = activity("draynor_willow_trees")
    private val fish = activity("lumbridge_crayfish")

    private fun activity(id: String, vararg requires: BotSkillLevel) = BotActivity(id, 1, 50, requires.toList(), actions = listOf(BotWait(1)))

    private fun bot(name: String = "bot"): Bot {
        val player = Player(accountName = name)
        player.experience.player = player
        player.levels.link(player, PlayerLevels(player.experience))
        player.inventories.validItemRule = ValidItemRestriction()
        player.inventories.player = player
        player.inventories.normalStack = ItemDependentStack
        player.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        return Bot(player)
    }

    private fun settings() = JevSettings(
        planTtlTicks = 500,
        minIntervalTicks = 75,
        maxCandidates = 40,
        useAreaSignal = false,
    )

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
        GameLoop.tick = 0
        setRandom(object : FakeRandom() {
            override fun nextInt(until: Int) = 0
            override fun nextDouble() = 0.0
        })
        client = FakeJevClient()
        selector = JevActivitySelector(client, ActivityDescriptions(), settings())
    }

    /** Deliver a plan for [bot] and move it onto the selector's cache, as a tick would. */
    private fun plan(answers: JevAnswers) {
        client.respond(answers)
        selector.tick()
    }

    @Test
    fun `An unknown bot falls back to the random choice`() {
        assertSame(mine, selector.select(bot(), listOf(mine, chop), null))
    }

    @Test
    fun `The first decision has no plan yet and falls back`() {
        val bot = bot()
        selector.added(bot)

        assertSame(mine, selector.select(bot, listOf(mine, chop), null))
    }

    @Test
    fun `A request is sent once a bot needs a decision`() {
        val bot = bot()
        selector.added(bot)

        selector.select(bot, listOf(mine, chop), null)

        assertEquals(1, client.requests.size)
        val criteria = (client.requests.first().questions["activity"] as Question.Choice).criteria
        assertEquals(setOf("lumbridge_copper_mining", "draynor_willow_trees"), criteria.keys)
    }

    @Test
    fun `A delivered plan decides the next activity`() {
        val bot = bot()
        selector.added(bot)
        selector.select(bot, listOf(mine, chop), null)
        plan(client.answers(mapOf("draynor_willow_trees" to 1.0)))

        GameLoop.tick = 200

        assertSame(chop, selector.select(bot, listOf(mine, chop), null))
    }

    @Test
    fun `Only offered activities can be chosen`() {
        val bot = bot()
        selector.added(bot)
        selector.select(bot, listOf(mine, chop), null)
        // A response naming something that was never offered must not be able to assign it.
        plan(client.answers(mapOf("lumbridge_crayfish" to 1.0)))

        GameLoop.tick = 200
        val chosen = selector.select(bot, listOf(mine, chop), null)

        assertTrue(chosen == mine || chosen == chop)
    }

    @Test
    fun `A plan whose activities are no longer candidates falls back`() {
        val bot = bot()
        selector.added(bot)
        selector.select(bot, listOf(mine, chop), null)
        plan(client.answers(mapOf("draynor_willow_trees" to 1.0)))

        GameLoop.tick = 200

        assertSame(fish, selector.select(bot, listOf(fish), null))
    }

    @Test
    fun `A stale plan is not used`() {
        val bot = bot()
        selector.added(bot)
        selector.select(bot, listOf(mine, chop), null)
        plan(client.answers(mapOf("draynor_willow_trees" to 1.0)))

        GameLoop.tick = 5000

        assertSame(mine, selector.select(bot, listOf(mine, chop), null))
    }

    @Test
    fun `Stickiness holds the previous activity then releases it`() {
        val bot = bot()
        selector.added(bot)
        selector.select(bot, listOf(mine, chop), null)
        plan(client.answers(mapOf("draynor_willow_trees" to 1.0), score = 2.0))

        GameLoop.tick = 100
        assertSame(mine, selector.select(bot, listOf(mine, chop), mine), "within the budget")

        GameLoop.tick = 3000
        assertSame(mine, selector.select(bot, listOf(mine, chop), mine), "budget expired, plan now stale")
    }

    @Test
    fun `Requests respect the per bot cooldown`() {
        val bot = bot()
        selector.added(bot)

        selector.select(bot, listOf(mine, chop), null)
        GameLoop.tick = 10
        selector.select(bot, listOf(mine, chop), null)

        assertEquals(1, client.requests.size)

        GameLoop.tick = 100
        selector.select(bot, listOf(mine, chop), null)

        assertEquals(2, client.requests.size)
    }

    @Test
    fun `Only skills an offered activity requires are described`() {
        val bot = bot()
        selector.added(bot)

        selector.select(bot, listOf(activity("mine_iron", BotSkillLevel(Skill.Mining, min = 15))), null)

        val skills = client.requests.first().state["skills"] as Map<*, *>
        assertEquals(setOf("mining"), skills.keys)
    }

    @Test
    fun `Candidates beyond the cap are not offered`() {
        selector = JevActivitySelector(client, ActivityDescriptions(), JevSettings(maxCandidates = 2, useAreaSignal = false))
        val bot = bot()
        selector.added(bot)

        selector.select(bot, listOf(mine, chop, fish), null)

        assertEquals(2, (client.requests.first().questions["activity"] as Question.Choice).criteria.size)
    }

    @Test
    fun `A removed bot is forgotten so memory does not leak`() {
        val bot = bot()
        selector.added(bot)
        selector.select(bot, listOf(mine, chop), null)
        selector.removed(bot)

        plan(client.answers(mapOf("draynor_willow_trees" to 1.0)))
        GameLoop.tick = 200

        // Back to the unknown-bot path: the plan was discarded with the memory.
        assertSame(mine, selector.select(bot, listOf(mine, chop), null))
    }

    @Test
    fun `An empty candidate list yields null rather than a request`() {
        val bot = bot()
        selector.added(bot)

        assertNull(selector.select(bot, emptyList(), null))
        assertTrue(client.requests.isEmpty())
    }

    @Test
    fun `A response with no usable distribution still honours the choice it made`() {
        val bot = bot()
        selector.added(bot)
        selector.select(bot, listOf(mine, chop), null)
        client.respond(JevAnswers(mapOf("activity" to JevAnswer(choice = "draynor_willow_trees"))))
        selector.tick()

        GameLoop.tick = 200

        assertSame(chop, selector.select(bot, listOf(mine, chop), null))
    }
}
