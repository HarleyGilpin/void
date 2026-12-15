package content.bot

import WorldTest
import content.bot.allocation.BotProvisioner
import content.bot.allocation.BotSpawns
import content.minigame.stealing_creation.StealingCreation
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.data.definition.MapDefinitions
import world.gregs.voidps.engine.entity.character.npc.NPC
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.get
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.Zone
import world.gregs.voidps.type.setRandom
import java.io.File
import kotlin.random.Random

/**
 * Plays whole Stealing Creation games between teams of bots and writes each bot's score and reward points to a file,
 * for tuning how the bots play. Only runs when asked for, e.g.
 * `SC_SIM="label=baseline;seed=1;size=16;games=hard:hard,hard:hard,hard:hard;challenger=blue,blue,red" ./gradlew :game:test --tests content.bot.StealingCreationBotSimulation`
 * Each game is `blue:red` difficulty, [games] run at the same time in their own arenas with their own bots.
 */
@EnabledIfEnvironmentVariable(named = "SC_SIM", matches = ".+")
class StealingCreationBotSimulation : WorldTest() {

    private lateinit var manager: BotManager
    private lateinit var provisioner: BotProvisioner
    private var count = 0

    private class Game(val npc: NPC, val teams: Map<Player, String>, val challenger: String) {
        val last = mutableMapOf<Player, Map<String, Int>>()
        var ended = -1
    }

    @BeforeEach
    fun setup() {
        val maps = get<MapDefinitions>()
        for (x in 3112..3152 step 8) {
            for (y in 3608..3648 step 8) {
                val zone = Zone(x shr 3, y shr 3, 0)
                maps.loadZone(zone, zone, 0)
            }
        }
        createNPC("head_mystic", Tile(3134, 3633))
        manager = scripts.filterIsInstance<BotCommands>().single().manager
        provisioner = BotProvisioner(manager::activity)
    }

    @Test
    fun simulate() {
        val args = System.getenv("SC_SIM").split(";").associate { it.substringBefore("=") to it.substringAfter("=") }
        val label = args["label"] ?: "run"
        val size = args["size"]?.toInt() ?: 16
        val matches = (args["games"] ?: "hard:hard").split(",")
        val challengers = (args["challenger"] ?: "").split(",")
        setRandom(Random(args["seed"]?.toLong() ?: 1L))
        Settings.load(mapOf("stealingCreation.botDifficulty" to "hard", "stealingCreation.gameMinutes" to (args["minutes"] ?: "20")))
        val games = matches.mapIndexed { index, match ->
            val blue = team(size)
            val red = team(size)
            StealingCreation.start(blue, red)
            val npc = StealingCreation.controller(blue.first())!!
            npc["stealing_creation_bot_difficulty_blue"] = difficulties.indexOf(match.substringBefore(":"))
            npc["stealing_creation_bot_difficulty_red"] = difficulties.indexOf(match.substringAfter(":"))
            val challenger = challengers.getOrNull(index) ?: ""
            npc["stealing_creation_bot_challenger"] = challenger
            Game(npc, blue.associateWith { "blue" } + red.associateWith { "red" }, challenger)
        }
        val times = mutableListOf<Long>()
        var ticks = 0
        while (games.any { it.ended == -1 } && ticks < 3000) {
            val start = System.nanoTime()
            tick()
            times.add((System.nanoTime() - start) / 1000)
            ticks++
            for (game in games) {
                if (game.ended != -1) {
                    continue
                }
                if (game.npc.index == -1) {
                    game.ended = ticks
                    continue
                }
                for (player in game.teams.keys) {
                    game.last[player] = parts.associateWith { player["stealing_creation_$it", 0] } + ("score" to StealingCreation.score(player))
                }
            }
        }
        val out = StringBuilder()
        out.appendLine("SIM $label size=$size ticks=$ticks tick_ms_mean=${"%.2f".format(times.average() / 1000)} tick_ms_max=${times.max() / 1000} wall_s=${"%.1f".format(times.sum() / 1_000_000.0)}")
        for ((index, game) in games.withIndex()) {
            val totals = listOf("blue", "red").associateWith { team -> game.teams.filterValues { it == team }.keys.sumOf { game.last[it]?.get("score") ?: 0 } }
            val winner = totals.maxBy { it.value }.key
            out.appendLine("GAME $index match=${matches[index]} challenger=${game.challenger.ifEmpty { "none" }} ended=${game.ended} blue=${totals["blue"]} red=${totals["red"]} winner=$winner")
            for (team in listOf("blue", "red")) {
                val players = game.teams.filterValues { it == team }.keys
                val points = players.map { it["stealing_creation_reward_points", 0] }
                out.appendLine("TEAM $index $team points_mean=${"%.2f".format(points.average())} points_min=${points.min()} kills=${players.sumOf { game.last[it]?.get("kills") ?: 0 }} deaths=${players.sumOf { game.last[it]?.get("deaths") ?: 0 }}")
                for ((role, members) in players.groupBy { it.bot.role }) {
                    val mean = { key: String -> members.map { game.last[it]?.get(key) ?: 0 }.average().toInt() }
                    out.appendLine("ROLE $index $team $role n=${members.size} points=${"%.2f".format(members.map { it["stealing_creation_reward_points", 0] }.average())} score=${mean("score")} gathered=${mean("gathered")} processed=${mean("processed")} deposited=${mean("deposited") * 2} damage=${mean("damage")}")
                }
            }
        }
        File("build/sc-sim").mkdirs()
        File("build/sc-sim/$label.txt").writeText(out.toString())
        println(out)
    }

    /**
     * Ten skillers and two player-killers of each style, the mix the role weights give
     */
    private fun team(size: Int): List<Player> {
        val killers = size * 6 / 16
        return List(size) { index ->
            spawn(if (index >= killers) "stealing_creation_skiller" else listOf("stealing_creation_pk", "stealing_creation_pk_ranged", "stealing_creation_pk_magic")[index % 3])
        }
    }

    private fun spawn(roleId: String): Player {
        val allocation = BotSpawns.get("stealing_creation")
        val role = allocation.role(roleId)!!
        val player = createPlayer(Areas["stealing_creation_exit"].random(), name = "sc_sim_${count++}")
        val bot = Bot(player)
        player["bot"] = bot
        bot.allocation = allocation.id
        bot.role = role.id
        provisioner.provision(bot, role, allocation.config.starterItems)
        manager.add(bot)
        bot.pinned = role.activity
        bot.available.clear()
        bot.available.add(role.activity)
        manager.assign(bot, role.activity)
        return player
    }

    private companion object {
        private val difficulties = listOf("easy", "normal", "hard")
        private val parts = listOf("gathered", "processed", "deposited", "damage", "kills", "deaths")
    }
}
