package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ActivityWeightsTest {

    @TempDir
    lateinit var directory: File

    private fun weights(contents: String): ActivityWeights {
        val file = File(directory, "weights.toml")
        file.writeText(contents)
        return ActivityWeights().load(file.absolutePath)
    }

    @Test
    fun `A missing table leaves nothing to prefer by`() {
        val weights = ActivityWeights().load(File(directory, "absent.toml").absolutePath)

        assertTrue(weights.isEmpty)
    }

    @Test
    fun `Skills are read as percentages of an ordinary interest`() {
        val weights = weights("[fighter]\nattack = 300\nmining = 20\nstick_minutes = [5, 25]")

        assertEquals(3.0, weights.of("fighter").skill("attack"))
        assertEquals(0.2, weights.of("fighter").skill("mining"))
    }

    @Test
    fun `A skill the table does not mention is ordinary`() {
        val weights = weights("[fighter]\nattack = 300\nstick_minutes = [5, 25]")

        assertEquals(1.0, weights.of("fighter").skill("fishing"))
    }

    @Test
    fun `An archetype can say what everything else is worth to it`() {
        val weights = weights("[fighter]\nattack = 300\nother_skills = 40\nstick_minutes = [5, 25]")

        assertEquals(0.4, weights.of("fighter").skill("fishing"))
    }

    @Test
    fun `An activity named by its own id outranks its skill`() {
        // An essence miner has the levels for coal and must not go and mine it.
        val weights = weights("[essence_miner]\nvarrock_essence_mining = 100\nmining = 0\nother_skills = 0\nstick_minutes = [5, 25]")

        assertEquals(1.0, weights.of("essence_miner").weight("varrock_essence_mining", "mining"))
        assertEquals(0.0, weights.of("essence_miner").weight("varrock_iron_mining", "mining"))
        assertEquals(0.0, weights.of("essence_miner").weight("lumbridge_crayfish", "fishing"))
        // With nothing named, the skill still decides.
        assertEquals(3.0, weights("[fighter]\nattack = 300\nstick_minutes = [5, 25]").of("fighter").weight("kill_rats", "attack"))
    }

    @Test
    fun `An archetype missing from the table plays without preference`() {
        val weights = weights("[fighter]\nattack = 300\nstick_minutes = [5, 25]")

        assertEquals(1.0, weights.of("nobody").skill("attack"))
    }

    @Test
    fun `How long they stay is read in minutes`() {
        val weights = weights("[afker]\nstick_minutes = [1, 2]")

        assertEquals(100, weights.of("afker").minStickTicks)
        assertEquals(200, weights.of("afker").maxStickTicks)
    }

    @Test
    fun `Factors are read as percentages`() {
        val weights = weights("[fighter]\nattack = 300\n\n[factors]\nsame_area = 250\nchain = 400\nrepeat = 25\nrecent = 50")

        assertEquals(2.5, weights.sameArea)
        assertEquals(4.0, weights.chained)
        assertEquals(0.25, weights.repeat)
        assertEquals(0.5, weights.recent)
    }

    @Test
    fun `Skills no archetype mentions are reported`() {
        val weights = weights("[fighter]\nattack = 300")

        assertEquals(setOf("fishing"), weights.uncovered(setOf("attack", "fishing", "")))
    }

    @Test
    fun `A backwards stick range is refused rather than silently sorted`() {
        val thrown = runCatching { weights("[afker]\nstick_minutes = [30, 5]") }.exceptionOrNull()

        assertTrue(thrown != null)
    }
}
