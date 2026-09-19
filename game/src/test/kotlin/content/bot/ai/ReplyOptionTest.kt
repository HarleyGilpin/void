package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import world.gregs.voidps.cache.definition.data.EnumDefinition
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition
import world.gregs.voidps.engine.data.definition.EnumDefinitions

class ReplyOptionTest {

    private fun phrase(id: Int, vararg parts: String, types: IntArray? = null, enums: Array<IntArray>? = null) = QuickChatPhraseDefinition(
        id = id,
        stringParts = arrayOf(*parts),
        types = types,
        ids = enums,
    )

    @Test
    fun `A plain phrase carries no parameter data`() {
        val option = ReplyOption.of(phrase(9, "I'm training Attack."), emptySet())!!

        assertEquals("I'm training Attack.", option.text)
        assertEquals(0, option.data.size)
    }

    @Test
    fun `A phrase generateData can fill is left for it to fill`() {
        // Skill level: filled on the game thread at send time, so no data is attached here.
        val option = ReplyOption.of(phrase(1, "My Agility level is ", ".", types = intArrayOf(4), enums = arrayOf(intArrayOf(16))), emptySet())!!

        assertEquals(0, option.data.size)
    }

    @Test
    fun `A phrase with a blank the bot cannot fill is not offered`() {
        val mining = phrase(131, "I'm mining ore: ", ".", types = intArrayOf(0), enums = arrayOf(intArrayOf(1529)))

        assertNull(ReplyOption.of(mining, emptySet()))
        assertNull(ReplyOption.of(mining, setOf("skill:mining")))
    }

    @Test
    fun `Rendering a phrase with a blank never needs its parameter bytes`() {
        // buildString reads the bytes and throws without them, which took out a whole quick chat
        // message before it could be delivered. Candidate text is rendered from the parts instead.
        val mining = phrase(131, "I'm mining ore: ", ".", types = intArrayOf(0), enums = arrayOf(intArrayOf(1529)))

        assertThrows<ArrayIndexOutOfBoundsException> {
            mining.buildString(emptyArray(), emptyArray(), ByteArray(0))
        }
        assertEquals("I'm mining ore: something.", ChatReplyPool.render(mining))
    }

    @Test
    fun `A skill tag fills a phrase that names a skill`() {
        // "I am training: <skill>" resolves from skill:fishing, not from what is being caught.
        EnumDefinitions.set(arrayOf(EnumDefinition(id = 0, map = mapOf(8 to "Fishing", 1 to "Attack"))), mapOf("skills" to 0))
        val training = phrase(236, "I am training: ", ".", types = intArrayOf(0), enums = arrayOf(intArrayOf(0)))

        val option = ReplyOption.of(training, setOf("item:raw_shrimp", "skill:fishing"))!!

        // Enum values capitalise skills but produces tags are lower case, so matching ignores case.
        assertEquals(byteArrayOf(0, 8).toList(), option.data.toList())
    }

    @Test
    fun `A skill the enum does not list leaves the phrase unofferable`() {
        EnumDefinitions.set(arrayOf(EnumDefinition(id = 0, map = mapOf(8 to "Fishing"))), mapOf("skills" to 0))
        val training = phrase(236, "I am training: ", ".", types = intArrayOf(0), enums = arrayOf(intArrayOf(0)))

        assertNull(ReplyOption.of(training, setOf("skill:dungeoneering")))
    }

    @Test
    fun `Item names are tried in the forms an enum uses`() {
        // Enums hold display names, so "raw_shrimp" has to become "shrimp".
        assertEquals(listOf("raw shrimp", "shrimp"), ReplyOption.names("raw_shrimp").toList())
        assertEquals(listOf("copper ore", "copper"), ReplyOption.names("copper_ore").toList())
        assertEquals(listOf("oak logs", "oak"), ReplyOption.names("oak_logs").toList())
        assertEquals(listOf("logs"), ReplyOption.names("logs").toList())
    }
}
