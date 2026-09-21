package content.bot.combat

import content.bot.bot
import content.bot.isBot
import world.gregs.voidps.engine.Script
import world.gregs.voidps.engine.client.variable.hasClock
import world.gregs.voidps.engine.client.variable.start
import world.gregs.voidps.engine.entity.World
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.event.AuditLog

/**
 * A bot set upon by a player takes flight, after a moment.
 *
 * Only bots with a `flee_delay` - rolled per bot by their role - and only when the damage came
 * from a player. The delay is what a script reacting to its own hitpoints took to notice; the
 * `fleeing` variable is what the role's flee reactives read, and it is cleared the moment the bot
 * is out of the Wilderness, so the next trip starts fresh. What the bot does about it - run for
 * where a tablet works, break one, rub a glory, or keep clicking under Tele Block until it dies
 * - is the role's template's business.
 */
class BotFlight : Script {

    init {
        combatDamage("*") { damage ->
            val source = damage.source
            if (!isBot) {
                return@combatDamage
            }
            // Every hit a role bot takes, with what it had left: what a death can be read against.
            if (!bot.wanders) {
                AuditLog.event(this, "bot_hit", if (source is Player) source.accountName else source.toString(), damage.type, damage.damage, levels.get(Skill.Constitution))
            }
            if (source !is Player || source.isBot) {
                return@combatDamage
            }
            val delay = variables.get<Int>(FLEE_DELAY) ?: return@combatDamage
            if (get(FLEEING, false) || hasClock(FLEE_REACTION)) {
                return@combatDamage
            }
            start(FLEE_REACTION, delay)
            val name = accountName
            World.queue("flee_$name", initialDelay = delay) {
                val bot = Players.find(name) ?: return@queue
                bot[FLEEING] = true
                AuditLog.event(bot, "bot_flee", source.accountName, delay)
            }
        }

        // What a player is hitting the bot with, for the few ticks after each swing: the role's
        // pray reactives put up the protection that matches, and take it down when this runs out.
        combatAttack("*") { attack ->
            val target = attack.target
            if (isBot || target !is Player || !target.isBot) {
                return@combatAttack
            }
            target[PK_STYLE] = attack.type
            target.start(PK_ATTACKED, PK_TICKS)
        }

        exited("wilderness") {
            if (isBot && get(FLEEING, false)) {
                clear(FLEEING)
            }
        }
    }

    companion object {
        const val FLEEING = "fleeing"
        const val FLEE_DELAY = "flee_delay"
        const val FLEE_REACTION = "flee_reaction"

        /** The style of the last player attack on the bot: melee, range or magic. */
        const val PK_STYLE = "pk_style"

        /** Set for [PK_TICKS] after each player attack; protection prayers hold while it runs. */
        const val PK_ATTACKED = "pk_attacked"
        const val PK_TICKS = 8
    }
}
