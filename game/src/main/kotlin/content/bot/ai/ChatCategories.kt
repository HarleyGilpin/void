package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import world.gregs.config.Config
import world.gregs.voidps.engine.timedLoad
import java.io.File

/**
 * Quick chat phrases grouped the way the game's own menu groups them.
 *
 * Lets a reply be chosen in two steps - category, then phrase - so every phrase in the game is
 * reachable even though one question can only offer a couple of hundred options.
 *
 * Generated from the menu tree rather than written by hand, since the tree is fixed for this
 * revision. Only the grouping is stored; the wording comes from the cache at runtime.
 */
class ChatCategories {
    private val categories = LinkedHashMap<String, List<Int>>()

    val labels: Set<String>
        get() = categories.keys

    val isEmpty: Boolean
        get() = categories.isEmpty()

    fun ids(label: String): List<Int> = categories[label].orEmpty()

    fun load(path: String): ChatCategories {
        if (!File(path).exists()) {
            logger.warn { "No bot chat categories at '$path'; replies are limited to the curated pool." }
            return this
        }
        timedLoad("bot chat category") {
            Config.fileReader(path, MAX_LABEL) {
                while (nextSection()) {
                    // Labels are quoted so they can contain spaces and separators.
                    val label = section().trim().trim('"')
                    val ids = mutableListOf<Int>()
                    while (nextPair()) {
                        when (val key = key()) {
                            "ids" -> while (nextElement()) {
                                ids.add(int())
                            }
                            else -> throw IllegalArgumentException("Unexpected key: '$key' ${exception()}")
                        }
                    }
                    if (label.isNotEmpty() && ids.isNotEmpty()) {
                        categories[label] = ids
                    }
                }
            }
            categories.size
        }
        return this
    }

    private companion object {
        private val logger = InlineLogger("ChatCategories")
        private const val MAX_LABEL = 512
    }
}
