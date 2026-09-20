package content.bot.ai

import FakeRandom
import content.bot.Bot
import content.bot.behaviour.activity.BotActivity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.type.setRandom
import java.io.File
import kotlin.random.Random

class WeightedActivitySelectorTest {

    @TempDir
    lateinit var directory: File

    private var now = 0

    private val activities = mapOf(
        "mine_copper" to "mining",
        "mine_tin" to "mining",
        "chop_trees" to "woodcutting",
        "catch_shrimp" to "fishing",
        "kill_rats" to "attack",
        "kill_cows" to "strength",
    )

    @BeforeEach
    fun setup() {
        now = 0
        BotAiLog.enabled = false
        // A real generator: these tests are about the shape of a distribution, not one draw.
        val source = Random(42)
        setRandom(object : FakeRandom() {
            override fun nextInt(until: Int) = source.nextInt(until)
            override fun nextInt(from: Int, until: Int) = source.nextInt(from, until)
            override fun nextDouble() = source.nextDouble()
            override fun nextFloat() = source.nextFloat()
        })
    }

    private fun descriptions(chain: String, archetype: String): ActivityDescriptions {
        val file = File(directory, "descriptions.toml")
        file.writeText(
            activities.entries.joinToString("\n") { (id, skill) ->
                val area = if (id.startsWith("kill")) "fields" else "town"
                val next = if (id == "mine_copper" && chain.isNotEmpty()) "\nchain = \"$chain\"" else ""
                "[$id]\ntext = \"$id\"\narea = \"$area\"\nskill = \"$skill\"$next"
            },
        )
        val archetypes = File(directory, "archetypes.toml")
        // One personality per selector, so a draw can only be that one and the test is about the
        // weights rather than about which archetype the spawn happened to roll.
        archetypes.writeText("[$archetype]\ntext = \"plays\"\nweight = 1")
        return ActivityDescriptions().load(file.absolutePath, archetypes.absolutePath)
    }

    private fun weights(contents: String): ActivityWeights {
        val file = File(directory, "weights.toml")
        file.writeText(contents)
        return ActivityWeights().load(file.absolutePath)
    }

    private val table = """
        [fighter]
        attack = 300
        strength = 300
        mining = 40
        woodcutting = 40
        fishing = 40
        stick_minutes = [5, 25]

        [skiller]
        mining = 300
        woodcutting = 300
        fishing = 300
        attack = 20
        strength = 20
        stick_minutes = [5, 25]

        [grinder]
        mining = 100
        stick_minutes = [30, 90]

        [factors]
        same_area = 100
        chain = 400
        repeat = 25
        recent = 50
    """.trimIndent()

    private fun candidates(vararg ids: String) = ids.map { BotActivity(it, capacity = 1) }

    private fun bot(name: String = "bot"): Bot = Bot(Player(accountName = name))

    private fun selector(archetype: String = "fighter", chain: String = "", contents: String = table) = WeightedActivitySelector(descriptions(chain, archetype), weights(contents)) { now }

    /** Draw many times over, each from a fresh bot, so only the preferences differ. */
    private fun draws(selector: WeightedActivitySelector, count: Int = 400): Map<String, Int> {
        val counts = mutableMapOf<String, Int>()
        repeat(count) { index ->
            val bot = bot("bot$index")
            selector.added(bot)
            val chosen = selector.select(bot, candidates("mine_copper", "chop_trees", "catch_shrimp", "kill_rats", "kill_cows"), null)
            counts[chosen!!.id] = (counts[chosen.id] ?: 0) + 1
            selector.removed(bot)
        }
        return counts
    }

    private fun combat(counts: Map<String, Int>) = (counts["kill_rats"] ?: 0) + (counts["kill_cows"] ?: 0)

    @Test
    fun `A fighter fights far more often than a skiller does`() {
        val fighter = combat(draws(selector("fighter")))
        val skiller = combat(draws(selector("skiller")))

        assertTrue(fighter > skiller * 2, "fighter picked combat $fighter times, skiller $skiller")
    }

    @Test
    fun `Every sort of player still does everything sometimes`() {
        val counts = draws(selector("fighter"))

        assertEquals(activities.keys - "mine_tin", counts.keys)
    }

    @Test
    fun `What a player would do next is the likeliest follow-on`() {
        val selector = selector(chain = "catch_shrimp")
        val counts = mutableMapOf<String, Int>()
        repeat(400) { index ->
            val bot = bot("bot$index")
            selector.added(bot)
            val previous = BotActivity("mine_copper", capacity = 1)
            // Past its boredom clock, so it reconsiders rather than carrying on.
            val chosen = selector.select(bot, candidates("mine_copper", "chop_trees", "catch_shrimp"), previous)
            counts[chosen!!.id] = (counts[chosen.id] ?: 0) + 1
            selector.removed(bot)
        }

        assertEquals("catch_shrimp", counts.maxByOrNull { it.value }!!.key, counts.toString())
    }

    @Test
    fun `A bot keeps at something until it gets bored, then reconsiders`() {
        val selector = selector()
        val bot = bot()
        selector.added(bot)
        val all = candidates("mine_copper", "chop_trees", "catch_shrimp", "kill_rats", "kill_cows")
        val first = selector.select(bot, all, null)!!

        // Well inside the shortest anyone stays with anything.
        now = 100
        assertEquals(first, selector.select(bot, all, first))

        // Past the longest.
        now = 100_000
        val choices = (1..40).map { selector.select(bot, all, first)!!.id }
        assertTrue(choices.any { it != first.id }, "never reconsidered: $choices")
    }

    @Test
    fun `Landing on the same activity again winds the clock back up`() {
        // The common case for a grinder: the window expires, it reconsiders, and it picks the very
        // thing it was already doing. Leaving the clock expired then re-drew every call.
        val selector = selector("grinder", contents = table)
        val bot = bot()
        selector.added(bot)
        val only = candidates("mine_copper")
        val first = selector.select(bot, only, null)!!

        now = 100_000
        assertEquals(first, selector.select(bot, only, first))

        // One tick later it should be holding on again, not reconsidering.
        now += 1
        val all = candidates("mine_copper", "chop_trees", "catch_shrimp", "kill_rats", "kill_cows")
        repeat(40) { assertEquals(first, selector.select(bot, all, first)) }
    }

    @Test
    fun `Only ever picks from what it was given`() {
        val selector = selector()
        val bot = bot()
        selector.added(bot)
        val only = candidates("chop_trees")

        repeat(20) { assertEquals("chop_trees", selector.select(bot, only, null)!!.id) }
    }

    @Test
    fun `Nothing to do is nothing to pick`() {
        val selector = selector()
        val bot = bot()
        selector.added(bot)

        assertNull(selector.select(bot, emptyList(), null))
    }

    @Test
    fun `An archetype that wants none of this picks none of it`() {
        // `other_skills = 0` is the one way of saying "not this sort of player". Falling through
        // to a uniform draw over everything when it ruled everything out was the opposite of it.
        val fussy = """
            [hermit]
            other_skills = 0
            stick_minutes = [5, 25]
        """.trimIndent()
        val selector = selector(archetype = "hermit", contents = fussy)
        val bot = bot()
        selector.added(bot)

        assertNull(selector.select(bot, candidates("mine_copper", "chop_trees"), null))
    }

    @Test
    fun `A sort given at spawn is kept, and a sort weighted nothing is never rolled`() {
        val file = File(directory, "descriptions.toml")
        file.writeText("[mine_copper]\ntext = \"mine copper\"\nskill = \"mining\"")
        val archetypes = File(directory, "archetypes.toml")
        archetypes.writeText("[grinder]\ntext = \"plays\"\nweight = 1\n\n[essence_miner]\ntext = \"mines essence\"\nweight = 0")
        val selector = WeightedActivitySelector(ActivityDescriptions().load(file.absolutePath, archetypes.absolutePath), weights(table)) { now }
        val made = bot("made").also { it.archetype = "essence_miner" }

        selector.added(made)

        assertEquals("essence_miner", made.archetype)
        repeat(50) { index ->
            val rolled = bot("rolled$index")
            selector.added(rolled)
            assertEquals("grinder", rolled.archetype)
            selector.removed(rolled)
        }
    }

    @Test
    fun `A sort that names activities rather than skills does only those`() {
        val only = """
            [essence_miner]
            mine_copper = 100
            mining = 0
            other_skills = 0
            stick_minutes = [5, 25]
        """.trimIndent()
        val selector = selector(archetype = "essence_miner", contents = only)
        val bot = bot()
        selector.added(bot)

        repeat(30) {
            assertEquals("mine_copper", selector.select(bot, candidates("mine_copper", "mine_tin", "chop_trees"), null)!!.id)
        }
    }

    @Test
    fun `A bot is told which sort it is`() {
        val selector = selector("grinder")
        val bot = bot()

        selector.added(bot)

        assertEquals("grinder", bot.archetype)
    }

    @Test
    fun `A bot never added is still given something`() {
        val selector = selector()

        assertEquals("chop_trees", selector.select(bot(), candidates("chop_trees"), null)!!.id)
    }
}
