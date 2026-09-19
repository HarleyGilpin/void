package content.bot.ai

import FakeRandom
import content.bot.Bot
import content.bot.behaviour.action.BotWait
import content.bot.behaviour.activity.BotActivity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.type.random
import world.gregs.voidps.type.setRandom

/**
 * [RandomActivitySelector] must reproduce the expression it replaced in `BotManager.assignRandom`:
 *
 *     if (hasRequirements(bot, bot.previous)) bot.previous!!
 *     else bot.available.filter { ... }.randomOrNull(random)?.let { activities[it] }
 */
class RandomActivitySelectorTest {

    private val selector = RandomActivitySelector()

    private fun bot() = Bot(Player(accountName = "bot"))

    private fun activity(id: String) = BotActivity(id, 1, 50, actions = listOf(BotWait(1)))

    private fun fixedRandom(index: Int) = setRandom(object : FakeRandom() {
        override fun nextInt(until: Int) = index
    })

    @Test
    fun `Previous activity is reused without consulting the random source`() {
        setRandom(object : FakeRandom() {
            override fun nextInt(until: Int) = throw AssertionError("random must not be used when previous is valid")
        })
        val previous = activity("mine")
        val candidates = listOf(activity("fish"), previous)

        assertSame(previous, selector.select(bot(), candidates, previous))
    }

    @Test
    fun `Previous activity is reused even when it is not a candidate`() {
        // BotManager passes `previous` only after re-checking its requirements, so the selector
        // trusts it regardless of whether it appears in the candidate list.
        fixedRandom(0)
        val previous = activity("mine")

        assertSame(previous, selector.select(bot(), listOf(activity("fish")), previous))
    }

    @Test
    fun `Picks the candidate at the index the random source returns`() {
        val candidates = listOf(activity("a"), activity("b"), activity("c"), activity("d"))
        for (index in candidates.indices) {
            fixedRandom(index)

            assertSame(candidates[index], selector.select(bot(), candidates, null), "index $index")
        }
    }

    @Test
    fun `Matches the replaced expression for every candidate size`() {
        for (size in 1..16) {
            val candidates = (0 until size).map { activity("activity_$it") }
            for (index in 0 until size) {
                fixedRandom(index)
                val expected = candidates.randomOrNull(random)

                assertEquals(expected, selector.select(bot(), candidates, null), "size $size index $index")
            }
        }
    }

    @Test
    fun `No candidates and no previous returns null so the manager falls back`() {
        fixedRandom(0)

        assertNull(selector.select(bot(), emptyList(), null))
    }
}
