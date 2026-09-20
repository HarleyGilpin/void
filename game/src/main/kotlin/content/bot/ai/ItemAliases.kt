package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import world.gregs.config.Config
import world.gregs.voidps.engine.timedLoad
import java.io.File

/**
 * What a player calls a thing when they mean something a bot has.
 *
 * Not the item table's `aka`, which is nicknames for the same item. These are different items
 * that a player asks for and a bot answers with the one it sells: "rune essence" to a bot on a
 * members world, where the rocks give pure essence to anyone past thirty. Words, not ids, since
 * they go to the model beside the item's name.
 */
class ItemAliases {
    private val names = mutableMapOf<String, List<String>>()

    fun names(id: String): List<String> = names[id].orEmpty()

    fun load(path: String): ItemAliases {
        if (!File(path).exists()) {
            return this
        }
        timedLoad("bot item alias") {
            Config.fileReader(path, MAX_TEXT) {
                while (nextSection()) {
                    val id = section()
                    val list = mutableListOf<String>()
                    while (nextPair()) {
                        when (val key = key()) {
                            "names" -> while (nextElement()) {
                                list.add(string())
                            }
                            else -> throw IllegalArgumentException("Unexpected key: '$key' ${exception()}")
                        }
                    }
                    names[id] = list
                }
            }
            names.size
        }
        return this
    }

    private companion object {
        private val logger = InlineLogger("ItemAliases")
        private const val MAX_TEXT = 256
    }
}
