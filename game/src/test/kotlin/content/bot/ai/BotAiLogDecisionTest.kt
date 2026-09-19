package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BotAiLogDecisionTest {

    private fun decision(
        chosen: String,
        alternatives: List<Pair<String, Double>>,
        confidence: Double = 0.89,
        previous: String = "varrock_copper_mining",
    ) = BotAiLog.Decision(
        tick = 100,
        bot = "BrightDim",
        archetype = "skiller",
        previous = previous,
        chosen = chosen,
        confidence = confidence,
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
    fun `The percentage beside the chosen activity is its own probability, not the confidence`() {
        val line = decision("varrock_tin_mining", ranked, confidence = 0.89).toString()

        assertTrue(line.contains("-> varrock_tin_mining 8%"), line)
        assertFalse(line.contains("-> varrock_tin_mining 89%"), line)
    }

    @Test
    fun `Confidence is still reported, but labelled`() {
        assertTrue(decision("varrock_tin_mining", ranked).toString().contains("conf 89%"))
    }

    @Test
    fun `A sampled choice names the option the model preferred`() {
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
