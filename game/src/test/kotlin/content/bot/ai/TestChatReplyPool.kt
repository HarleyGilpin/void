package content.bot.ai

/** A reply pool with fixed text, so chat tests don't need the cache. */
class TestChatReplyPool(
    private val texts: Map<Int, String>,
    private val groups: Map<String, List<Int>> = mapOf("yes" to listOf(153), "agree" to listOf(661, 155), "refuse" to listOf(154), "not_for_sale" to listOf(860), "training" to listOf(9, 93)),
) : ReplyPool {
    override val ids: Set<Int> = texts.keys

    override fun text(id: Int): String? = texts[id]

    override fun group(name: String): List<Int> = groups[name].orEmpty()
}
