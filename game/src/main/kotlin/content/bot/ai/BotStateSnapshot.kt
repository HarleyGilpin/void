package content.bot.ai

import content.bot.Bot
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.inv.inventory

/**
 * What the model is told about a bot, with every quantity already reduced to words.
 *
 * Immutable and free of engine types, so it can be handed to an IO thread. The model is documented
 * as unreliable at arithmetic, counting and magnitudes, so no number reaches it: levels, inventory
 * space and elapsed time are bucketed here and nowhere else.
 */
data class BotState(
    val name: String,
    val archetype: String,
    val played: String,
    val location: String,
    val inventory: String,
    val carrying: String,
    val activity: String,
    val runLength: String,
    val skills: Map<String, String>,
    val recent: List<String>,
    val levelled: String,
) {
    /** Ordered fields for serialisation. Values are String, List or Map of String. */
    fun fields(): Map<String, Any> {
        val fields = LinkedHashMap<String, Any>()
        fields["player"] = name
        fields["archetype"] = archetype
        fields["minutes_played"] = played
        fields["location"] = location
        fields["inventory"] = inventory
        if (carrying.isNotEmpty()) {
            fields["carrying"] = carrying
        }
        if (activity.isNotEmpty()) {
            fields["current_activity"] = activity
            fields["how_long_on_it"] = runLength
        }
        if (skills.isNotEmpty()) {
            fields["skills"] = skills
        }
        if (recent.isNotEmpty()) {
            fields["recent"] = recent
        }
        if (levelled.isNotEmpty()) {
            fields["just_levelled"] = levelled
        }
        return fields
    }
}

object BotStateSnapshot {

    private const val ITEMS = 6

    /**
     * Build the state for [bot] at [tick].
     *
     * @param skills only the skills some candidate activity actually requires; unrelated state is
     * documented to distract the model.
     */
    fun snapshot(bot: Bot, memory: BotAiMemory, descriptions: ActivityDescriptions, skills: Set<Skill>, tick: Int): BotState {
        val player = bot.player
        val current = memory.lastActivity
        return BotState(
            name = player.accountName,
            archetype = memory.archetype.text,
            played = elapsed(tick - memory.spawnTick),
            location = location(player),
            inventory = space(player),
            carrying = carrying(player),
            activity = if (current.isEmpty()) "" else descriptions.text(current),
            runLength = runLength(tick - memory.activityStartTick),
            skills = skills.associate { it.name.lowercase() to level(player.levels.getMax(it)) },
            recent = memory.recent.toList(),
            levelled = levelled(memory, tick),
        )
    }

    /** The smallest named area the bot is standing in, which reads better than a broad region. */
    private fun location(player: Player): String {
        val areas = Areas.get(player.tile.zone)
        if (areas.isEmpty()) {
            return "out in the wilds, nowhere in particular"
        }
        val name = areas.filter { player.tile in it.area }.minByOrNull { it.name.length }?.name
            ?: areas.minByOrNull { it.name.length }?.name
            ?: return "out in the wilds, nowhere in particular"
        return name.replace('_', ' ')
    }

    private fun carrying(player: Player): String {
        val names = LinkedHashSet<String>()
        for (item in player.inventory.items) {
            if (item.isEmpty()) {
                continue
            }
            names.add(item.id.replace('_', ' '))
            if (names.size >= ITEMS) {
                break
            }
        }
        if (names.isEmpty()) {
            return ""
        }
        return names.joinToString(", ")
    }

    private fun levelled(memory: BotAiMemory, tick: Int): String {
        if (memory.lastLevelled.isEmpty()) {
            return ""
        }
        return "${memory.lastLevelled}, ${elapsed(tick - memory.lastLevelledTick)} ago"
    }

    internal fun level(level: Int): String = when {
        level < 10 -> "novice"
        level < 30 -> "beginner"
        level < 50 -> "competent"
        level < 70 -> "skilled"
        level < 90 -> "expert"
        else -> "master"
    }

    /**
     * Combat level runs from three to a hundred and thirty eight, so it cannot reuse the skill
     * bands. Boundaries follow how players actually talk about each other.
     */
    internal fun combat(level: Int): String = when {
        level < 20 -> "brand new"
        level < 45 -> "low level"
        level < 75 -> "mid level"
        level < 100 -> "high level"
        level < 126 -> "very high level"
        else -> "maxed"
    }

    internal fun space(player: Player): String = when (player.inventory.spaces) {
        player.inventory.size -> "empty"
        0 -> "full"
        in 1..9 -> "nearly full"
        in 10..19 -> "half full"
        else -> "mostly empty"
    }

    /** Ticks are 600ms, so a minute is 100 ticks. */
    internal fun elapsed(ticks: Int): String = when {
        ticks < 100 -> "only a moment"
        ticks < 500 -> "a few minutes"
        ticks < 1500 -> "about ten minutes"
        ticks < 4000 -> "about half an hour"
        ticks < 9000 -> "about an hour"
        else -> "several hours"
    }

    internal fun runLength(ticks: Int): String = when {
        ticks < 50 -> "just started"
        ticks < 300 -> "a short while"
        ticks < 1500 -> "a while now"
        else -> "a long time"
    }
}
