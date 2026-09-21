package content.bot

import com.github.michaelbull.logging.InlineLogger
import content.entity.player.bank.bank
import world.gregs.config.Config
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.Level
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.equipment
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.timedLoad
import world.gregs.voidps.network.login.protocol.visual.update.player.EquipSlot
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.random
import java.io.File

/**
 * A role: a sort of bot made for one job rather than rolled, where it appears and what it appears with.
 *
 * An ordinary bot spawns blank and rolls its sort; one of these spawns with the levels, kit and
 * quest state its one job needs, as its own sort, and never wanders off to anything else. The
 * sort is an archetype id, weighted at nothing there so that no ordinary bot rolls it, whose
 * weights name the activities it does.
 */
data class BotRole(
    val id: String,
    /** How many appear at startup, unless `bots.roles.<id>.count` says otherwise. */
    val count: Int,
    val tile: Tile,
    val skills: Map<Skill, Int> = emptyMap(),
    val equipment: Map<EquipSlot, String> = emptyMap(),
    val inventory: Map<String, Int> = emptyMap(),
    /** What the bank holds at spawn: the supplies a session is made of, and spares of the kit. */
    val bank: Map<String, Int> = emptyMap(),
    val variables: Map<String, Any> = emptyMap(),
    /**
     * Variables rolled once per bot at spawn, so two bots of one role differ: a `[min, max]` is a
     * whole number drawn between them, a bare number is the percent chance of `true`.
     */
    val rolls: Map<String, Any> = emptyMap(),
    /** Where the name comes from: `table`, the name file, or `farm`, generated to look like one. */
    val names: String = "table",
    /** `random`, the usual roll of looks, or `default`, the character-creation look untouched. */
    val appearance: String = "random",
) {
    fun count(): Int = Settings["bots.roles.$id.count", count]

    /**
     * Give [player] what this sort spawns with. Experience as well as level, or the level would
     * drain back like a boost; worn rather than carried, so the bank resolver leaves it alone.
     */
    fun prepare(player: Player, bot: Bot) {
        for ((skill, level) in skills) {
            val stored = if (skill == Skill.Constitution) level * 10 else level
            player.experience.set(skill, Level.experience(skill, stored))
            player.levels.set(skill, stored)
        }
        if (equipment.isNotEmpty()) {
            player.equipment.transaction {
                for ((slot, item) in equipment) {
                    set(slot.index, Item(item))
                }
            }
        }
        for ((item, amount) in inventory) {
            player.inventory.add(item, amount)
        }
        for ((item, amount) in bank) {
            player.bank.add(item, amount)
        }
        for ((key, value) in variables) {
            player[key] = value
        }
        for ((key, roll) in rolls) {
            player[key] = when (roll) {
                is List<*> -> random.nextInt(roll[0] as Int, roll[1] as Int + 1)
                is Int -> random.nextInt(100) < roll
                else -> roll
            }
        }
        bot.archetype = id
        bot.wanders = false
    }
}

/** The table of bot roles, `data/bot/roles.toml`. Optional: without it there are none. */
class BotRoles {
    private val kinds = LinkedHashMap<String, BotRole>()

    val all: Collection<BotRole>
        get() = kinds.values

    val ids: Set<String>
        get() = kinds.keys

    operator fun get(id: String): BotRole? = kinds[id]

    /** [archetypes] are the sorts that exist; a kind that is not one is loaded, and said. */
    fun load(path: String, archetypes: Set<String> = emptySet()): BotRoles {
        if (!File(path).exists()) {
            return this
        }
        timedLoad("bot role") {
            Config.fileReader(path, MAX_TEXT) {
                while (nextSection()) {
                    val id = section()
                    var count = 0
                    var tile: Tile? = null
                    val skills = LinkedHashMap<Skill, Int>()
                    val equipment = LinkedHashMap<EquipSlot, String>()
                    val inventory = LinkedHashMap<String, Int>()
                    val bank = LinkedHashMap<String, Int>()
                    val variables = LinkedHashMap<String, Any>()
                    val rolls = LinkedHashMap<String, Any>()
                    var names = "table"
                    var appearance = "random"
                    while (nextPair()) {
                        when (val key = key()) {
                            "count" -> count = int()
                            "tile" -> {
                                val parts = mutableListOf<Int>()
                                while (nextElement()) {
                                    parts.add(int())
                                }
                                require(parts.size in 2..3) { "'$id' tile wants [x, y] or [x, y, level]." }
                                tile = Tile(parts[0], parts[1], parts.getOrElse(2) { 0 })
                            }
                            "skills" -> for ((name, level) in map()) {
                                val skill = Skill.all.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: throw IllegalArgumentException("'$id' names no skill '$name'.")
                                skills[skill] = level as Int
                            }
                            "equipment" -> for ((slot, item) in map()) {
                                val equip = EquipSlot.by(slot)
                                require(equip != EquipSlot.None) { "'$id' names no equipment slot '$slot'." }
                                equipment[equip] = item as String
                            }
                            "inventory" -> for ((item, amount) in map()) {
                                inventory[item] = amount as Int
                            }
                            "bank" -> for ((item, amount) in map()) {
                                bank[item] = amount as Int
                            }
                            "variables" -> variables.putAll(map())
                            "names" -> names = string().also { require(it == "table" || it == "farm") { "'$id' names wants table or farm." } }
                            "appearance" -> appearance = string().also { require(it == "random" || it == "default") { "'$id' appearance wants random or default." } }
                            "roll" -> for ((key, value) in map()) {
                                require(value is Int || (value is List<*> && value.size == 2 && value.all { it is Int })) { "'$id' roll '$key' wants a percent or a [min, max]." }
                                rolls[key] = value
                            }
                            else -> throw IllegalArgumentException("Unexpected key: '$key' ${exception()}")
                        }
                    }
                    if (archetypes.isNotEmpty() && id !in archetypes) {
                        logger.warn { "Role '$id' is not an archetype in archetypes.toml; it will choose like any other bot." }
                    }
                    kinds[id] = BotRole(id, count, requireNotNull(tile) { "Role '$id' has no tile." }, skills, equipment, inventory, bank, variables, rolls, names, appearance)
                }
            }
            kinds.size
        }
        return this
    }

    private companion object {
        private val logger = InlineLogger("BotRoles")
        private const val MAX_TEXT = 256
    }
}
