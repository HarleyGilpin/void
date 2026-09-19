package content.bot.ai

import content.entity.death.weightedSample
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import world.gregs.voidps.type.setRandom
import kotlin.random.Random

/**
 * The selector samples the model's probability distribution instead of taking its top answer, so
 * that a population of bots spreads across activities. That only holds if the sampler really is
 * proportional, which is worth checking empirically rather than assuming.
 */
class WeightedSampleDistributionTest {

    @Test
    fun `Draws land in proportion to their weights`() {
        setRandom(Random(42))
        val weights = listOf("mine" to 0.6, "chop" to 0.3, "fish" to 0.1)
        val counts = mutableMapOf("mine" to 0, "chop" to 0, "fish" to 0)

        repeat(DRAWS) {
            val sampled = weightedSample(weights)!!
            counts[sampled] = counts.getValue(sampled) + 1
        }

        for ((id, weight) in weights) {
            val observed = counts.getValue(id).toDouble() / DRAWS
            assert(kotlin.math.abs(observed - weight) < TOLERANCE) { "$id expected ~$weight but drew $observed" }
        }
    }

    @Test
    fun `A single weight always wins`() {
        setRandom(Random(1))

        assertEquals("only", weightedSample(listOf("only" to 1.0)))
    }

    @Test
    fun `All zero weights yield null so the caller can fall back`() {
        setRandom(Random(1))

        assertNull(weightedSample(listOf("mine" to 0.0, "chop" to 0.0)))
    }

    private companion object {
        const val DRAWS = 100_000
        const val TOLERANCE = 0.01
    }
}
