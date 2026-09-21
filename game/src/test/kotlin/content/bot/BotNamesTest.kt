package content.bot

import FakeRandom
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.type.setRandom
import kotlin.random.Random

class BotNamesTest {

    @BeforeEach
    fun setup() {
        // A real generator: the fake one draws nought every time, and every name is the same.
        val source = Random(7)
        setRandom(object : FakeRandom() {
            override fun nextInt(until: Int) = source.nextInt(until)
            override fun nextInt(from: Int, until: Int) = source.nextInt(from, until)
            override fun nextBoolean() = source.nextBoolean()
        })
    }

    @AfterEach
    fun tearDown() {
        setRandom(FakeRandom())
    }

    private val shape = Regex("^[a-z]+[0-9]+$")

    @Test
    fun `A farm name is letters then digits, twelve characters at most`() {
        repeat(200) {
            val name = BotNames.farm { false }
            assertTrue(name.length in 5..BotNames.MAX, name)
            assertTrue(shape.matches(name), name)
        }
    }

    @Test
    fun `A name already in use is not handed out`() {
        val taken = mutableSetOf<String>()
        repeat(100) {
            val name = BotNames.farm { it in taken }
            assertFalse(name in taken, name)
            taken.add(name)
        }
    }
}
