package content.skill.magic.spell

import com.github.michaelbull.logging.InlineLogger
import content.area.wilderness.daemonheim.DungeoneeringParty
import content.quest.quest
import content.quest.questCompleted
import content.skill.dungeoneering.dungeonMap
import world.gregs.voidps.engine.Script
import world.gregs.voidps.engine.client.message
import world.gregs.voidps.engine.client.ui.ItemOption
import world.gregs.voidps.engine.client.ui.chat.plural
import world.gregs.voidps.engine.client.variable.hasClock
import world.gregs.voidps.engine.client.variable.remaining
import world.gregs.voidps.engine.client.variable.start
import world.gregs.voidps.engine.data.definition.AnimationDefinitions
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.data.definition.Tables
import world.gregs.voidps.engine.entity.character.move.tele
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Teleport
import world.gregs.voidps.engine.entity.character.player.name
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.remove
import world.gregs.voidps.engine.map.collision.random
import world.gregs.voidps.engine.queue.weakQueue
import world.gregs.voidps.engine.timer.epochSeconds
import java.util.concurrent.TimeUnit

class Teleports : Script {

    init {
        interfaceOption("Cast", "*_spellbook:*_teleport") {
            val component = it.component
            if (!component.endsWith("home_teleport")) {
                cast(it.id, it.component)
                return@interfaceOption
            }
            val book = it.id.removeSuffix("_spellbook")
            if (!Teleport.takeOff(this, book, component)) {
                return@interfaceOption
            }
            if (!Teleport.removeItems(this, book, component)) {
                return@interfaceOption
            }
            if (component == "home_teleport") {
                homeTeleport(this) {
                    val map = dungeonMap
                    if (map == null) {
                        // Failsafe in-case someone gets stuck outside dungeoneering
                        set("in_dungeoneering", true)
                        DungeoneeringParty.leave(this)
                    } else {
                        tele(map.startTile())
                    }
                }
                return@interfaceOption
            }
            // Every spellbook's home teleport lands somewhere named after it, apart from the
            // modern one, which predates the convention. Anything else reaching here is a
            // spellbook we do not know about: the click has already been taken by takeOff above,
            // so say so rather than leaving the player with a button that does nothing.
            val destination = if (component == "lumbridge_home_teleport") "lumbridge_teleport" else component
            if (Areas.getOrNull(destination) == null) {
                logger.warn { "No destination for '$component'; nowhere to send ${this.name}." }
                return@interfaceOption
            }
            homeTeleport(this) {
                tele(Areas[destination].random())
                if (component == "lumbridge_home_teleport") {
                    set("click_your_heels_three_times_task", true)
                }
                start("home_teleport_timeout", TimeUnit.MINUTES.toSeconds(30).toInt(), epochSeconds())
            }
        }

        // Registered under the book's type ("modern") because takeOff is keyed by type, not spell.
        teleportTakeOff("modern") {
            if (it != "lumbridge_home_teleport") {
                return@teleportTakeOff true
            }
            val seconds = remaining("home_teleport_timeout", epochSeconds())
            if (seconds > 0) {
                val remaining = TimeUnit.SECONDS.toMinutes(seconds.toLong())
                message("You have to wait $remaining ${"minute".plural(remaining)} before trying this again.")
                false
            } else {
                !hasClock("teleport_delay")
            }
        }

        itemOption("Read", "*_teleport", handler = ::teleport)
        itemOption("Break", "*_teleport", handler = ::teleport)

        teleportRemoveItems("modern") { removeSpellItems(it) }
        teleportRemoveItems("ancient") { removeSpellItems(it) }
        teleportRemoveItems("lunar") { removeSpellItems(it) }
        teleportRemoveItems("dungeoneering") { removeSpellItems(it) }

        teleportTakeOff("modern") {
            when (it) {
                "ardougne_teleport" if (quest("plague_city") != "completed_with_spell") -> {
                    message("You haven't learnt how to cast this spell yet.")
                    false
                }
                "ape_atoll_teleport" -> questCompleted("recipe_for_disaster")
                else -> true
            }
        }

        teleportRemoveItems("scroll", ::removeItem)
        teleportRemoveItems("tablet", ::removeItem)
    }

    fun removeItem(player: Player, item: String): Boolean = player.inventory.remove(item)

    companion object {
        private val logger = InlineLogger("Teleports")

        /**
         * The long cast, ending in [arrive].
         *
         * Shared rather than inlined in the interface handler so that anything else which sends a
         * player home - a bot with nowhere left to walk to - does it as the spell does, with the
         * same animation and the same wait, rather than blinking out of existence.
         */
        fun homeTeleport(player: Player, arrive: Player.() -> Unit) {
            var total = 0
            for (i in 1 until 18) {
                val delay = AnimationDefinitions.get("home_tele_$i")["ticks", 0]
                player.weakQueue("home_teleport", total) {
                    player.start("teleport_delay", 1)
                    player.gfx("home_tele_$i")
                    player.anim("home_tele_$i")
                }
                total += delay
            }
            player.weakQueue("home_teleport", total) {
                player.start("teleport_delay", 1)
                player.arrive()
            }
        }

        /** Home, and the half hour before it can be done again. Shared with the bots. */
        fun lumbridgeHomeTeleport(player: Player) = homeTeleport(player) {
            tele(Areas["lumbridge_teleport"].random())
            set("click_your_heels_three_times_task", true)
            start("home_teleport_timeout", TimeUnit.MINUTES.toSeconds(30).toInt(), epochSeconds())
        }

        /**
         * Whether the spell would go off right now.
         *
         * Asks the handlers the click itself goes through rather than re-checking the timer by
         * hand. Every restriction on teleporting is registered there - the tutorial, a random
         * event, a quest disguise - and a copy of one of them let bots out of all the rest, and
         * would have missed every restriction added after it.
         */
        fun canHomeTeleport(player: Player): Boolean = Teleport.takeOff(player, "modern", "lumbridge_home_teleport")
    }

    fun teleport(player: Player, option: ItemOption) {
        val definition = Areas.getOrNull(option.item.id) ?: return
        val type = if (definition.tags.contains("scroll")) "scroll" else "tablet"
        Teleport.teleport(player, definition.area.random(player)!!, type, spell = option.item.id)
    }

    fun Player.cast(id: String, component: String) {
        val xp = Tables.intOrNull("spells.$component.xp") ?: 0
        val book = id.removeSuffix("_spellbook")
        Teleport.teleport(this, area = component, type = book, xp = xp / 10.0, spell = component)
    }
}
