package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition
import world.gregs.voidps.cache.definition.data.QuickChatType
import world.gregs.voidps.engine.data.definition.EnumDefinitions
import world.gregs.voidps.engine.data.definition.ItemDefinitions

/**
 * A reply a bot is able to say, with the parameter bytes it needs to say it.
 *
 * @param data empty for a plain phrase, where `QuickChat.generateData` fills the blanks from the
 * bot's own stats at send time. Filled here only for the phrases it cannot fill.
 */
class ReplyOption(
    val id: Int,
    val text: String,
    val data: ByteArray = EMPTY,
) {
    companion object {
        private val logger = InlineLogger("ReplyOption")
        private val EMPTY = ByteArray(0)

        /**
         * Build the option for [definition], or null when the bot has nothing to put in its blank.
         *
         * Phrases like "I'm fishing: <>" name what is being caught through an enum, which
         * `generateData` doesn't handle - the hardcoded bot replies special-cased mining alone and
         * left a note that it needed better enum handling before any more were added. The value
         * comes from the activity's own `produces` tags, so the phrase is only offered when the bot
         * can actually complete the sentence.
         */
        fun of(definition: QuickChatPhraseDefinition, produces: Set<String>): ReplyOption? {
            val types = definition.types
            if (types == null || types.isEmpty()) {
                return ReplyOption(definition.id, ChatReplyPool.render(definition))
            }
            if (types.size > 1 || definition.getType(0) != QuickChatType.MultipleChoice) {
                // Levels, combat level and the like: generateData fills these itself.
                return ReplyOption(definition.id, ChatReplyPool.render(definition))
            }
            val enumId = definition.ids?.firstOrNull()?.firstOrNull() ?: return null
            // Both what the activity yields and the skill it trains: "I'm fishing: shrimp" names the
            // catch, "I am training: Fishing" names the skill, and each resolves against its own enum.
            val names = produces.asSequence()
                .filter { it.startsWith("item:") || it.startsWith("skill:") }
                .map { it.substringAfter(':') }
                .flatMap { names(it) }
                .toList()
            if (names.isEmpty()) {
                // Nothing to put in the blank, so don't look the enum up at all.
                return null
            }
            // Enum values are display names and capitalise inconsistently - items are lower case,
            // skills are not - so match without regard to case rather than relying on getKey.
            val entries = EnumDefinitions.get(enumId).map ?: return null
            val key = entries.entries.firstOrNull { (_, value) ->
                value is String && names.any { it.equals(value, ignoreCase = true) }
            }?.key ?: return null
            val data = byteArrayOf((key shr 8).toByte(), key.toByte())
            val text = try {
                definition.buildString(EnumDefinitions.definitions, ItemDefinitions.definitions, data)
            } catch (exception: Exception) {
                logger.debug(exception) { "Unable to render quick chat phrase ${definition.id}." }
                return null
            }
            return ReplyOption(definition.id, text, data)
        }

        /**
         * Item ids to try against an enum, which holds display names: "raw_shrimp" is "shrimp" and
         * "copper_ore" is "copper". Ordered most specific first.
         */
        internal fun names(item: String): Sequence<String> = sequenceOf(
            item,
            item.removePrefix("raw_"),
            item.removeSuffix("_ore"),
            item.removeSuffix("_logs"),
            item.removePrefix("raw_").removeSuffix("_ore"),
        ).map { it.replace('_', ' ') }.distinct()
    }
}
