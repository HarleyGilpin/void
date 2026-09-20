package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ArchetypeSellsTest {

    @TempDir
    lateinit var directory: File

    private fun load(archetypes: String): List<Archetype> {
        val file = File(directory, "archetypes.toml")
        file.writeText(archetypes)
        return ActivityDescriptions().load(File(directory, "none.toml").absolutePath, file.absolutePath).archetypes
    }

    @Test
    fun `A sort's list of what it sells is read with it`() {
        val archetypes = load(
            """
            [skiller]
            text = "gathers"
            weight = 3
            sells = ["copper_ore", "logs"]

            [fighter]
            text = "fights"
            """.trimIndent(),
        )

        assertEquals(listOf("copper_ore", "logs"), archetypes.first { it.id == "skiller" }.sells)
        assertEquals(emptyList<String>(), archetypes.first { it.id == "fighter" }.sells)
    }

    @Test
    fun `More things than the exchange has slots is refused at load`() {
        assertThrows(IllegalArgumentException::class.java) {
            load(
                """
                [hoarder]
                text = "sells everything"
                sells = ["a", "b", "c", "d", "e", "f", "g"]
                """.trimIndent(),
            )
        }
    }
}
