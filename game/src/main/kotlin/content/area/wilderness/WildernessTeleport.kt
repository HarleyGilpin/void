package content.area.wilderness

import content.skill.magic.book.modern.teleBlocked
import world.gregs.voidps.engine.Script
import world.gregs.voidps.engine.client.message
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.entity.character.player.Player

/**
 * What the Wilderness does to teleporting: nothing above level 20 (30 for jewellery), and nothing
 * at all under Tele Block.
 *
 * Registered under each type that reaches [world.gregs.voidps.engine.entity.character.player.Teleport.teleport]
 * with a spell or an item - the spellbooks, tablets, scrolls and jewellery - rather than under
 * "*", because take-off is keyed by type and a wildcard handler is not told which. Obelisks and
 * levers have their own rules and keep them.
 */
class WildernessTeleport : Script {

    init {
        for (type in TYPES) {
            teleportTakeOff(type) { allowed(this, type) }
        }
    }

    companion object {
        private val TYPES = listOf("modern", "ancient", "lunar", "dungeoneering", "tablet", "scroll", "jewellery")

        /** The deepest level a [type] teleport works from. */
        fun limit(type: String): Int = if (type == "jewellery") Settings["wilderness.teleportLimit.jewellery", 30] else Settings["wilderness.teleportLimit", 20]

        /**
         * Whether [player] may teleport by [type] from where they stand, telling them if not.
         *
         * Also asked by jewellery before it spends a charge, since take-off runs after that.
         */
        fun allowed(player: Player, type: String): Boolean {
            if (player.teleBlocked) {
                player.message("A magical force has stopped you from teleporting.")
                return false
            }
            if (!player.inWilderness) {
                return true
            }
            val limit = limit(type)
            if (player.wildernessLevel > limit) {
                player.message("You can't teleport above level $limit Wilderness.")
                return false
            }
            return true
        }
    }
}
