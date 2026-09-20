package content.bot.behaviour.condition

data class BotItem(
    val ids: Set<String>,
    val min: Int? = null,
    val max: Int? = null,
    val usable: Boolean = false,
    val equippable: Boolean = false,
    /** For equipment: anything in the slot at least as good as the best of [ids] will do. */
    val orBetter: Boolean = false,
)
