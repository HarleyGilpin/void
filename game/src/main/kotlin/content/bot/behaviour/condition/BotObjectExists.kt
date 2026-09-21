package content.bot.behaviour.condition

import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.obj.GameObjects

/**
 * An object [id] stands at [x], [y] - or, with [present] false, does not: a gate that has been
 * opened is no longer the closed gate, wherever the open one swung to.
 */
data class BotObjectExists(val id: String, val x: Int, val y: Int, val present: Boolean = true) : Condition(900) {
    override fun keys() = setOf("obj:$id")
    override fun events() = setOf("object")
    override fun check(player: Player) = (GameObjects.findOrNull(player.tile.copy(x, y), id) != null) == present
}
