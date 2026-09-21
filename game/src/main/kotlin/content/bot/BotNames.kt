package content.bot

import world.gregs.voidps.type.random

/**
 * Names for bots that are not meant to look like people.
 *
 * The name file holds three thousand names that would pass for players; a gold farm's accounts
 * did not. Three patterns from the period: a mash of consonants and digits, a short word and
 * digits, a walk along the keyboard. Twelve characters at most, and never one that is [taken].
 */
object BotNames {

    private val consonants = "bcdfghjklmnpqrstvwxz"
    private val words = listOf("bob", "max", "sam", "joe", "dan", "tom", "ben", "ace", "pro", "kid", "guy", "mike", "jack", "king", "lord", "dark", "fire", "ice", "gold", "iron")
    private val walks = listOf("asdf", "qwer", "zxcv", "asdfg", "qwerty", "zxcvb", "sdfg", "wert", "xcvb", "jkl", "hjkl", "uiop")

    fun farm(taken: (String) -> Boolean): String {
        repeat(50) {
            val name = when (random.nextInt(3)) {
                0 -> buildString { repeat(random.nextInt(4, 7)) { append(consonants.random(random)) } } + digits(random.nextInt(3, 5))
                1 -> words.random(random) + digits(random.nextInt(4, 6))
                else -> walks.random(random) + digits(random.nextInt(2, 4))
            }.take(MAX)
            if (!taken(name)) {
                return name
            }
        }
        // Fifty collisions in a row means the digits are not enough on their own.
        return (words.random(random) + digits(6)).take(MAX)
    }

    private fun digits(count: Int): String = buildString { repeat(count) { append(random.nextInt(10)) } }

    const val MAX = 12
}
