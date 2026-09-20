package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BotAiLogDecisionTest {

    /**
     * The in-game command reads this ring. It used to be fed only by the model selector, so when
     * the weighted one became the default `::bot_ai` reported nothing at all while the file
     * underneath filled up normally.
     */
    @Test
    fun `A weighted choice reaches the in-game command`() {
        BotAiLog.enabled = true
        try {
            BotAiLog.selection(
                bot = "BrightDim",
                archetype = "skiller",
                previous = "varrock_copper_mining",
                chosen = "lumbridge_net_fishing",
                considered = listOf("lumbridge_net_fishing" to 0.6, "varrock_copper_mining" to 0.4),
                stickTicks = 300,
                candidates = 9,
            )

            val last = BotAiLog.recent().last()
            assertEquals("lumbridge_net_fishing", last.chosen)
            assertEquals("skiller", last.archetype)
        } finally {
            BotAiLog.enabled = false
        }
    }

    private fun decision(
        chosen: String,
        alternatives: List<Pair<String, Double>>,
        previous: String = "varrock_copper_mining",
    ) = BotAiLog.Decision(
        tick = 100,
        bot = "BrightDim",
        archetype = "skiller",
        previous = previous,
        chosen = chosen,
        stickTicks = 300,
        alternatives = alternatives,
    )

    private val ranked = listOf(
        "varrock_copper_mining" to 0.89,
        "varrock_tin_mining" to 0.08,
        "lumbridge_tin_mining" to 0.01,
    )

    @Test
    fun `The chosen activity never appears among its own alternatives`() {
        // The reported bug: "-> varrock_tin_mining 89% over varrock_tin_mining 8%, ..."
        val line = decision("varrock_tin_mining", ranked).toString()

        assertEquals(1, line.split("varrock_tin_mining").size - 1, "chosen listed twice in: $line")
    }

    @Test
    fun `The percentage beside the chosen activity is its own share of the draw`() {
        val line = decision("varrock_tin_mining", ranked).toString()

        assertTrue(line.contains("-> varrock_tin_mining 8%"), line)
        assertFalse(line.contains("-> varrock_tin_mining 89%"), line)
    }

    @Test
    fun `How long the bot means to stay on it is reported`() {
        assertTrue(decision("varrock_tin_mining", ranked).toString().contains("for 300 ticks"))
    }

    @Test
    fun `A sampled choice names the option that was likeliest`() {
        val line = decision("varrock_tin_mining", ranked).toString()

        assertTrue(line.contains("(sampled; top varrock_copper_mining 89%)"), line)
    }

    @Test
    fun `A choice that was top ranked is not marked as sampled`() {
        val line = decision("varrock_copper_mining", ranked).toString()

        assertFalse(line.contains("sampled"), line)
        assertTrue(line.contains("-> varrock_copper_mining 89%"), line)
    }

    @Test
    fun `Remaining alternatives exclude both the chosen and the top option`() {
        val line = decision("varrock_tin_mining", ranked).toString()

        assertTrue(line.contains("over lumbridge_tin_mining 1%"), line)
    }

    @Test
    fun `An empty previous activity reads as idle`() {
        assertTrue(decision("varrock_tin_mining", ranked, previous = "").toString().contains("idle ->"))
    }

    @Test
    fun `No alternatives renders without throwing`() {
        val line = decision("varrock_tin_mining", emptyList()).toString()

        assertTrue(line.contains("-> varrock_tin_mining 0%"), line)
        assertFalse(line.contains("over"), line)
    }

    @Test
    fun `A chosen id missing from the distribution renders as zero rather than failing`() {
        val line = decision("some_other_activity", ranked).toString()

        assertTrue(line.contains("-> some_other_activity 0%"), line)
        assertTrue(line.contains("(sampled; top varrock_copper_mining 89%)"), line)
    }
}
