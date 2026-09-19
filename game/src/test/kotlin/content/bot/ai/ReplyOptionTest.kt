package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition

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
    fun `Item names are tried in the forms an enum uses`() {
        // Enums hold display names, so "raw_shrimp" has to become "shrimp".
        assertEquals(listOf("raw shrimp", "shrimp"), ReplyOption.names("raw_shrimp").toList())
        assertEquals(listOf("copper ore", "copper"), ReplyOption.names("copper_ore").toList())
        assertEquals(listOf("oak logs", "oak"), ReplyOption.names("oak_logs").toList())
        assertEquals(listOf("logs"), ReplyOption.names("logs").toList())
    }
}
