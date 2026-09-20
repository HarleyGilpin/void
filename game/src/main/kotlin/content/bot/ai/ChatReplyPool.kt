package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import world.gregs.config.Config
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition
import world.gregs.voidps.cache.definition.data.QuickChatType
import world.gregs.voidps.engine.data.definition.QuickChatPhraseDefinitions
import world.gregs.voidps.engine.timedLoad
import java.io.File

/** The phrases a bot may offer in reply. Narrow on purpose, so tests can supply their own. */
interface ReplyPool {
    val ids: Set<Int>

    fun text(id: Int): String?

    /** The configured ids of one group, e.g. the phrases that mean yes. */
    fun group(name: String): List<Int>
}

/**
 * The quick chat phrases a bot may offer in reply to a typed message.
 *
 * Only ids are configured; the English comes from the cache, so there is no prose to keep in sync
 * with the game. Phrases are rendered once at load and cached, since the text never changes.
 */
class ChatReplyPool(
    private val phrases: QuickChatPhraseDefinitions,
) : ReplyPool {
    private val text = LinkedHashMap<Int, String>()
    private val groups = LinkedHashMap<String, List<Int>>()

    override val ids: Set<Int>
        get() = text.keys

    val isEmpty: Boolean
        get() = text.isEmpty()

    override fun text(id: Int): String? = text[id]

    /** Which configured group an id came from, for the decision log. */
    fun group(id: Int): String = groups.entries.firstOrNull { it.value.contains(id) }?.key ?: ""

    override fun group(name: String): List<Int> = groups[name].orEmpty()

    fun load(path: String): ChatReplyPool {
        if (!File(path).exists()) {
            logger.warn { "No bot chat reply pool at '$path'; bots will not reply to typed messages." }
            return this
        }
        timedLoad("bot chat reply") {
            Config.fileReader(path, MAX_TEXT) {
                while (nextSection()) {
                    val group = section()
                    val ids = mutableListOf<Int>()
                    while (nextPair()) {
                        when (val key = key()) {
                            "ids" -> while (nextElement()) {
                                ids.add(int())
                            }
                            else -> throw IllegalArgumentException("Unexpected key: '$key' ${exception()}")
                        }
                    }
                    groups[group] = ids
                    for (id in ids) {
                        val rendered = render(phrases.get(id))
                        if (rendered.isBlank()) {
                            logger.warn { "Bot chat reply '$id' in group '$group' has no text in the cache; skipping." }
                            continue
                        }
                        text[id] = rendered
                    }
                }
            }
            text.size
        }
        return this
    }

    companion object {
        private val logger = InlineLogger("ChatReplyPool")
        private const val MAX_TEXT = 512

        /**
         * Render a phrase for the model.
         *
         * [QuickChatPhraseDefinition.buildString] needs the parameter bytes, which don't exist until
         * the bot actually sends the phrase, so slots are rendered as a description of what will go
         * there instead. "My Attack level is a number." is enough for the model to judge the reply;
         * the real value is filled in by `QuickChat.generateData` at send time.
         */
        fun render(definition: QuickChatPhraseDefinition): String {
            val parts = definition.stringParts ?: return ""
            if (parts.size == 1) {
                return parts[0]
            }
            return buildString {
                for (index in 0 until parts.size - 1) {
                    append(parts[index])
                    append(placeholder(definition.getType(index)))
                }
                append(parts.last())
            }
        }

        private fun placeholder(type: QuickChatType?): String = when (type) {
            QuickChatType.SkillLevel,
            QuickChatType.CombatLevel,
            QuickChatType.SkillExperience,
            QuickChatType.AverageCombatLevel,
            -> "a number"
            QuickChatType.AllItems, QuickChatType.TradeItems -> "an item"
            QuickChatType.SlayerAssignment -> "a monster"
            QuickChatType.ClanRank -> "a rank"
            else -> "something"
        }
    }
}
