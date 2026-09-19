package content.bot.ai

/** A reply pool with fixed text, so chat tests don't need the cache. */
class TestChatReplyPool(private val texts: Map<Int, String>) : ReplyPool {
    override val ids: Set<Int> = texts.keys

    override fun text(id: Int): String? = texts[id]
}
