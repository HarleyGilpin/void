package content.minigame.stealing_creation

import content.entity.effect.clearTransform
import content.entity.effect.transform
import content.entity.player.dialogue.Neutral
import content.entity.player.dialogue.type.choice
import content.entity.player.dialogue.type.npc
import content.entity.player.effect.energy.MAX_RUN_ENERGY
import content.entity.player.effect.energy.runEnergy
import content.minigame.stealing_creation.StealingCreation.Companion.controller
import content.minigame.stealing_creation.StealingCreation.Companion.plot
import content.minigame.stealing_creation.StealingCreation.Companion.plotType
import world.gregs.voidps.engine.Script
import world.gregs.voidps.engine.client.message
import world.gregs.voidps.engine.client.ui.open
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.Level.has
import world.gregs.voidps.engine.entity.obj.GameObject
import world.gregs.voidps.type.Direction
import world.gregs.voidps.type.Tile

/**
 * Obstacles and features placed around the arena: rifts and walls to cross, fog to hide in, altars to recharge at
 * and the mystics in each base.
 * https://runescape.wiki/w/Stealing_Creation?oldid=5087110#Arena
 */
class StealingCreationArena : Script {

    init {
        objectOperate("Jump", "stealing_creation_rift") { (target) ->
            cross(target, Skill.Agility, RIFT_LEVEL, "wild_ditch_jump", RIFT_DISTANCE, delay = 60, startDelay = 33)
        }

        objectOperate("Climb", "stealing_creation_wall*") { (target) ->
            cross(target, Skill.Agility, WALL_LEVEL, "stealing_creation_climb_wall", WALL_DISTANCE)
        }

        objectOperate("Pray", "stealing_creation_altar") {
            if (controller(this) == null) {
                return@objectOperate
            }
            anim("altar_pray")
            levels.set(Skill.Prayer, levels.getMax(Skill.Prayer))
            levels.set(Skill.Summoning, levels.getMax(Skill.Summoning))
            runEnergy = MAX_RUN_ENERGY
            message("The power of creation itself washes through you, making you feel rejuvenated.")
        }

        moved {
            val npc = controller(this) ?: return@moved
            val index = plot(npc, tile)
            val inFog = index != -1 && plotType(npc, index) == "fog"
            if (inFog && !get("stealing_creation_fog", false)) {
                set("stealing_creation_fog", true)
                // A model-less npc, players are hidden from view inside the fog
                transform("rupert_the_beard_3")
            } else if (!inFog && get("stealing_creation_fog", false)) {
                clear("stealing_creation_fog")
                clearTransform()
            }
        }

        npcOperate("Talk-to", "stealing_creation_mystic*") {
            if (controller(this) == null) {
                return@npcOperate
            }
            npc<Neutral>("Do you wish to leave the game? You won't be able to join another game for five minutes.") // TODO proper message
            choice {
                option("Yes, I want to leave.") {
                    StealingCreation.leave(this, deserter = true)
                }
                option("No, I'll keep playing.")
            }
        }

        npcOperate("Show-clay", "stealing_creation_mystic*") {
            if (controller(this) != null) {
                open("stealing_creation_clay_status")
            }
        }
    }

    /**
     * Jumps or climbs across an obstacle to the opposite side from where the player stands
     */
    private suspend fun Player.cross(target: GameObject, skill: Skill, level: Int, animation: String, distance: Int, delay: Int = distance * 30, startDelay: Int = 0) {
        if (controller(this) == null || !has(skill, level, message = true)) {
            return
        }
        val direction = Direction.cardinal.minByOrNull { target.tile.add(it).distanceTo(tile) }?.inverse() ?: return
        val destination = Tile(tile.x + direction.delta.x * distance, tile.y + direction.delta.y * distance, tile.level)
        face(direction)
        anim(animation)
        exactMoveDelay(destination, delay, direction, startDelay)
    }

    companion object {
        private const val RIFT_LEVEL = 40
        private const val RIFT_DISTANCE = 3
        private const val WALL_LEVEL = 60
        private const val WALL_DISTANCE = 2
    }
}
