package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ActivityDescriptionsTest {

    @TempDir
    lateinit var directory: File

    private fun write(name: String, content: String): String = File(directory, name).apply { writeText(content) }.absolutePath

    private fun descriptions(
        descriptions: String = "",
        archetypes: String = "",
    ) = ActivityDescriptions().load(write("descriptions.toml", descriptions), write("archetypes.toml", archetypes))

    @Test
    fun `Reads every field of a description`() {
        val loaded = descriptions(
            """
            [lumbridge_copper_mining]
            text = "mine copper rocks at the Lumbridge swamp mine"
            area = "lumbridge_swamp"
            skill = "mining"
            chain = "lumbridge_smelt_bronze_bars"
            """.trimIndent(),
        )

        assertEquals("mine copper rocks at the Lumbridge swamp mine", loaded.text("lumbridge_copper_mining"))
        assertEquals("lumbridge_swamp", loaded.area("lumbridge_copper_mining"))
        assertEquals("mining", loaded.skill("lumbridge_copper_mining"))
        assertEquals("lumbridge_smelt_bronze_bars", loaded.chain("lumbridge_copper_mining"))
        assertTrue("lumbridge_copper_mining" in loaded)
    }

    @Test
    fun `Optional fields fall back to defaults`() {
        val loaded = descriptions(
            """
            [bury_bones]
            text = "bury the bones that have piled up in the backpack"
            """.trimIndent(),
        )

        assertEquals("any", loaded.area("bury_bones"))
        assertEquals("", loaded.skill("bury_bones"))
        assertEquals("", loaded.chain("bury_bones"))
    }

    @Test
    fun `Unknown activity generates readable text rather than failing`() {
        val loaded = descriptions()

        assertEquals("varrock iron mining", loaded.text("varrock_iron_mining"))
        assertFalse("varrock_iron_mining" in loaded)
    }

    @Test
    fun `Missing files degrade to generated text and a single archetype`() {
        val loaded = ActivityDescriptions().load("$directory/absent.toml", "$directory/absent-too.toml")

        assertEquals("draynor willow trees", loaded.text("draynor_willow_trees"))
        assertEquals(1, loaded.archetypes.size)
    }

    @Test
    fun `Archetypes keep their weights`() {
        val loaded = descriptions(
            archetypes = """
            [skiller]
            text = "prefers gathering and crafting skills"
            weight = 25

            [afker]
            text = "picks slow, low attention activities"
            weight = 5
            """.trimIndent(),
        )

        assertEquals(listOf("skiller", "afker"), loaded.archetypes.map { it.id })
        assertEquals(listOf(25, 5), loaded.archetypes.map { it.weight })
    }

    @Test
    fun `Descriptions longer than the readers default buffer still load`() {
        // Descriptions are prose. The config reader defaults to a hundred byte string buffer and
        // throws an ArrayIndexOutOfBoundsException past it, which took out the whole bot manager.
        val long = "settles on one thing and keeps at it for a long time, caring more about steady experience than variety"
        assertTrue(long.length > 100)

        val loaded = descriptions(
            """
            [grind]
            text = "$long"
            """.trimIndent(),
            archetypes = """
            [grinder]
            text = "$long"
            """.trimIndent(),
        )

        assertEquals(long, loaded.text("grind"))
        assertEquals(long, loaded.archetypes.single().text)
    }

    @Test
    fun `A description with no text is rejected at load`() {
        assertThrows<IllegalArgumentException> {
            descriptions(
                """
                [lumbridge_copper_mining]
                area = "lumbridge_swamp"
                """.trimIndent(),
            )
        }
    }

    @Test
    fun `An unexpected key is rejected at load`() {
        assertThrows<IllegalArgumentException> {
            descriptions(
                """
                [lumbridge_copper_mining]
                text = "mine copper"
                colour = "orange"
                """.trimIndent(),
            )
        }
    }
}
