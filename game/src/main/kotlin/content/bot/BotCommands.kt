@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)

package content.bot

import com.github.michaelbull.logging.InlineLogger
import content.bot.ai.BotAiLog
import content.bot.behaviour.action.BotSwitchLoadout
import content.bot.behaviour.condition.BotEquipmentSetup
import content.bot.behaviour.condition.BotInventorySetup
import content.bot.combat.ClanWarsBotContext
import content.bot.combat.CombatBotContext
import content.bot.combat.CombatTier
import content.bot.trade.BotResources
import content.entity.combat.dead
import content.entity.combat.killer
import content.entity.player.bank.bank
import content.entity.player.combat.special.MAX_SPECIAL_ATTACK
import content.entity.player.combat.special.specialAttack
import content.entity.player.combat.special.specialAttackEnergy
import kotlinx.coroutines.*
import world.gregs.voidps.engine.Contexts
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.Script
import world.gregs.voidps.engine.client.PlayerAccountLoader
import world.gregs.voidps.engine.client.command.adminCommand
import world.gregs.voidps.engine.client.command.intArg
import world.gregs.voidps.engine.client.command.stringArg
import world.gregs.voidps.engine.client.message
import world.gregs.voidps.engine.client.ui.chat.plural
import world.gregs.voidps.engine.client.variable.start
import world.gregs.voidps.engine.client.variable.stop
import world.gregs.voidps.engine.data.AccountManager
import world.gregs.voidps.engine.data.Settings
import world.gregs.voidps.engine.data.definition.AccountDefinitions
import world.gregs.voidps.engine.data.definition.Areas
import world.gregs.voidps.engine.data.definition.EnumDefinitions
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.data.definition.StructDefinitions
import world.gregs.voidps.engine.entity.MAX_PLAYERS
import world.gregs.voidps.engine.entity.World
import world.gregs.voidps.engine.entity.character.move.running
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.appearance
import world.gregs.voidps.engine.entity.character.player.chat.ChatType
import world.gregs.voidps.engine.entity.character.player.name
import world.gregs.voidps.engine.entity.character.player.sex
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.Level
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.event.AuditLog
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.equipment
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.transact.operation.AddItem.add
import world.gregs.voidps.engine.inv.transact.operation.ClearItem.clear
import world.gregs.voidps.engine.timer.*
import world.gregs.voidps.network.client.DummyClient
import world.gregs.voidps.network.login.protocol.visual.update.player.BodyColour
import world.gregs.voidps.network.login.protocol.visual.update.player.BodyPart
import world.gregs.voidps.type.Tile
import world.gregs.voidps.type.random
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.text.toIntOrNull

/** How many bots `::bot_info` lists to the console before asking for a name. */
private const val INFO_BOTS = 40

class BotCommands(
    val loader: PlayerAccountLoader,
    val manager: BotManager,
    val accounts: AccountManager,
    accountDefinitions: AccountDefinitions,
) : Script {

    private val combatBotsLogger = InlineLogger("CombatBots")
    val bots = mutableListOf<Player>()
    val names = mutableListOf<String>()

    /** The roles - sorts of bot made for one job - from roles.toml. */
    private var roles = BotRoles()

    /** Names in use, so a generated one is never a player's. */
    private val accountNames = accountDefinitions.displayNames
    private val combatBotTiers = mutableMapOf<String, CombatTier>()

    var counter = 0
    val contexts = mutableListOf<CombatBotContext>()

    init {
        // Combat-bot contexts. New minigames register a CombatBotContext here so the generic
        // dispatchers below (playerDeath, entered, maintain timer, ::combatbots) pick them up
        // without touching this file.
        contexts.add(ClanWarsBotContext())

        worldTimerStart("bot_spawn") { TimeUnit.SECONDS.toTicks(Settings["bots.spawnSeconds", 60]) }

        worldTimerTick("bot_spawn") {
            if (counter > Settings["bots.count", 0]) {
                return@worldTimerTick Timer.CANCEL
            }
            spawn()
            return@worldTimerTick Timer.CONTINUE
        }

        worldTimerStart("role_bot_spawn") { TimeUnit.SECONDS.toTicks(Settings["bots.spawnSeconds", 60]) }

        // One at a time across every role, until each has as many as its count says - and kept
        // running, so a role bot that dies and is retired is replaced on the same interval.
        worldTimerTick("role_bot_spawn") {
            val kind = roles.all.firstOrNull { kind -> (nuked[kind.id] ?: 0) <= GameLoop.tick && manager.bots.count { it.archetype == kind.id } < kind.count() }
            if (kind != null) {
                spawnRole(kind)
            }
            return@worldTimerTick Timer.CONTINUE
        }

        // Per-context auto-spawn timers — every arena that any registered context lists in
        // autospawnArenaKeys() gets its own maintain timer. Wired once at script init; the
        // timer body re-resolves the context in case settings reload changes it.
        for (context in contexts) {
            for (arenaKey in context.autospawnArenaKeys()) {
                val timerName = "combat_spawn_$arenaKey"
                worldTimerStart(timerName) { context.autospawnIntervalTicks(arenaKey) }
                worldTimerTick(timerName) {
                    maintainCombatArena(context, arenaKey)
                    Timer.CONTINUE
                }
            }
        }

        playerDespawn {
            if (isBot) {
                manager.remove(bot)
                combatBotTiers.remove(accountName)
            }
        }

        playerDeath {
            val tier = combatBotTiers[accountName] ?: return@playerDeath
            val context = contexts.firstOrNull { it.handles(tier) } ?: return@playerDeath
            if (get("debug", false)) {
                combatBotsLogger.info { "playerDeath fired for '$accountName', tier=${tier.activityId}, context=${context.id}" }
            }
            // Drop policy is the context's call (dangerous-arena bots drop kit; safe-arena
            // bots keep theirs to avoid duplicating the loadout on the floor after applyTier).
            if (!context.shouldDropItems(this, tier)) {
                it.dropItems = false
            }
            // Override default home respawn — drop the bot back inside the arena's spawn area.
            val respawn = context.respawnTile(tier)
            if (respawn != null) {
                it.teleport = respawn
            }
            val capturedAccount = accountName
            World.queue("respawn_tier_$capturedAccount", initialDelay = 10) {
                val target = Players.find(capturedAccount) ?: return@queue
                if (!target.isBot) return@queue
                val freshBot = target.bot
                applyTier(freshBot, tier)
                manager.stop(freshBot)
                freshBot.blocked.remove(tier.activityId)
                freshBot.evaluate.clear()
                freshBot.previous = null
            }
        }

        // A role bot that dies is done. It drops what it had to whoever killed it, stands where
        // it comes back for a while - most scripts broke on death - and goes; the role's count
        // timer replaces it with a fresh account on its usual interval.
        playerDeath {
            if (!isBot || bot.wanders || combatBotTiers.containsKey(accountName)) {
                return@playerDeath
            }
            val name = accountName
            val minutes = random.nextInt(Settings["bots.roles.deathIdleMinutes.min", 1], Settings["bots.roles.deathIdleMinutes.max", 10] + 1)
            AuditLog.event(this, "bot_retired", minutes)
            World.queue("retire_$name", initialDelay = 10) {
                val target = Players.find(name) ?: return@queue
                if (target.isBot) {
                    manager.remove(target.bot)
                }
            }
            World.queue("despawn_$name", initialDelay = TimeUnit.MINUTES.toTicks(minutes)) {
                val target = Players.find(name) ?: return@queue
                Script.launch {
                    accounts.logout(target, true)
                }
            }
        }

        playerDeath {
            // PvP bots have dropItems=false in the prior handler, so no loot to scan for.
            if (isBot) return@playerDeath
            val slayer = killer as? Player ?: return@playerDeath
            if (!slayer.isBot) return@playerDeath
            slayer.start("loot_pending", LOOT_PENDING_TICKS)
            slayer["loot_drop_tile"] = tile.id
        }

        // Wire one `entered` listener per area any context subscribes to. The handler
        // dispatches by tier → context. Adding a new subscribed area in a new context works
        // automatically as long as that context is registered before this init block runs.
        for (areaId in contexts.flatMapTo(mutableSetOf()) { it.subscribedAreas }) {
            entered(areaId) {
                val tier = combatBotTiers[accountName] ?: return@entered
                val context = contexts.firstOrNull { it.handles(tier) } ?: return@entered
                // Death sequence also fires entered(...) while dead is still true; skip those
                // — playerDeath already schedules a delayed applyTier and we don't want to
                // double up.
                if (dead) return@entered
                context.onAreaEntered(this, tier, areaId)
                if (!context.shouldRefreshOnAreaEntered(this, tier, areaId)) return@entered
                // Restock kit before any portal-entry resolver walks the bot back; without
                // this the bot re-enters the arena with empty inventory and gets stuck/killed.
                val freshBot = bot
                applyTier(freshBot, tier)
                manager.stop(freshBot)
                freshBot.blocked.remove(tier.activityId)
                freshBot.evaluate.clear()
                freshBot.previous = null
            }
        }

        worldSpawn {
            loadSettings()
        }

        settingsReload {
            loadSettings()
        }

        adminCommand("bots", intArg("count", optional = true), desc = "Spawn (count) number of bots where you are standing", handler = ::spawn)
        adminCommand("role_bots", stringArg("kind", desc = "A role from roles.toml", autofill = { roles.ids }), intArg("count", optional = true), desc = "Spawn (count, default 1) bots of a role where that role appears", handler = ::roleBots)
        adminCommand("role_nuke", stringArg("role", desc = "A role, a prefix such as green_dragons, or all", autofill = { roles.ids + "all" }), intArg("minutes", optional = true), desc = "Despawn every bot of the role(s) and keep them away for (minutes, default 60)", handler = ::roleNuke)
        adminCommand("clear_bots", intArg("count", optional = true), desc = "Clear all or some amount of bots", handler = ::clear)
        adminCommand("bot", stringArg("task", optional = true, autofill = manager.activityNames), desc = "Toggle yourself on/off as a bot player", handler = ::toggle)
        adminCommand("bot_info", stringArg("name", optional = true, desc = "Filter by bot name", autofill = accountDefinitions.displayNames.keys), desc = "Print bot info", handler = ::info)
        adminCommand("combatbots", stringArg("arena", autofill = { contexts.flatMap { it.arenaKeys() }.toSet() }), intArg("count", optional = true), desc = "Spawn combat bots for a named arena", handler = ::combatBots)
        adminCommand("bot_stress", intArg("ticks", optional = true), intArg("warmup", optional = true), desc = "Measure BotManager perf for N ticks (default 500); optional warmup ticks delay measurement.", handler = ::botStress)
        adminCommand("bot_ai", stringArg("mode", optional = true, autofill = setOf("on", "off", "echo", "quiet")), desc = "Show recent bot activity model decisions, or toggle logging with on/off/echo/quiet.", handler = ::botAi)
        adminCommand(
            "bot_seed",
            stringArg("name", desc = "Bot name, or 'all' for every bot", autofill = accountDefinitions.displayNames.keys),
            intArg("amount", optional = true),
            stringArg("item", optional = true, desc = "One resource rather than every one", autofill = { BotResources.ids }),
            desc = "Put (amount, default 100) of everything a bot sells - or one item - in its bank, to try a trip to the exchange or a trade.",
            handler = ::botSeed,
        )
        adminCommand(
            "bot_order",
            stringArg("name", desc = "Bot name, or 'all' for every bot", autofill = accountDefinitions.displayNames.keys),
            stringArg("activity", autofill = manager.activityNames),
            intArg("seconds", optional = true),
            desc = "Tell a bot (or all of them) to drop what it's doing and do an activity for a while.",
            handler = ::botOrder,
        )
    }

    /**
     * Fill a bot's bank the way an hour of gathering would, without the hour.
     *
     * Everything the activity table says bots gather, or one item, straight into the bank, so a
     * trip to the exchange (needs enough banked) or a sale to a player can be tried on the spot.
     */
    fun botSeed(player: Player, args: List<String>) {
        val name = args.getOrNull(0) ?: return
        val amount = args.getOrNull(1)?.toIntOrNull() ?: 100
        val item = args.getOrNull(2)
        if (amount < 1) {
            player.message("bot_seed: amount must be at least 1.", ChatType.Console)
            return
        }
        if (item != null && ItemDefinitions.getOrNull(item) == null) {
            player.message("bot_seed: no item called '$item'.", ChatType.Console)
            return
        }
        val bots = if (name.equals("all", ignoreCase = true)) manager.bots.toList() else manager.bots.filter { it.player.name.equals(name, ignoreCase = true) }
        if (bots.isEmpty()) {
            player.message("bot_seed: no bot called '$name'.", ChatType.Console)
            return
        }
        for (bot in bots) {
            // Its own six kinds when it has a sort, so the trip that follows is the one it would
            // make; everything gathered for a bot of no sort, which is at least something.
            val items = if (item != null) setOf(item) else BotResources.sellable(bot).ifEmpty { BotResources.ids }
            var added = 0
            for (id in items) {
                if (bot.player.bank.add(id, amount)) {
                    added++
                }
            }
            // The bank counts as changed for the activities that watch it, so a trip can start
            // without waiting for the bot to bank something itself.
            bot.evaluate.add("inv:bank")
            player.message("bot_seed: $amount of $added ${"item".plural(added)} into ${bot.player.name}'s bank.", ChatType.Console)
        }
    }

    /** The same path a spoken order takes, with no model in the way. */
    fun botOrder(player: Player, args: List<String>) {
        val name = args.getOrNull(0) ?: return
        val activity = args.getOrNull(1) ?: return
        val ticks = TimeUnit.SECONDS.toTicks(args.getOrNull(2)?.toIntOrNull() ?: 300)
        if (!manager.activityNames.contains(activity)) {
            player.message("bot_order: no activity called '$activity'.", ChatType.Console)
            return
        }
        val bots = if (name.equals("all", ignoreCase = true)) manager.bots.toList() else manager.bots.filter { it.player.name.equals(name, ignoreCase = true) }
        if (bots.isEmpty()) {
            player.message("bot_order: no bot called '$name'.", ChatType.Console)
            return
        }
        val ordered = bots.count { manager.order(it, activity, ticks) }
        player.message("bot_order: $ordered of ${bots.size} bots now doing '$activity' for $ticks ticks.", ChatType.Console)
    }

    @Suppress("UNUSED_PARAMETER")
    fun botAi(player: Player, args: List<String>) {
        when (args.getOrNull(0)?.lowercase()) {
            "on" -> {
                BotAiLog.enabled = true
                player.message("bot_ai: decision logging on.", ChatType.Console)
                return
            }
            "off" -> {
                BotAiLog.enabled = false
                player.message("bot_ai: decision logging off.", ChatType.Console)
                return
            }
            "echo" -> {
                BotAiLog.echo = true
                player.message("bot_ai: echoing decisions to the server log.", ChatType.Console)
                return
            }
            "quiet" -> {
                BotAiLog.echo = false
                player.message("bot_ai: no longer echoing decisions.", ChatType.Console)
                return
            }
        }
        if (!BotAiLog.enabled) {
            player.message("bot_ai: decision logging is off; use '::bot_ai on'.", ChatType.Console)
            return
        }
        val decisions = BotAiLog.recent()
        if (decisions.isEmpty()) {
            player.message("bot_ai: no decisions recorded yet.", ChatType.Console)
            return
        }
        player.message("bot_ai: last ${decisions.size} decisions", ChatType.Console)
        for (decision in decisions) {
            player.message("  [${decision.tick}] $decision", ChatType.Console)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun botStress(player: Player, args: List<String>) {
        val ticks = args.getOrNull(0)?.toIntOrNull() ?: 500
        val warmup = args.getOrNull(1)?.toIntOrNull() ?: 0
        if (ticks <= 0) {
            player.message("bot_stress: ticks must be > 0.", ChatType.Console)
            return
        }
        if (BotMetrics.measuring) {
            player.message("bot_stress: a measurement is already running.", ChatType.Console)
            return
        }
        val invokerName = player.accountName
        val onComplete: (List<String>) -> Unit = { lines ->
            val target = Players.find(invokerName)
            if (target != null) {
                for (line in lines) {
                    target.message(line, ChatType.Console)
                }
            }
        }
        if (warmup > 0) {
            player.message("bot_stress: warmup=$warmup ticks, then measure ticks=$ticks.", ChatType.Console)
            World.queue("bot_stress_warmup", initialDelay = warmup) {
                BotMetrics.start(ticks, label = "bots=${manager.bots.size}", onComplete = onComplete)
            }
        } else {
            player.message("bot_stress: measuring ticks=$ticks (bots=${manager.bots.size}).", ChatType.Console)
            BotMetrics.start(ticks, label = "bots=${manager.bots.size}", onComplete = onComplete)
        }
    }

    private fun loadSettings() {
        if (Settings["bots.count", 0] > 0) {
            World.timers.start("bot_spawn")
        }
        roles = BotRoles().load(Settings["bots.roles", "./data/bot/roles.toml"])
        if (roles.all.any { it.count() > 0 }) {
            World.timers.start("role_bot_spawn")
        }
        if (!Settings["bots.numberedNames", false]) {
            names.clear()
            names.addAll(File(Settings["bots.names"]).readLines())
        }
        for (context in contexts) {
            context.load()
        }
        for (context in contexts) {
            for (arenaKey in context.autospawnArenaKeys()) {
                if (context.autospawnTarget(arenaKey) > 0) {
                    World.timers.start("combat_spawn_$arenaKey")
                }
            }
        }
    }

    private fun maintainCombatArena(context: CombatBotContext, arenaKey: String) {
        val target = context.autospawnTarget(arenaKey)
        if (target <= 0) return
        val current = combatBotTiers.values.count { context.arenaContains(arenaKey, it) }
        if (current >= target) return
        spawnCombatBot(context, arenaKey)
    }

    @Suppress("UNUSED_PARAMETER")
    fun spawn(player: Player, args: List<String>) {
        val count = args[0].toIntOrNull() ?: 1
        // Where the person asking is standing, rather than one of the usual city spots: bots
        // summoned by hand are wanted here, to be talked to or followed about.
        val tile = player.tile
        GlobalScope.launch {
            repeat(count) {
                if (it % Settings["network.maxLoginsPerTick", 25] == 0) {
                    suspendCancellableCoroutine { cont ->
                        World.queue("bot_$counter") {
                            cont.resume(Unit)
                        }
                    }
                }
                spawn(tile)
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun clear(player: Player, args: List<String>) {
        val count = args.getOrNull(0)?.toIntOrNull() ?: MAX_PLAYERS
        World.queue("bot_clear") {
            runBlocking {
                var removed = 0
                for (bot in manager.bots) {
                    if (bot.player.client != null && bot.player.client !is DummyClient) {
                        continue
                    }
                    manager.remove(bot)
                    Script.launch {
                        accounts.logout(bot.player, true)
                    }
                    if (++removed >= count) {
                        break
                    }
                }
            }
        }
    }

    fun info(player: Player, args: List<String>) {
        if (player.isBot) {
            player.message("Available activities:", ChatType.Console)
            for (activity in player.bot.available) {
                player.message("  $activity", ChatType.Console)
            }
        }
        val filter = args.getOrNull(0)
        // The console rather than the journal: a frame line names the action and its arguments,
        // and the journal cut those off where they were most needed.
        var shown = 0
        for (bot in manager.bots) {
            if (filter != null && !filter.equals(bot.player.name, ignoreCase = true)) {
                continue
            }
            if (++shown > INFO_BOTS) {
                player.message("... and ${manager.bots.size - INFO_BOTS} more; name one to see it.", ChatType.Console)
                break
            }
            player.message(bot.player.name, ChatType.Console)
            for (frame in bot.frames) {
                // Which step, not only which behaviour: a stalled frame is one action of several.
                val action = frame.behaviour.actions.getOrNull(frame.index)?.let { " ${frame.index + 1}/${frame.behaviour.actions.size} $it" } ?: ""
                player.message("  ${frame.behaviour.id} - ${frame.state}$action", ChatType.Console)
            }
        }
        if (shown == 0) {
            player.message(if (filter == null) "No bots." else "No bot called '$filter'.", ChatType.Console)
        }
    }

    fun toggle(player: Player, args: List<String>) {
        if (player.isBot) {
            manager.remove(player.bot)
            player.clear("bot")
            player.message("Bot disabled.")
        } else {
            val bot = player.initBot()
            manager.add(bot)
            if (args.getOrNull(0)?.isNotBlank() == true) {
                bot.available.clear()
                val name = args[0]
                bot.blocked.remove(name)
                bot.available.add(name)
                manager.assign(bot, name)
            }
            player.message("Bot enabled.")
        }
    }

    /** A bot of a role, where that role appears, with what it appears with - and, for a farm, a farm's name and look. */
    fun spawnRole(kind: BotRole) = spawn(
        kind.tile,
        name = if (kind.names == "farm") BotNames.farm { name -> accountNames.containsKey(name) || Players.find(name) != null } else null,
        appearance = kind.appearance != "default",
    ) { player, bot -> kind.prepare(player, bot) }

    /** Roles put out of action by ::role_nuke, and the tick each comes back. */
    private val nuked = mutableMapOf<String, Int>()

    /**
     * Every bot of the roles named - one, or a prefix, or all - goes, and none come back for a
     * while. An event for the players: the farm got banned.
     */
    fun roleNuke(player: Player, args: List<String>) {
        val which = args.getOrNull(0) ?: "all"
        val minutes = args.getOrNull(1)?.toIntOrNull() ?: 60
        val targets = roles.all.filter { which == "all" || it.id == which || it.id.startsWith(which) }
        if (targets.isEmpty()) {
            player.message("role_nuke: no role called or starting with '$which'; one of ${roles.ids}.", ChatType.Console)
            return
        }
        val until = GameLoop.tick + TimeUnit.MINUTES.toTicks(minutes)
        for (role in targets) {
            nuked[role.id] = until
        }
        val ids = targets.map { it.id }.toSet()
        var gone = 0
        for (bot in manager.bots.toList()) {
            if (bot.archetype !in ids) {
                continue
            }
            manager.remove(bot)
            Script.launch {
                accounts.logout(bot.player, true)
            }
            gone++
        }
        AuditLog.event(player, "role_nuke", which, minutes, gone)
        player.message("Nuked $gone bots of ${ids.size} role${if (ids.size == 1) "" else "s"} for $minutes minutes.", ChatType.Console)
    }

    fun roleBots(player: Player, args: List<String>) {
        val role = roles[args.getOrNull(0) ?: ""]
        if (role == null) {
            player.message("role_bots: no such role; one of ${roles.ids}.", ChatType.Console)
            return
        }
        val count = args.getOrNull(1)?.toIntOrNull() ?: 1
        repeat(count) {
            spawnRole(role)
        }
        player.message("Spawning $count ${role.id} bot${if (count == 1) "" else "s"} at ${role.tile}.", ChatType.Console)
    }

    /**
     * @param tile where to put them, or null to scatter them around the usual city spots.
     * @param prepare what to give the bot before it is handed to the manager: levels, kit, a sort.
     */
    fun spawn(tile: Tile? = null, name: String? = null, appearance: Boolean = true, prepare: (Player, Bot) -> Unit = { _, _ -> }) {
        GlobalScope.launch(Contexts.Game) {
            counter++
            val name = name ?: if (Settings["bots.numberedNames", false]) {
                "Bot $counter"
            } else {
                val prefix = Settings["bots.namePrefix", ""].trim('"')
                val length = 12 - prefix.length
                val short = names.filter { it.length < length }
                var selected = short.randomOrNull(random)
                if (selected == null) {
                    selected = names.removeAt(random.nextInt(names.size))
                } else {
                    names.remove(selected)
                }
                "${prefix}$selected"
            }
            val areas = setOf("lumbridge_teleport", "varrock_teleport", "draynor_bank")
            val player = Player(tile = tile ?: Areas[areas.random()].random(), accountName = name)
            val bot = player.initBot()
            loader.connect(player, DummyClient(), viewport = Settings["development.bots.live", false])
            if (appearance) {
                setAppearance(player)
            }
            player.inventory.add("coins", 10000)
            prepare(player, bot)
            player.viewport?.loaded = true
            delay(3)
            manager.add(bot)
            player.running = true
        }
    }

    fun Player.initBot(): Bot {
        val bot = Bot(this)
        this["bot"] = bot
        return bot
    }

    fun combatBots(player: Player, args: List<String>) {
        val arenaKey = args[0]
        val context = contexts.firstOrNull { arenaKey in it.arenaKeys() }
        if (context == null) {
            val keys = contexts.flatMap { it.arenaKeys() }.joinToString()
            player.message("Unknown arena '$arenaKey'. Options: $keys.", ChatType.Console)
            return
        }
        val count = args.getOrNull(1)?.toIntOrNull() ?: 14
        GlobalScope.launch {
            repeat(count) { index ->
                if (index % Settings["network.maxLoginsPerTick", 25] == 0) {
                    suspendCancellableCoroutine { cont ->
                        World.queue("combatbot_$counter") { cont.resume(Unit) }
                    }
                }
                spawnCombatBot(context, arenaKey)
            }
        }
    }

    private fun spawnCombatBot(context: CombatBotContext, arenaKey: String) {
        GlobalScope.launch(Contexts.Game) {
            counter++
            val name = pickBotName()
            val spawn = context.arenaSpawn(arenaKey) ?: return@launch
            val bot = Player(tile = spawn, accountName = name).initBot()
            loader.connect(bot.player, DummyClient(), viewport = Settings["development.bots.live", false])
            setAppearance(bot.player)
            delay(3)
            val tiers = context.arenaTiers(arenaKey)
            if (tiers.isEmpty()) return@launch
            val tier = tiers.random(random)
            combatBotTiers[bot.player.accountName] = tier
            applyTier(bot, tier)
            manager.add(bot)
            bot.pinned = tier.activityId
            // Intentionally leave bot.refresh = null. BotManager.start's refresh path was
            // re-running applyTier every Pending tick whenever a setup item differed from
            // the template (e.g. dose-decremented potions, mid-fight spec weapon swaps),
            // which spun bots into a drink/eat/refresh loop. The surrounding `continue`
            // in start() still keeps pinned PvP bots out of bank-chest resolvers without
            // needing refresh; legitimate tier resets happen in the `playerDeath` handler.
            bot.available.clear()
            bot.available.add(tier.activityId)
            bot.blocked.remove(tier.activityId)
            manager.assign(bot, tier.activityId)
            bot.player.running = true
        }
    }

    private fun applyTier(bot: Bot, tier: CombatTier) {
        val target = bot.player
        for ((skill, level) in tier.levels) {
            val stored = if (skill == Skill.Constitution) level * 10 else level
            target.experience.set(skill, Level.experience(skill, stored))
            target.levels.set(skill, stored)
        }
        // Belt-and-braces full restore: HP + prayer to max (in case the tier omits one), special
        // attack energy to 100%, and clear any half-pressed spec toggle from the previous round.
        target.levels.clear(Skill.Constitution)
        target.levels.clear(Skill.Prayer)
        target.specialAttackEnergy = MAX_SPECIAL_ATTACK
        target.specialAttack = false
        target["combat_style"] = tier.style
        target["brew_doses_since_restore"] = 0
        target.stop("just_ate_food")
        val activity = manager.activity(tier.activityId) ?: return
        target.inventory.transaction { clear() }
        target.equipment.transaction { clear() }
        target.inventory.add("coins", 10000)
        for (condition in activity.setup) {
            when (condition) {
                is BotEquipmentSetup -> target.equipment.transaction {
                    for ((slot, item) in condition.items) {
                        val usable = item.ids.filter { it != "empty" && !it.endsWith("_noted") && !it.endsWith("_broken") }
                        val id = usable.randomOrNull() ?: item.ids.filter { it != "empty" }.randomOrNull() ?: continue
                        set(slot.index, Item(id, item.min ?: 1))
                    }
                }.also { ok -> if (!ok) combatBotsLogger.warn { "equipment transaction failed for ${target.accountName}: ${target.equipment.transaction.error}" } }
                is BotInventorySetup -> target.inventory.transaction {
                    for (item in condition.items) {
                        val id = item.ids.filter { it != "empty" }.randomOrNull() ?: continue
                        add(id, item.min ?: 1)
                    }
                }.also { ok -> if (!ok) combatBotsLogger.warn { "inventory transaction failed for ${target.accountName}: ${target.inventory.transaction.error}" } }
                else -> Unit
            }
        }
        val starting = activity.reactive.firstOrNull { it is BotSwitchLoadout }?.let { (it as BotSwitchLoadout).startingLoadout }
        if (starting != null) {
            target["current_loadout"] = starting
            target["last_loadout_swap_tick"] = -10_000
        }
        for ((name, loadout) in activity.loadouts) {
            if (name == starting) continue
            target.inventory.transaction {
                for ((_, item) in loadout.equipment.items) {
                    val usable = item.ids.filter { it != "empty" && !it.endsWith("_noted") && !it.endsWith("_broken") }
                    val id = usable.randomOrNull() ?: item.ids.filter { it != "empty" }.randomOrNull() ?: continue
                    if (target.equipment.contains(id)) continue
                    if (target.inventory.contains(id)) continue
                    add(id, item.min ?: 1)
                }
                loadout.extraInventory?.items?.forEach { item ->
                    val id = item.ids.filter { it != "empty" }.randomOrNull() ?: return@forEach
                    add(id, item.min ?: 1)
                }
            }.also { ok -> if (!ok) combatBotsLogger.warn { "loadout '$name' didn't fit for ${target.accountName}: ${target.inventory.transaction.error}" } }
        }
        if (bot["debug", false]) {
            combatBotsLogger.info { "applyTier ${tier.activityId} for ${target.accountName}: levels=${tier.levels.map { "${it.key}=cur${target.levels.get(it.key)}/max${target.levels.getMax(it.key)}" }}" }
            combatBotsLogger.info { "  inventory=${(0 until target.inventory.size).mapNotNull { target.inventory.getOrNull(it) }.filter { it.id.isNotEmpty() }.map { "${it.id}x${it.amount}" }}" }
            combatBotsLogger.info { "  equipment=${(0 until target.equipment.size).mapNotNull { target.equipment.getOrNull(it) }.filter { it.id.isNotEmpty() }.map { "${it.id}x${it.amount}" }}" }
            for (condition in activity.setup) {
                combatBotsLogger.info { "  setup.check ${condition::class.simpleName} = ${condition.check(target)}" }
            }
        }
    }

    private fun pickBotName(): String {
        if (Settings["bots.numberedNames", false]) return "Bot $counter"
        val prefix = Settings["bots.namePrefix", ""].trim('"')
        val length = 12 - prefix.length
        val short = names.filter { it.length < length }
        val selected = short.randomOrNull(random) ?: names.removeAt(random.nextInt(names.size))
        names.remove(selected)
        return "$prefix$selected"
    }

    fun setAppearance(player: Player): Player {
        val male = random.nextBoolean()
        player.body.male = male
        val key = "look_hair_${if (male) "male" else "female"}"
        player.body.setLook(BodyPart.Hair, EnumDefinitions.getStruct(key, random.nextInt(0, EnumDefinitions.get(key).length), "body_look_id"))
        player.body.setLook(BodyPart.Beard, if (male) EnumDefinitions.get("look_beard_male").randomInt() else -1)
        val size = EnumDefinitions.get("character_styles").length
        val style = EnumDefinitions.getStruct("character_styles", (0 until size).random(), "character_creation_sub_style_${player.sex}_0", -1)
        val struct = StructDefinitions.get(style)
        player.body.setLook(BodyPart.Chest, struct["character_style_top"])
        player.body.setLook(BodyPart.Arms, struct["character_style_arms"])
        player.body.setLook(BodyPart.Hands, struct["character_style_wrists"])
        player.body.setLook(BodyPart.Legs, struct["character_style_legs"])
        player.body.setLook(BodyPart.Feet, struct["character_style_shoes"])
        val offset = random.nextInt(0, 8)
        player.body.setColour(BodyColour.Hair, EnumDefinitions.get("colour_hair").randomInt())
        player.body.setColour(BodyColour.Top, struct["character_style_colour_top_$offset"])
        player.body.setColour(BodyColour.Legs, struct["character_style_colour_legs_$offset"])
        player.body.setColour(BodyColour.Feet, struct["character_style_colour_shoes_$offset"])
        player.body.setColour(BodyColour.Skin, EnumDefinitions.get("character_skin").randomInt())
        player.appearance.emote = 1426
        return player
    }
}

private const val LOOT_PENDING_TICKS = 60
