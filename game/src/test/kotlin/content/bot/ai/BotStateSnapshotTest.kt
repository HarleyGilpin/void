package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BotStateSnapshotTest {

    @Test
    fun `Skill level buckets change at the documented boundaries`() {
        val boundaries = listOf(
            1 to "novice", 9 to "novice", 10 to "beginner", 29 to "beginner",
            30 to "competent", 49 to "competent", 50 to "skilled", 69 to "skilled",
            70 to "expert", 89 to "expert", 90 to "master", 99 to "master",
        )
        for ((level, expected) in boundaries) {
            assertEquals(expected, BotStateSnapshot.level(level), "level $level")
        }
    }

    @Test
    fun `Combat level buckets change at the documented boundaries`() {
        // Combat runs to 138, so it cannot reuse the skill bands: level 99 is a master miner and
        // a merely high level fighter.
        val boundaries = listOf(
            3 to "brand new", 19 to "brand new", 20 to "low level", 44 to "low level",
            45 to "mid level", 74 to "mid level", 75 to "high level", 99 to "high level",
            100 to "very high level", 125 to "very high level", 126 to "maxed", 138 to "maxed",
        )
        for ((level, expected) in boundaries) {
            assertEquals(expected, BotStateSnapshot.combat(level), "combat $level")
        }
    }
}
