package content.bot.behaviour.condition

import content.bot.Bot
import content.skill.magic.book.modern.teleBlockCounter
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.combatLevel
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import world.gregs.voidps.type.Tile

/** Levels run (y - 3520) / 8 + 1 in the Wilderness: y 3672 is level 20, 3680 is 21. */
class BotWildernessConditionsTest {

    private var index = 0

    private fun player(tile: Tile, name: String = "bot", combat: Int = 60): Player {
        val player = Player(index = ++index, tile = tile, accountName = name)
        player.experience.player = player
        player.levels.link(player, PlayerLevels(player.experience))
        for (skill in listOf(Skill.Attack, Skill.Strength, Skill.Defence, Skill.Constitution)) {
            player.levels.set(skill, if (skill == Skill.Constitution) combat * 10 else combat)
        }
        // The engine works this out on level-up; a bare player has to be told.
        player.combatLevel = combat
        return player
    }

    @AfterEach
    fun tearDown() {
        Players.clear()
    }

    @Test
    fun `A level band reads the tile, and nought outside the Wilderness`() {
        assertTrue(BotWildernessLevel(max = 20).check(player(Tile(3100, 3672))))
        assertFalse(BotWildernessLevel(max = 20).check(player(Tile(3100, 3680))))
        assertTrue(BotWildernessLevel(min = 21).check(player(Tile(3100, 3680))))
        assertTrue(BotWildernessLevel(max = 20).check(player(Tile(3222, 3218))), "Lumbridge is level nought")
    }

    @Test
    fun `Tele Block is read either way round`() {
        val player = player(Tile(3100, 3680))
        assertTrue(BotTeleBlocked(equals = false).check(player))
        player.teleBlockCounter = 50
        assertTrue(BotTeleBlocked(equals = true).check(player))
        assertFalse(BotTeleBlocked(equals = false).check(player))
    }

    @Test
    fun `All holds only when every child does`() {
        val player = player(Tile(3100, 3680))
        assertTrue(BotAllCondition(listOf(BotWildernessLevel(min = 21), BotTeleBlocked(equals = false))).check(player))
        player.teleBlockCounter = 50
        assertFalse(BotAllCondition(listOf(BotWildernessLevel(min = 21), BotTeleBlocked(equals = false))).check(player))
    }

    @Test
    fun `A player who could attack, close by in the Wilderness, is a pker near`() {
        val bot = player(Tile(3100, 3680))
        bot["in_wilderness"] = true
        bot["bot"] = Bot(bot)
        val pker = player(Tile(3105, 3682), name = "pker", combat = 62)
        Players.add(bot)
        Players.add(pker)

        assertTrue(BotPkerNear(radius = 10).check(bot))
    }

    @Test
    fun `A player out of reach is not`() {
        val bot = player(Tile(3100, 3680))
        bot["in_wilderness"] = true
        bot["bot"] = Bot(bot)
        val far = player(Tile(3130, 3700), name = "far", combat = 62)
        Players.add(bot)
        Players.add(far)

        assertFalse(BotPkerNear(radius = 10).check(bot))
    }

    @Test
    fun `A player far outside the combat band is not`() {
        val bot = player(Tile(3100, 3680))
        bot["in_wilderness"] = true
        bot["bot"] = Bot(bot)
        val giant = player(Tile(3102, 3681), name = "giant", combat = 120)
        Players.add(bot)
        Players.add(giant)

        assertFalse(BotPkerNear(radius = 10).check(bot))
    }
}
