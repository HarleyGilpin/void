package content.bot.ai

import content.bot.Bot
import content.bot.BotManager
import content.bot.FakeBehaviour
import content.bot.FakeWorld
import content.bot.behaviour.Behaviour
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.action.BotWait
import content.bot.behaviour.activity.BotActivity
import content.bot.bot
import content.bot.trade.BotResources
import content.entity.player.bank.bank
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import world.gregs.voidps.cache.config.data.InventoryDefinition
import world.gregs.voidps.cache.definition.Params
import world.gregs.voidps.cache.definition.data.ItemDefinition
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.World
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import world.gregs.voidps.engine.inv.add
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.engine.inv.remove
import world.gregs.voidps.engine.inv.restrict.ValidItemRestriction
import world.gregs.voidps.engine.inv.stack.ItemDependentStack
import world.gregs.voidps.network.client.Instruction
import world.gregs.voidps.network.client.instruction.QuickChatPublic
import world.gregs.voidps.type.Tile
import java.io.File

class BotChatRepliesTest {

    private lateinit var client: FakeJevClient
    private lateinit var speaker: Player
    private lateinit var bot: Player
    private var now = 0

    /** Curated pool stands in for the cache-loaded one; only the rendered text matters here. */
    private val pool = object {
        val texts = mapOf(147 to "Hello!", 153 to "Yes.", 154 to "No.", 157 to "I don't know.", 860 to "It's not for sale.", 661 to "Okay.", 155 to "No problem.", 9 to "I'm training Fishing.", 93 to "I'm training Mining.")
    }

    // Player equality is by index, so distinct indices are required or every player is "the speaker".
    private var index = 0

    private val players = mutableMapOf<String, Player>()

    private fun player(name: String, x: Int = 0): Player = Player(index = ++index, accountName = name, tile = Tile(x, 0)).also {
        it.experience.player = it
        it.levels.link(it, PlayerLevels(it.experience))
        players[name] = it
        // The world queue outlives a test, and the bots in these are named the same each time.
        World.clearQueue("bot_command_$name")
    }

    @TempDir
    lateinit var directory: File

    private var categories = ChatCategories()

    /** Writes and loads a real categories file, so the loader is exercised too. */
    private fun categories(vararg entries: Pair<String, List<Int>>) {
        val file = File(directory, "categories.toml")
        file.writeText(entries.joinToString("\n") { (label, ids) -> "[\"$label\"]\nids = [${ids.joinToString(", ")}]" })
        categories = ChatCategories().load(file.absolutePath)
    }

    /** Zero wait, so tests that assert on the channel don't race the scheduler. */
    private val instant = JevSettings(chatEnabled = true, chatMaxCandidates = 45, chatDelayBaseMs = 0, chatDelayPerCharMs = 0, chatDelayMaxMs = 0)

    /** Real orders, so the queue names the follow tests assert on are the ones production uses. */
    private fun orders(settings: JevSettings): GameBotOrders {
        val activities = ACTIVITIES.associateWith { BotActivity(it) }.toMutableMap()
        val file = File(directory, "descriptions.toml")
        // Each under its kind, as the real table has them, so the real orders group them the same way.
        file.writeText(ACTIVITIES.joinToString("\n") { id -> "[$id]\ntext = \"${id.replace('_', ' ')}\"\nskill = \"${KINDS.entries.first { id in it.value }.key}\"" })
        val descriptions = ActivityDescriptions().load(file.absolutePath, File(directory, "missing.toml").absolutePath)
        return GameBotOrders(BotManager(activities, world = FakeWorld()), descriptions, settings) { name -> players[name] }
    }

    /** Captures what was ordered, for the parts that are decided rather than applied. */
    private class RecordingBotOrders(override val activities: Map<String, String>, private val led: List<String> = emptyList()) : BotOrders {
        override val kinds: Map<String, String> = KINDS.keys.associateWith { "train $it" }

        override fun activities(kind: String): Map<String, String> = KINDS[kind].orEmpty().associateWith { it }

        val ordered = mutableListOf<List<String>>()
        val targets = mutableListOf<List<String>>()
        val followed = mutableListOf<List<String>>()
        val leaders = mutableListOf<String>()
        var ticks = 0

        override fun activity(bots: List<String>, ranked: List<String>, ticks: Int, heard: String, leader: String) {
            ordered.add(ranked)
            targets.add(bots)
            leaders.add(leader)
            this.ticks = ticks
        }

        override fun follow(bots: List<String>, target: Int, leader: String, heard: String) {
            followed.add(bots)
        }

        val sold = mutableListOf<Pair<String, String>>()
        val received = mutableListOf<String>()

        override fun sell(bot: String, target: Int, leader: String, item: String, heard: String) {
            sold.add(bot to item)
        }

        override fun receive(bot: String, target: Int, leader: String, heard: String) {
            received.add(bot)
        }

        val stoppedOnly = mutableListOf<String?>()

        override fun stopFollowing(target: Int, leader: String, heard: String, only: String?) {
            stoppedOnly.add(only)
        }

        override fun led(leader: String): List<String> = led
    }

    private fun recording(led: List<String> = emptyList()) = RecordingBotOrders(ACTIVITIES.associateWith { it }, led)

    /** Whatever the replier was last built with, so following is asserted on the record it keeps. */
    private lateinit var lastOrders: BotOrders

    /** The real table's shape for the test activities: what, which skill, where. */
    private fun descriptions(): ActivityDescriptions {
        val file = File(directory, "chat_descriptions.toml")
        file.writeText(ACTIVITIES.joinToString("\n") { id -> "[$id]\ntext = \"${id.replace('_', ' ')}\"\nskill = \"${KINDS.entries.first { id in it.value }.key}\"\narea = \"lumbridge\"" })
        return ActivityDescriptions().load(file.absolutePath, File(directory, "missing.toml").absolutePath)
    }

    /** Put [bot] on [activity], as the manager would. */
    private fun busy(bot: Player, activity: String) {
        bot.bot.frames.push(
            BehaviourFrame(object : Behaviour by FakeBehaviour() {
                override val id: String = activity
            }),
        )
    }

    private fun replies(
        settings: JevSettings = JevSettings(chatEnabled = true, chatMaxCandidates = 45),
        botOrders: BotOrders = orders(settings),
        descriptions: ActivityDescriptions = descriptions(),
        aliases: ItemAliases = ItemAliases(),
    ): BotChatReplies {
        lastOrders = botOrders
        val replyPool = TestChatReplyPool(pool.texts)
        return BotChatReplies(
            client,
            replyPool,
            categories,
            descriptions,
            settings,
            botOrders,
            tick = { now },
            find = { name -> players[name] },
            // Run the next voice where it is handed over, so tests stay a straight line.
            queue = { _, block -> block() },
            aliases = aliases,
        )
            // Categories hold ids, so a lookup is needed to turn them back into phrases.
            .phrases { id -> pool.texts[id]?.let { QuickChatPhraseDefinition(id = id, stringParts = arrayOf(it)) } }
    }

    private fun answers(
        choice: String,
        probability: Double = 0.9,
        respond: Double = 0.9,
        comeAlong: Double = 0.0,
        stopFollowing: Double = 0.0,
        order: Double = 0.0,
        everyone: Double = 0.0,
        buy: Double = 0.0,
        give: Double = 0.0,
    ) = JevAnswers(
        mapOf(
            "reply" to JevAnswer(choice = choice, probabilities = mapOf(choice to probability), confidence = probability),
            "respond" to JevAnswer(noul = respond),
            "come_along" to JevAnswer(noul = comeAlong),
            "stop_following" to JevAnswer(noul = stopFollowing),
            "order" to JevAnswer(noul = order),
            "everyone" to JevAnswer(noul = everyone),
            "buy" to JevAnswer(noul = buy),
            "give" to JevAnswer(noul = give),
        ),
    )

    /** The second request of an order: what kind of thing, and for how long. */
    private fun kind(name: String, score: Double = 1.0) = JevAnswers(
        mapOf(
            "kind" to JevAnswer(choice = name, probabilities = mapOf(name to 0.9)),
            "how_long" to JevAnswer(score = score),
        ),
    )

    /** The third, when the kind has more than one activity to it: which one. */
    private fun task(weights: Map<String, Double>) = JevAnswers(
        mapOf("task" to JevAnswer(choice = weights.maxByOrNull { it.value }?.key, probabilities = weights)),
    )

    private fun other(name: String): Player = player(name, x = 1)

    private fun sent(): Instruction? = bot.instructions.tryReceive().getOrNull()

    @BeforeEach
    fun setup() {
        now = 0
        index = 0
        players.clear()
        World.clearQueue("bot_command_Botty")
        categories = ChatCategories()
        BotAiLog.enabled = false
        // What a bot has to sell is counted on every message, over inventories these bare players
        // do not carry; only a test that stocks a bot sets them up. The table is global.
        BotResources.load(emptyList())
        client = FakeJevClient()
        speaker = player("Human")
        bot = player("Botty", x = 2)
        bot["bot"] = Bot(bot)
    }

    @Test
    fun `A bot called by name answers even when another is nearer`() {
        val far = player("Apollo", x = 12).also { it["bot"] = Bot(it) }

        replies().heard(speaker, "Apollo hi", listOf(bot, far))

        assertEquals("Apollo", client.requests.single().bot)
    }

    @Test
    fun `Naming is case insensitive`() {
        val far = player("Apollo", x = 12).also { it["bot"] = Bot(it) }

        replies().heard(speaker, "hey APOLLO you there", listOf(bot, far))

        assertEquals("Apollo", client.requests.single().bot)
    }

    @Test
    fun `A name only matches a whole word`() {
        // "Chaos" must not be picked out of "chaotic".
        val far = player("Chaos", x = 12).also { it["bot"] = Bot(it) }

        replies().heard(speaker, "that was chaotic", listOf(bot, far))

        assertEquals("Botty", client.requests.single().bot)
    }

    @Test
    fun `A shortened name still names the bot`() {
        // "Zephyr can i buy copper ore?" went to the nearest bot, which could not act on it.
        val far = player("ZephyrZack", x = 12).also { it["bot"] = Bot(it) }
        stocked(far, "tin_ore")

        replies().heard(speaker, "Zephyr can i buy copper ore?", listOf(bot, far))

        assertEquals("ZephyrZack", client.requests.single().bot)
    }

    @Test
    fun `The digits on a name are not part of it`() {
        val far = player("Tuesday2", x = 12).also { it["bot"] = Bot(it) }

        replies().heard(speaker, "Hey Tuesday, can i buy your shrimps?", listOf(bot, far))

        assertEquals("Tuesday2", client.requests.single().bot)
    }

    @Test
    fun `A name with a space in it is matched whole or by either half`() {
        val far = player("Star Gazer", x = 12).also { it["bot"] = Bot(it) }

        replies().heard(speaker, "star gazer follow me", listOf(bot, far))
        replies().heard(speaker, "Gazer, over here", listOf(bot, far))

        assertEquals(listOf("Star Gazer", "Star Gazer"), client.requests.map { it.bot })
    }

    @Test
    fun `The second half of a camel case name is a name too, and the nearest of them answers`() {
        val near = player("PennePete", x = 3).also { it["bot"] = Bot(it) }
        val far = player("PeakPete", x = 12).also { it["bot"] = Bot(it) }

        replies().heard(speaker, "Pete come here", listOf(bot, near, far))

        assertEquals("PennePete", client.requests.single().bot)
    }

    @Test
    fun `A whole name beats a shortened one`() {
        val near = player("DawnDan", x = 3).also { it["bot"] = Bot(it) }
        val far = player("Dawn", x = 12).also { it["bot"] = Bot(it) }

        replies().heard(speaker, "Dawn hi", listOf(bot, near, far))

        assertEquals("Dawn", client.requests.single().bot)
    }

    @Test
    fun `Three letters said in passing name nobody`() {
        val far = player("YesNo99", x = 12).also { it["bot"] = Bot(it) }

        replies().heard(speaker, "yes that is fine", listOf(bot, far))

        assertEquals("Botty", client.requests.single().bot)
    }

    @Test
    fun `Nobody answers in place of a named bot that is busy`() {
        val far = player("Apollo", x = 12).also { it["bot"] = Bot(it) }
        val replies = replies()
        replies.heard(speaker, "Apollo hi", listOf(bot, far))
        val second = player("Human2", x = 1)

        replies.heard(second, "Apollo hello", listOf(bot, far))

        // Asked again so an instruction reaches it, but never answered for by the nearer bot.
        assertEquals(listOf("Apollo", "Apollo"), client.requests.map { it.bot })
    }

    @Test
    fun `With no name the nearest bot still answers`() {
        val far = player("Apollo", x = 12).also { it["bot"] = Bot(it) }

        replies().heard(speaker, "anyone about?", listOf(bot, far))

        assertEquals("Botty", client.requests.single().bot)
    }

    @Test
    fun `The bot knows its own name, level and what it is doing`() {
        replies().heard(speaker, "hi there", listOf(bot))

        val state = client.requests.single().state
        assertEquals("Botty", state["your_name"])
        assertEquals("Human", state["said_by"])
        assertTrue(state.containsKey("your_combat_level"), state.keys.toString())
        assertTrue(state.containsKey("your_levels"), state.keys.toString())
    }

    @Test
    fun `A busy bot is told what it is training and where, not only what it is doing`() {
        // "What are you all training?" got "I'm training Constitution" from a bot netting shrimp.
        busy(bot, "catch_shrimp")

        replies().heard(speaker, "what are you all training?", listOf(bot))

        val state = client.requests.single().state
        assertEquals("catch shrimp", state["you_are_busy_with"])
        assertEquals("fishing", state["you_are_training"])
        assertEquals("lumbridge", state["where_you_are"])
    }

    @Test
    fun `A training phrase naming another skill is not offered to a busy bot`() {
        busy(bot, "catch_shrimp")

        replies().heard(speaker, "what are you all training?", listOf(bot))

        val criteria = (client.requests.single().questions["reply"] as Question.Choice).criteria
        assertTrue(criteria.containsKey("9"), "I'm training Fishing. stays")
        assertFalse(criteria.containsKey("93"), "I'm training Mining. goes")
    }

    @Test
    fun `Levels are words, never numbers`() {
        // Numbers are the model's documented weak point, and the reply phrases fill in real values
        // themselves at send time. Names are exempt: they legitimately contain digits.
        replies().heard(speaker, "hi there", listOf(bot))

        val state = client.requests.single().state
        val derived = buildString {
            append(state["your_combat_level"])
            append(state["your_levels"])
            append(state["you_are_busy_with"] ?: "")
        }
        assertFalse(derived.any { it.isDigit() }, derived)
    }

    @Test
    fun `Only combat is described when levels are switched off`() {
        val settings = JevSettings(chatEnabled = true, chatMaxCandidates = 45, chatLevels = "combat")

        replies(settings).heard(speaker, "hi there", listOf(bot))

        val state = client.requests.single().state
        assertTrue(state.containsKey("your_combat_level"))
        assertFalse(state.containsKey("your_levels"), state.keys.toString())
    }

    /**
     * Everything aimed at one bot goes through one queue key, so which of them it was is read off
     * the arrangement rather than off the name of the key: the whole point of the single key is
     * that "come with me" and "leave me alone" cannot be told apart by it.
     */
    private fun commanded(bot: Player) = World.containsQueue("bot_command_${bot.accountName}")

    private fun leading(bot: Player) = lastOrders.led(speaker.accountName).contains(bot.accountName)

    private fun agreed(bot: Player) = commanded(bot) && leading(bot)

    @Test
    fun `Agreeing to come along makes the bot follow`() {
        val follower = player("Follower1", x = 2).also { it["bot"] = Bot(it) }

        replies(instant).heard(speaker, "follow me", listOf(follower))
        client.respond(answers("153", comeAlong = 0.9))

        assertTrue(agreed(follower))
    }

    @Test
    fun `A bot asked to come says so instead of what it was doing`() {
        // The reported bug: asked to follow while mining, it answered "I'm busy" and stayed put.
        val follower = player("Follower2", x = 2).also { it["bot"] = Bot(it) }
        follower.instructions.tryReceive()

        replies(instant).heard(speaker, "follow me", listOf(follower))
        client.respond(answers("157", comeAlong = 0.9))

        assertEquals(QuickChatPublic(0, 661, byteArrayOf()), follower.instructions.tryReceive().getOrNull(), "Okay.")
        assertTrue(agreed(follower))
    }

    @Test
    fun `An instruction is agreed to with whatever the model itself picked, when that was already a yes`() {
        val follower = player("Follower3", x = 2).also { it["bot"] = Bot(it) }
        follower.instructions.tryReceive()

        replies(instant).heard(speaker, "follow me", listOf(follower))
        client.respond(answers("155", comeAlong = 0.9))

        assertEquals(QuickChatPublic(0, 155, byteArrayOf()), follower.instructions.tryReceive().getOrNull(), "No problem.")
    }

    @Test
    fun `A bot told to stop says so instead of apologising`() {
        val replies = replies(instant)
        val follower = player("Follower9", x = 2).also { it["bot"] = Bot(it) }
        replies.heard(speaker, "follow me", listOf(follower))
        client.respond(answers("153", comeAlong = 0.9))
        follower.instructions.tryReceive()

        now = 1
        replies.heard(speaker, "stop following me", listOf(follower))
        client.respond(answers("160", stopFollowing = 0.9))

        assertEquals(QuickChatPublic(0, 661, byteArrayOf()), follower.instructions.tryReceive().getOrNull(), "Okay.")
        assertTrue(stopped(follower))
    }

    @Test
    fun `A bot asked to come speaks up even when it would have said nothing`() {
        val follower = player("Follower7", x = 2).also { it["bot"] = Bot(it) }

        replies(instant).heard(speaker, "follow me", listOf(follower))
        client.respond(answers("say_nothing", comeAlong = 0.9))

        assertEquals(QuickChatPublic(0, 661, byteArrayOf()), follower.instructions.tryReceive().getOrNull(), "Okay.")
        assertTrue(agreed(follower))
    }

    @Test
    fun `Being asked to come along is not read as an instruction to go elsewhere`() {
        val recorded = recording()
        val follower = player("Follower8", x = 2).also { it["bot"] = Bot(it) }

        replies(instant, recorded).heard(speaker, "follow me", listOf(follower))
        client.respond(answers("157", comeAlong = 0.9, order = 0.9))

        assertEquals(1, client.requests.size)
        assertTrue(recorded.ordered.isEmpty())
        assertEquals(listOf(listOf(follower.accountName)), recorded.followed)
    }

    @Test
    fun `Agreeing to something else does not make the bot follow`() {
        val follower = player("Follower3", x = 2).also { it["bot"] = Bot(it) }

        replies(instant).heard(speaker, "is fishing any good?", listOf(follower))
        client.respond(answers("153", comeAlong = 0.1))

        assertFalse(agreed(follower))
    }

    @Test
    fun `Following can be switched off`() {
        val follower = player("Follower4", x = 2).also { it["bot"] = Bot(it) }
        val settings = JevSettings(chatEnabled = true, chatFollow = false, chatDelayBaseMs = 0, chatDelayPerCharMs = 0, chatDelayMaxMs = 0)

        replies(settings).heard(speaker, "follow me", listOf(follower))
        client.respond(answers("153", comeAlong = 0.9))

        assertFalse(agreed(follower))
    }

    private fun stopped(bot: Player) = commanded(bot) && !leading(bot)

    @Test
    fun `Being told to stop makes the bot stop`() {
        val follower = player("Follower5", x = 2).also { it["bot"] = Bot(it) }
        val replies = replies(instant)
        replies.heard(speaker, "follow me", listOf(follower))
        client.respond(answers("153", comeAlong = 0.9))

        now += 50
        replies.heard(speaker, "stop following me", listOf(follower))
        client.respond(answers("153", stopFollowing = 0.9))

        assertTrue(stopped(follower))
    }

    @Test
    fun `Being told to stop works even when the bot says nothing`() {
        // It must not take agreeing to a request to be able to obey it.
        val follower = player("Follower6", x = 2).also { it["bot"] = Bot(it) }
        val replies = replies(instant)
        replies.heard(speaker, "follow me", listOf(follower))
        client.respond(answers("153", comeAlong = 0.9))

        now += 50
        replies.heard(speaker, "go away", listOf(follower))
        client.respond(answers("say_nothing", stopFollowing = 0.9))

        assertTrue(stopped(follower))
    }

    @Test
    fun `A bot that is not following is not told to stop`() {
        val follower = player("Follower7", x = 2).also { it["bot"] = Bot(it) }

        replies(instant).heard(speaker, "stop following me", listOf(follower))
        client.respond(answers("153", stopFollowing = 0.9))

        assertFalse(stopped(follower))
    }

    @Test
    fun `Stopping does not also start a follow`() {
        val follower = player("Follower8", x = 2).also { it["bot"] = Bot(it) }

        replies(instant).heard(speaker, "stop following me", listOf(follower))
        client.respond(answers("153", comeAlong = 0.9, stopFollowing = 0.9))

        assertFalse(agreed(follower))
    }

    @Test
    fun `A bot with a fixed role still answers`() {
        // Standing in a crowd of bots that were all busy, none of them would answer. Talking does
        // not interrupt whatever they are doing, so being busy is no reason to stay silent.
        val busy = player("Busy1", x = 2).also { it["bot"] = Bot(it).apply { pinned = "clan_wars_ffa_safe_zerker" } }

        replies().heard(speaker, "hi there", listOf(busy))

        assertEquals("Busy1", client.requests.single().bot)
    }

    @Test
    fun `A bot with a fixed role is not sent walking after anyone`() {
        val busy = player("Busy2", x = 2).also { it["bot"] = Bot(it).apply { pinned = "clan_wars_ffa_safe_zerker" } }

        replies(instant).heard(speaker, "follow me", listOf(busy))
        client.respond(answers("153", comeAlong = 0.9))

        // Queued, but the game thread drops it once it sees the bot cannot leave its role.
        assertTrue(agreed(busy))
    }

    @Test
    fun `No bots nearby and all bots busy are told apart`() {
        val replies = replies()
        replies.heard(speaker, "hi there", listOf(player("NotABot")))
        assertTrue(client.requests.isEmpty())

        val only = player("Only1", x = 2).also { it["bot"] = Bot(it) }
        replies.heard(speaker, "hi there", listOf(only))
        assertEquals(1, client.requests.size)

        now += 50
        val second = player("Human9", x = 1)
        replies.heard(second, "hi there", listOf(only))

        // Still answering the first, so there is nobody free rather than nobody present.
        assertEquals(1, client.requests.size)
    }

    @Test
    fun `A pool reply never looks any further`() {
        replies(instant).heard(speaker, "hi there", listOf(bot))
        client.respond(answers("147"))

        assertEquals(1, client.requests.size)
    }

    @Test
    fun `Chatter nobody would answer costs a single request`() {
        // The whole point of the cascade being conditional: passing remarks must not pay for it.
        replies().heard(speaker, "brb dinner", listOf(bot))
        client.respond(answers("say_nothing", respond = 0.1))

        assertEquals(1, client.requests.size)
    }

    @Test
    fun `A message worth answering looks beyond the pool`() {
        categories("Quick Chat > Trade/Items" to listOf(153, 157))
        replies().heard(speaker, "are you selling anything?", listOf(bot))
        client.respond(answers("say_nothing", respond = 0.9))

        assertEquals(2, client.requests.size)
        assertTrue((client.requests[1].questions["category"] as Question.Choice).criteria.containsKey("none_of_these"))
    }

    @Test
    fun `The cascade can be switched off`() {
        replies(JevSettings(chatEnabled = true, chatCascade = false)).heard(speaker, "are you selling anything?", listOf(bot))
        client.respond(answers("say_nothing", respond = 0.9))

        assertEquals(1, client.requests.size)
    }

    @Test
    fun `No categories means no second request`() {
        replies().heard(speaker, "are you selling anything?", listOf(bot))
        client.respond(answers("say_nothing", respond = 0.9))

        assertEquals(1, client.requests.size)
    }

    @Test
    fun `A chosen category is asked again for the phrase itself`() {
        categories("Quick Chat > Trade/Items" to listOf(153, 157))
        replies(instant).heard(speaker, "are you selling anything?", listOf(bot))
        client.respond(answers("say_nothing", respond = 0.9))
        client.respond(JevAnswers(mapOf("category" to JevAnswer(choice = "Quick Chat > Trade/Items"))))

        assertEquals(3, client.requests.size)
        val criteria = (client.requests[2].questions["reply"] as Question.Choice).criteria
        assertEquals(setOf("say_nothing", "153", "157"), criteria.keys)
    }

    @Test
    fun `A phrase chosen from a category is said`() {
        categories("Quick Chat > Trade/Items" to listOf(153, 157))
        replies(instant).heard(speaker, "are you selling anything?", listOf(bot))
        client.respond(answers("say_nothing", respond = 0.9))
        client.respond(JevAnswers(mapOf("category" to JevAnswer(choice = "Quick Chat > Trade/Items"))))
        client.respond(answers("153"))

        assertEquals(QuickChatPublic(0, 153, byteArrayOf()), sent())
    }

    @Test
    fun `A second miss does not escalate again`() {
        categories("Quick Chat > Trade/Items" to listOf(153, 157))
        replies().heard(speaker, "are you selling anything?", listOf(bot))
        client.respond(answers("say_nothing", respond = 0.9))
        client.respond(JevAnswers(mapOf("category" to JevAnswer(choice = "Quick Chat > Trade/Items"))))
        client.respond(answers("say_nothing", respond = 0.9))

        assertEquals(3, client.requests.size)
    }

    @Test
    fun `Nothing fitting any category ends in silence`() {
        categories("Quick Chat > Trade/Items" to listOf(153, 157))
        replies().heard(speaker, "are you selling anything?", listOf(bot))
        client.respond(answers("say_nothing", respond = 0.9))
        client.respond(JevAnswers(mapOf("category" to JevAnswer(choice = "none_of_these"))))

        assertEquals(2, client.requests.size)
        assertNull(sent())
    }

    @Test
    fun `A typed message offers the curated pool plus staying quiet`() {
        replies().heard(speaker, "hi there", listOf(bot))

        val criteria = (client.requests.single().questions["reply"] as Question.Choice).criteria
        assertEquals(setOf("say_nothing", "147", "153", "154", "157", "860", "661", "155", "9", "93"), criteria.keys)
        assertEquals("Hello!", criteria["147"])
    }

    @Test
    fun `A quick chat message offers exactly what the cache says may follow`() {
        replies().heard(speaker, "What is your level in Agility?", listOf(bot), intArrayOf(153, 157))

        val criteria = (client.requests.single().questions["reply"] as Question.Choice).criteria
        assertEquals(setOf("say_nothing", "153", "157"), criteria.keys)
    }

    @Test
    fun `A chosen phrase is sent with empty data so the handler fills it`() {
        replies(instant).heard(speaker, "hi there", listOf(bot))
        client.respond(answers("147"))

        assertEquals(QuickChatPublic(0, 147, byteArrayOf()), sent())
    }

    @Test
    fun `Staying quiet sends nothing`() {
        replies().heard(speaker, "hi there", listOf(bot))
        client.respond(answers("say_nothing"))

        assertNull(sent())
    }

    @Test
    fun `A message nobody would answer is ignored`() {
        replies().heard(speaker, "brb dinner", listOf(bot))
        client.respond(answers("147", respond = 0.1))

        assertNull(sent())
    }

    @Test
    fun `A reply is still sent when several replies were equally good`() {
        // A spread distribution means the alternatives were all fine, not that none fitted, so the
        // chosen option's own probability is deliberately not a threshold.
        replies(instant).heard(speaker, "what are you doing?", listOf(bot))
        client.respond(answers("147", probability = 0.27))

        assertEquals(QuickChatPublic(0, 147, byteArrayOf()), sent())
    }

    @Test
    fun `A phrase that was never offered is refused`() {
        replies().heard(speaker, "hi there", listOf(bot))
        client.respond(answers("999"))

        assertNull(sent())
    }

    @Test
    fun `Bots never answer other bots`() {
        speaker["bot"] = Bot(speaker)

        replies().heard(speaker, "hi there", listOf(bot))

        assertTrue(client.requests.isEmpty())
    }

    @Test
    fun `Flooding in a single tick is guarded against`() {
        // Pacing is the reply delay's job now; this only stops a burst arriving faster than a
        // person could type.
        val replies = replies(instant)
        replies.heard(speaker, "hi there", listOf(bot))
        client.respond(answers("147"))
        replies.heard(speaker, "hello again", listOf(bot))

        assertEquals(1, client.requests.size)

        now += 100

        replies.heard(speaker, "still there?", listOf(bot))
        assertEquals(2, client.requests.size)
    }

    @Test
    fun `A conversational pace is not throttled`() {
        // Ten seconds between messages silently dropped a quarter of a real conversation, which
        // looked exactly like the bots ignoring the player.
        val replies = replies(instant)
        val settings = JevSettings(chatEnabled = true)
        assertTrue(settings.chatSpeakerCooldownTicks <= 2, "speaker cooldown is ${settings.chatSpeakerCooldownTicks} ticks")

        replies.heard(speaker, "hi", listOf(bot))
        client.respond(answers("147"))
        now += settings.chatSpeakerCooldownTicks
        replies.heard(speaker, "what are you training?", listOf(bot))
        client.respond(answers("9"))
        now += settings.chatSpeakerCooldownTicks
        replies.heard(speaker, "nice", listOf(bot))

        assertEquals(3, client.requests.size)
    }

    @Test
    fun `A reply waits before it is said`() {
        val replies = replies(JevSettings(chatEnabled = true, chatDelayBaseMs = 900, chatDelayPerCharMs = 45, chatDelayMaxMs = 4000))
        replies.heard(speaker, "hi there", listOf(bot))
        client.respond(answers("147"), latencyMs = 100)

        // Scheduled rather than sent, so nothing is on the channel yet.
        assertNull(sent())
    }

    @Test
    fun `A reply is said immediately when the model already took longer than the wait`() {
        val replies = replies(JevSettings(chatEnabled = true, chatDelayBaseMs = 200, chatDelayPerCharMs = 0, chatDelayMaxMs = 200))
        replies.heard(speaker, "hi there", listOf(bot))
        client.respond(answers("147"), latencyMs = 5_000)

        assertEquals(QuickChatPublic(0, 147, byteArrayOf()), sent())
    }

    @Test
    fun `A bot already answering is not asked again`() {
        val replies = replies()
        replies.heard(speaker, "hi there", listOf(bot))
        now += 50
        val second = player("Human2", x = 1)
        replies.heard(second, "anyone about?", listOf(bot))

        assertEquals(1, client.requests.size)
    }

    @Test
    fun `A bot is free again once it has stayed quiet`() {
        val replies = replies()
        replies.heard(speaker, "hi there", listOf(bot))
        client.respond(answers("say_nothing"))
        now += 50
        val second = player("Human2", x = 1)
        replies.heard(second, "anyone about?", listOf(bot))

        assertEquals(2, client.requests.size)
    }

    @Test
    fun `A bot that just replied is passed over`() {
        val replies = replies()
        val other = player("Other", x = 9).also { it["bot"] = Bot(it) }
        replies.heard(speaker, "hi there", listOf(bot, other))

        now += 2
        // Botty has not answered yet, so it is still busy and the next message goes elsewhere.
        val second = player("Human2", x = 1)
        replies.heard(second, "anyone about?", listOf(bot, other))

        assertEquals(2, client.requests.size)
        assertEquals(listOf("Botty", "Other"), client.requests.map { it.bot })
    }

    @Test
    fun `Overheard text is bounded and stripped of control characters`() {
        replies().heard(speaker, "a\u0007b" + "x".repeat(500), listOf(bot))

        val heard = client.requests.single().state["heard"] as String
        assertEquals(120, heard.length)
        assertTrue(heard.startsWith("ab"), heard)
    }

    @Test
    fun `Nothing is requested when there is no bot nearby`() {
        replies().heard(speaker, "hi there", listOf(player("Someone")))

        assertTrue(client.requests.isEmpty())
    }

    @Test
    fun `Nothing is requested when the feature is off`() {
        replies(settings = JevSettings(chatEnabled = false)).heard(speaker, "hi there", listOf(bot))

        assertTrue(client.requests.isEmpty())
    }

    @Test
    fun `An empty message is ignored`() {
        replies().heard(speaker, "   ", listOf(bot))

        assertTrue(client.requests.isEmpty())
    }

    /** Nothing in these cases follows anybody, so anything queued for a bot is the order. */
    private fun ordered(bot: Player) = commanded(bot)

    @Test
    fun `Being told to go and do something asks what kind, then which, and orders the bot`() {
        replies(instant).heard(speaker, "go mine some copper", listOf(bot))
        client.respond(answers("153", order = 0.9))

        assertEquals(2, client.requests.size)
        client.respond(kind("mining"))

        assertEquals(3, client.requests.size)
        assertEquals(setOf("mine_copper", "mine_tin"), (client.requests.last().questions["task"] as Question.Choice).criteria.keys)
        client.respond(task(mapOf("mine_copper" to 0.8, "mine_tin" to 0.2)))

        assertTrue(ordered(bot))
    }

    @Test
    fun `A kind with one activity to it is ordered without asking which`() {
        // The reported bug: "go train woodcutting" read as nothing on the list, because six
        // look-alike tree activities split the reading while the way out stood alone.
        val recorded = recording()

        replies(instant, recorded).heard(speaker, "go train woodcutting", listOf(bot))
        client.respond(answers("153", order = 0.9))
        client.respond(kind("woodcutting"))

        assertEquals(2, client.requests.size)
        assertEquals(listOf(listOf("chop_trees")), recorded.ordered)
    }

    @Test
    fun `A bot sent off to do something says so instead of what it was doing`() {
        // The reported bug: told to go mine while training strength, it answered "I am training:
        // Strength." and then walked off to mine anyway.
        replies(instant).heard(speaker, "go mine some copper", listOf(bot))
        client.respond(answers("157", order = 0.9))

        assertEquals(QuickChatPublic(0, 661, byteArrayOf()), sent(), "Okay.")
    }

    @Test
    fun `A bot says nothing different when the message was not an instruction`() {
        replies(instant).heard(speaker, "hello", listOf(bot))
        client.respond(answers("147", order = 0.1))

        assertEquals(QuickChatPublic(0, 147, byteArrayOf()), sent())
    }

    @Test
    fun `A bot with orders switched off does not answer as though it accepted one`() {
        val settings = JevSettings(chatEnabled = true, chatOrders = false, chatDelayBaseMs = 0, chatDelayPerCharMs = 0, chatDelayMaxMs = 0)

        replies(settings).heard(speaker, "go mine some copper", listOf(bot))
        client.respond(answers("157", order = 0.9))

        assertEquals(QuickChatPublic(0, 157, byteArrayOf()), sent())
    }

    @Test
    fun `A passing remark asks nothing further`() {
        replies(instant).heard(speaker, "nice weather", listOf(bot))
        client.respond(answers("147", order = 0.1))

        assertEquals(1, client.requests.size)
        assertFalse(ordered(bot))
    }

    @Test
    fun `Saying the same order again costs no request`() {
        val replies = replies(instant)
        replies.heard(speaker, "go mine some copper", listOf(bot))
        client.respond(answers("153", order = 0.9))
        client.respond(kind("mining"))
        client.respond(task(mapOf("mine_copper" to 0.8)))
        World.clearQueue("bot_order_${bot.accountName}")
        val first = client.requests.size

        now = 1
        replies.heard(speaker, "Go mine some copper ", listOf(bot))
        client.respond(answers("153", order = 0.9))

        assertEquals(first + 1, client.requests.size)
        assertTrue(ordered(bot))
    }

    @Test
    fun `An order aimed at everybody reaches every bot nearby`() {
        val other = player("Bottier", x = 3).also { it["bot"] = Bot(it) }
        World.clearQueue("bot_command_${other.accountName}")

        replies(instant).heard(speaker, "everyone go mine", listOf(bot, other))
        client.respond(answers("153", order = 0.9, everyone = 0.9))
        client.respond(kind("mining"))
        client.respond(task(mapOf("mine_copper" to 0.9)))

        assertTrue(ordered(bot))
        assertTrue(ordered(other))
    }

    @Test
    fun `An order aimed at one bot leaves the rest alone`() {
        val other = player("Bottiest", x = 3).also { it["bot"] = Bot(it) }
        World.clearQueue("bot_order_${other.accountName}")

        replies(instant).heard(speaker, "go mine", listOf(bot, other))
        client.respond(answers("153", order = 0.9, everyone = 0.1))
        client.respond(kind("mining"))
        client.respond(task(mapOf("mine_copper" to 0.9)))

        assertTrue(ordered(bot))
        assertFalse(ordered(other))
    }

    @Test
    fun `An order for something not on the list is refused rather than approximated`() {
        // The way out is decided with the kind, where it is one option against a dozen rather
        // than one against sixty look-alikes, and nothing is asked after it.
        val recorded = recording()

        replies(instant, recorded).heard(speaker, "go and stand over there", listOf(bot))
        client.respond(answers("153", order = 0.9))
        client.respond(kind("none_of_these"))

        assertTrue(recorded.ordered.isEmpty())
        assertEquals(2, client.requests.size)
    }

    @Test
    fun `What a player is asking for is asked without anything of the bot in it`() {
        // The answer is kept under the words alone and handed to every bot that heard them, for
        // ten minutes. Asking it against one bot's levels, kit and current activity was caching
        // the answer to a different question from the one being asked again.
        replies(instant).heard(speaker, "go mine some copper", listOf(bot))
        client.respond(answers("153", order = 0.9))
        client.respond(kind("mining"))

        for (request in client.requests.filter { it.questions.containsKey("kind") || it.questions.containsKey("task") }) {
            assertEquals(setOf("situation", "heard"), request.state.keys)
        }
    }

    @Test
    fun `A reading far worse than the best one is not used as a fallback`() {
        val recorded = recording()

        replies(instant, recorded).heard(speaker, "go mine some copper", listOf(bot))
        client.respond(answers("153", order = 0.9))
        client.respond(kind("mining"))
        client.respond(task(mapOf("mine_copper" to 0.95, "mine_tin" to 0.05)))

        assertEquals(listOf(listOf("mine_copper")), recorded.ordered)
    }

    @Test
    fun `How long an order lasts comes from the model, within reason`() {
        val recorded = recording()

        replies(instant, recorded).heard(speaker, "go mine for the rest of the day", listOf(bot))
        client.respond(answers("153", order = 0.9))
        client.respond(kind("mining", score = 4.0))
        client.respond(task(mapOf("mine_copper" to 0.9)))

        assertEquals(instant.chatOrderMaxTicks, recorded.ticks)
    }

    @Test
    fun `An activity the model invented is not ordered`() {
        replies(instant).heard(speaker, "go fight the dragon", listOf(bot))
        client.respond(answers("153", order = 0.9))
        client.respond(kind("mining"))
        client.respond(task(mapOf("slay_dragons" to 0.9)))

        assertFalse(ordered(bot))
    }

    @Test
    fun `Being told to stop wins over being told to go`() {
        // Against the recorder rather than the queue: one key carries everything aimed at a bot,
        // so being called off and being sent away cannot be told apart by what was queued.
        val recorded = recording()
        val replies = replies(instant, recorded)
        replies.heard(speaker, "follow me", listOf(bot))
        client.respond(answers("153", comeAlong = 0.9))
        now = 1
        replies.heard(speaker, "stop and go mine", listOf(bot))
        client.respond(answers("153", stopFollowing = 0.9, order = 0.9))

        assertEquals(1, recorded.stoppedOnly.size)
        assertTrue(recorded.ordered.isEmpty())
    }

    @Test
    fun `Coming along wins over being sent off`() {
        val recorded = recording()
        replies(instant, recorded).heard(speaker, "come mining with me", listOf(bot))
        client.respond(answers("153", comeAlong = 0.9, order = 0.9))

        assertEquals(listOf(listOf(bot.accountName)), recorded.followed)
        assertTrue(recorded.ordered.isEmpty())
    }

    @Test
    fun `Orders can be switched off`() {
        val settings = JevSettings(chatEnabled = true, chatOrders = false, chatDelayBaseMs = 0, chatDelayPerCharMs = 0, chatDelayMaxMs = 0)

        replies(settings).heard(speaker, "go mine some copper", listOf(bot))
        client.respond(answers("153", order = 0.9))

        assertEquals(1, client.requests.size)
        assertFalse(ordered(bot))
    }

    @Test
    fun `Bots already with you take your next instruction`() {
        val recorded = recording(led = listOf("Tagalong"))

        replies(instant, recorded).heard(speaker, "go mine", listOf(bot))
        client.respond(answers("153", order = 0.9))
        client.respond(kind("mining"))
        client.respond(task(mapOf("mine_copper" to 0.9)))

        assertEquals(listOf(listOf(bot.accountName, "Tagalong")), recorded.targets)
    }

    @Test
    fun `Naming one bot keeps the instruction to that bot`() {
        val recorded = recording(led = listOf("Tagalong"))
        val other = player("Bottier", x = 3).also { it["bot"] = Bot(it) }

        replies(instant, recorded).heard(speaker, "Bottier go mine", listOf(bot, other))
        client.respond(answers("153", order = 0.9, everyone = 0.9))
        client.respond(kind("mining"))
        client.respond(task(mapOf("mine_copper" to 0.9)))

        assertEquals(listOf(listOf(other.accountName)), recorded.targets)
    }

    @Test
    fun `A bot called by name hears an instruction while it is answering somebody else`() {
        val replies = replies(instant)
        replies.heard(speaker, "Botty hello", listOf(bot))
        val other = player("Human2", x = 1)

        now = 1
        replies.heard(other, "Botty go mine", listOf(bot))

        assertEquals(2, client.requests.size)
    }

    @Test
    fun `A bot answering somebody else does not talk over itself`() {
        val replies = replies(instant)
        replies.heard(speaker, "Botty hello", listOf(bot))
        val other = player("Human3", x = 1)
        now = 1
        replies.heard(other, "Botty hello to you too", listOf(bot))

        // Both answers arrive; only the one that was allowed to speak is said.
        client.respond(answers("147"))

        assertEquals(QuickChatPublic(0, 147, byteArrayOf()), sent())
        assertNull(sent())
    }

    @Test
    fun `An instruction to a bot busy answering is still carried out`() {
        val recorded = recording()
        val replies = replies(instant, recorded)
        replies.heard(speaker, "Botty hello", listOf(bot))
        client.respond(answers("147"))
        val other = player("Human5", x = 1)

        now = 1
        replies.heard(other, "Botty go mine", listOf(bot))
        client.respond(answers("153", order = 0.9))
        client.respond(kind("mining"))
        client.respond(task(mapOf("mine_copper" to 0.9)))

        assertEquals(listOf(listOf("mine_copper")), recorded.ordered)
    }

    @Test
    fun `A bot that is busy and not named is left alone`() {
        val replies = replies(instant)
        replies.heard(speaker, "hello", listOf(bot))
        val other = player("Human4", x = 1)

        now = 1
        replies.heard(other, "hello again", listOf(bot))

        assertEquals(1, client.requests.size)
    }

    @Test
    fun `A dropped request lets the bot speak again`() {
        val replies = replies(instant)
        replies.heard(speaker, "hi there", listOf(bot))
        client.fail()

        now = 1
        replies.heard(speaker, "hello again", listOf(bot))

        assertEquals(2, client.requests.size)
    }

    private fun crowd(vararg names: String): List<Player> = names.mapIndexed { i, name ->
        player(name, x = 2 + i).also { it["bot"] = Bot(it) }
    }

    @Test
    fun `A message to the room is answered by more than one bot`() {
        val bots = crowd("Crowd1", "Crowd2", "Crowd3")
        val replies = replies(instant)

        replies.heard(speaker, "hi everyone", bots)
        client.respond(answers("147", everyone = 0.9))
        client.respond(answers("153", everyone = 0.9))
        client.respond(answers("157", everyone = 0.9))

        assertEquals(listOf("Crowd1", "Crowd2", "Crowd3"), client.requests.map { it.bot })
        assertEquals(QuickChatPublic(0, 147, byteArrayOf()), bots[0].instructions.tryReceive().getOrNull())
        assertEquals(QuickChatPublic(0, 153, byteArrayOf()), bots[1].instructions.tryReceive().getOrNull())
        assertEquals(QuickChatPublic(0, 157, byteArrayOf()), bots[2].instructions.tryReceive().getOrNull())
    }

    @Test
    fun `Nobody is offered what has already been said`() {
        val bots = crowd("Crowd1", "Crowd2")
        val replies = replies(instant)

        replies.heard(speaker, "hi everyone", bots)
        client.respond(answers("147", everyone = 0.9))

        val second = client.requests[1].questions["reply"] as Question.Choice
        assertFalse(second.criteria.containsKey("147"))
        assertTrue(second.criteria.containsKey("153"))
    }

    @Test
    fun `The crowd stops at the configured number of voices`() {
        val bots = crowd("Crowd1", "Crowd2", "Crowd3", "Crowd4")
        val settings = JevSettings(chatEnabled = true, chatCrowd = 2, chatDelayBaseMs = 0, chatDelayPerCharMs = 0, chatDelayMaxMs = 0)
        val replies = replies(settings)

        replies.heard(speaker, "hi everyone", bots)
        client.respond(answers("147", everyone = 0.9))
        client.respond(answers("153", everyone = 0.9))

        assertEquals(2, client.requests.size)
    }

    @Test
    fun `One bot still answers a message meant for one bot`() {
        val bots = crowd("Crowd1", "Crowd2", "Crowd3")

        replies(instant).heard(speaker, "hello", bots)
        client.respond(answers("147", everyone = 0.1))

        assertEquals(1, client.requests.size)
    }

    @Test
    fun `Naming a bot keeps the answer to that bot`() {
        val bots = crowd("Crowd1", "Crowd2", "Crowd3")

        replies(instant).heard(speaker, "Crowd2 hello", bots)
        client.respond(answers("147", everyone = 0.9))

        assertEquals(listOf("Crowd2"), client.requests.map { it.bot })
    }

    @Test
    fun `A bot that is busy is passed over`() {
        val bots = crowd("Crowd1", "Crowd2", "Crowd3")
        val replies = replies(instant)
        // Crowd2 is already answering somebody else.
        replies.heard(other("Human9"), "Crowd2 hello", bots)
        client.requests.clear()

        replies.heard(speaker, "hi everyone", bots)
        // Only the first voice answers; Crowd2 is still waiting on its own reply.
        client.respond("Crowd1", answers("147", everyone = 0.9))

        assertEquals(listOf("Crowd1", "Crowd3"), client.requests.map { it.bot })
    }

    @Test
    fun `The chain stops when the next bot has gone`() {
        val bots = crowd("Crowd1", "Crowd2")
        val replies = replies(instant)

        replies.heard(speaker, "hi everyone", bots)
        players.remove("Crowd2")
        client.respond(answers("147", everyone = 0.9))

        assertEquals(listOf("Crowd1"), client.requests.map { it.bot })
    }

    @Test
    fun `A bot chiming in does not undo what the first one agreed to`() {
        val recorded = recording()
        val bots = crowd("Crowd1", "Crowd2")
        val replies = replies(instant, recorded)

        replies.heard(speaker, "everyone follow me", bots)
        client.respond(answers("153", comeAlong = 0.9, everyone = 0.9))
        // The second bot reads the same message as being sent away instead. It answers for
        // itself, but what the message meant was settled by the bot that answered first.
        client.respond(answers("153", stopFollowing = 0.9))

        assertEquals(listOf(listOf("Crowd1", "Crowd2")), recorded.followed)
        assertTrue(recorded.stoppedOnly.isEmpty())
    }

    @Test
    fun `A repeated order costs one task request across the crowd`() {
        val recorded = recording()
        val bots = crowd("Crowd1", "Crowd2")
        val replies = replies(instant, recorded)

        replies.heard(speaker, "everyone go mine", bots)
        client.respond("Crowd1", answers("153", order = 0.9, everyone = 0.9))
        // The first voice's second and third requests, which fill the cache.
        client.respond("Crowd1", kind("mining"))
        client.respond("Crowd1", task(mapOf("mine_copper" to 0.9)))
        client.respond("Crowd2", answers("153", order = 0.9))

        assertEquals(1, client.requests.count { it.questions.containsKey("task") })
        // Once, for everybody. The second voice was part of the first order; applying it again
        // for itself tore down the frames that order had just started.
        assertEquals(1, recorded.ordered.size)
        assertEquals(listOf(listOf("Crowd1", "Crowd2")), recorded.targets)
    }

    /** What the bot has, as the game thread would count it, and what its sort sells of it. */
    private fun stocked(bot: Player, vararg items: String, sells: List<String> = items.toList()) {
        BotResources.load(items.map { BotActivity(it, 1, 50, emptyList(), emptyList(), listOf(BotWait(1)), produces = setOf("item:$it")) })
        BotResources.sells(listOf(Archetype("seller", "sells things", 1, sells)))
        bot.bot.archetype = "seller"
        ItemDefinitions.set(
            items.mapIndexed { index, id -> ItemDefinition(id = index, stringId = id, name = id.replace('_', ' ')) }.toTypedArray(),
            items.withIndex().associate { (index, id) -> id to index },
        )
        bot.inventories.validItemRule = ValidItemRestriction()
        bot.inventories.player = bot
        bot.inventories.normalStack = ItemDependentStack
        bot.inventories.inventory(InventoryDefinition(stringId = "inventory", length = 28))
        bot.inventories.inventory(InventoryDefinition(stringId = "bank", length = 100))
        bot.inventories.inventory(InventoryDefinition(stringId = "worn_equipment", length = 14))
        for (item in items) {
            bot.inventory.add(item, 1)
        }
    }

    @Test
    fun `What was said nearby before is sent, oldest first, and this message is not in it`() {
        val replies = replies(instant)
        replies.heard(speaker, "hello there", listOf(bot))
        client.respond(answers("153"))
        now += 50
        replies.heard(other("Bob"), "anyone selling iron", listOf(bot))
        client.respond(answers("say_nothing"))
        now += 50

        replies.heard(speaker, "the same again", listOf(bot))

        val state = client.requests.last().state
        assertEquals(listOf("Human: hello there", "You: Yes.", "Bob: anyone selling iron"), state["recent_conversation"])
    }

    @Test
    fun `A bot hears what is said nearby even when it does not answer`() {
        val replies = replies(instant)
        val busy = player("Busy2", x = 3).also { it["bot"] = Bot(it) }
        // Botty answers; Busy2 only overhears.
        replies.heard(speaker, "hello there", listOf(bot, busy))
        client.respond(answers("153"))
        now += 50

        replies.heard(speaker, "busy2 come here", listOf(bot, busy))

        assertEquals(listOf("Human: hello there"), client.requests.last().state["recent_conversation"])
    }

    @Test
    fun `Old lines drop out of what is happening`() {
        val settings = JevSettings(chatEnabled = true, chatMaxCandidates = 45, chatDelayBaseMs = 0, chatDelayPerCharMs = 0, chatDelayMaxMs = 0, chatHistoryTicks = 100)
        val replies = replies(settings)
        replies.heard(speaker, "hello there", listOf(bot))
        client.respond(answers("say_nothing"))
        now += 101

        replies.heard(speaker, "still there?", listOf(bot))

        assertFalse(client.requests.last().state.containsKey("recent_conversation"))
    }

    @Test
    fun `Only the last so many lines are kept`() {
        val settings = JevSettings(chatEnabled = true, chatMaxCandidates = 45, chatDelayBaseMs = 0, chatDelayPerCharMs = 0, chatDelayMaxMs = 0, chatHistory = 3)
        val replies = replies(settings)
        for (i in 1..5) {
            replies.heard(speaker, "message $i", listOf(bot))
            client.respond(answers("say_nothing"))
            now += 50
        }

        replies.heard(speaker, "and now", listOf(bot))

        assertEquals(listOf("Human: message 3", "Human: message 4", "Human: message 5"), client.requests.last().state["recent_conversation"])
    }

    @Test
    fun `Asked about an item, the model is told what the bot wears, carries and banks`() {
        stocked(bot, "copper_ore", "bronze_pickaxe", "dragon_chainbody", sells = listOf("copper_ore"))
        bot.inventory.remove("dragon_chainbody", 1)
        bot.inventory.remove("bronze_pickaxe", 1)
        bot.bank.add("bronze_pickaxe", 1)

        replies(instant).heard(speaker, "do you have a dragon chainbody?", listOf(bot))

        val state = client.requests.single().state
        assertEquals("copper ore", state["you_are_carrying"])
        assertEquals("bronze pickaxe", state["you_have_in_the_bank"])
        assertFalse(state.containsKey("you_are_wearing"), "wearing nothing is not a field")
    }

    @Test
    fun `Not asked about an item, the model is told nothing of the sort`() {
        stocked(bot, "copper_ore")

        replies(instant).heard(speaker, "how are you today", listOf(bot))

        val state = client.requests.single().state
        assertFalse(state.keys.any { it.startsWith("you_are_") || it == "you_have_in_the_bank" }, state.keys.toString())
    }

    @Test
    fun `Asked to buy, the bot works out which of its things was meant, then says yes and fetches it`() {
        val recorded = recording()
        stocked(bot, "copper_ore", "raw_shrimp")

        replies(instant, recorded).heard(speaker, "can i buy your ore", listOf(bot))
        client.respond(answers("153", buy = 0.9))
        // Nothing yet: a sale is not agreed to before it is understood.
        assertNull(sent())
        // The second request: which of what it has.
        val which = client.requests.last()
        assertEquals(setOf("none_of_these", "copper_ore", "raw_shrimp"), (which.questions["item"] as Question.Choice).criteria.keys)
        client.respond(JevAnswers(mapOf("item" to JevAnswer(choice = "copper_ore", probabilities = mapOf("copper_ore" to 0.9)))))

        assertEquals(listOf(bot.accountName to "copper_ore"), recorded.sold)
        assertEquals(QuickChatPublic(0, 153, byteArrayOf()), sent())
    }

    @Test
    fun `Asked to buy something it has but does not sell, it is not on offer`() {
        // The same six things its sort takes to the exchange bound what a buyer can have.
        val recorded = recording()
        stocked(bot, "copper_ore", "raw_shrimp", sells = listOf("raw_shrimp"))

        replies(instant, recorded).heard(speaker, "can i buy your ore", listOf(bot))
        client.respond(answers("153", buy = 0.9))

        val which = client.requests.last()
        assertEquals(setOf("none_of_these", "raw_shrimp"), (which.questions["item"] as Question.Choice).criteria.keys)
    }

    @Test
    fun `Asked to buy something it has none of, the bot says no, and nothing is fetched`() {
        // "Hey Tuesday, can i buy your shrimps?" got "Yes." from a bot with nothing to sell: the
        // open reply was left to say "I don't have any", and it did not.
        val recorded = recording()

        replies(instant, recorded).heard(speaker, "can i buy your shrimps", listOf(bot))
        client.respond(answers("153", buy = 0.9))

        assertEquals(1, client.requests.size)
        assertTrue(recorded.sold.isEmpty())
        assertEquals(QuickChatPublic(0, 860, byteArrayOf()), sent(), "It's not for sale.")
    }

    @Test
    fun `A plural names an item too`() {
        // "pickaxes" is no item id; "bronze pickaxe" is, once the ending comes off.
        stocked(bot, "bronze_pickaxe", "copper_ore", sells = listOf("copper_ore"))

        replies(instant).heard(speaker, "do you have any bronze pickaxes?", listOf(bot))

        assertEquals("bronze pickaxe, copper ore", client.requests.single().state["you_are_carrying"])
    }

    @Test
    fun `Asked to buy something not on the list, the bot says no and fetches nothing`() {
        // The reported bug: "can i buy a dragon chainbody" got "Yes." from a bot selling ore,
        // because the yes went out before the second question had found nothing to sell.
        val recorded = recording()
        stocked(bot, "copper_ore")

        replies(instant, recorded).heard(speaker, "can i buy a dragon chainbody", listOf(bot))
        client.respond(answers("153", buy = 0.9))
        assertNull(sent())
        client.respond(JevAnswers(mapOf("item" to JevAnswer(choice = "none_of_these", probabilities = mapOf("none_of_these" to 0.8)))))

        assertTrue(recorded.sold.isEmpty())
        assertEquals(QuickChatPublic(0, 860, byteArrayOf()), sent(), "It's not for sale.")
    }

    @Test
    fun `A purchase the model never answers frees the bot to talk again`() {
        val recorded = recording()
        stocked(bot, "copper_ore")
        val replies = replies(instant, recorded)

        replies.heard(speaker, "can i buy your ore", listOf(bot))
        client.respond(answers("153", buy = 0.9))
        client.fail()

        // Past the speaker's own flood guard, so what is being tested is the bot's busy mark.
        now += 50
        replies.heard(speaker, "hi", listOf(bot))

        assertEquals(3, client.requests.size, "the bot was left busy by the dropped question")
    }

    @Test
    fun `Offered something, the bot says yes and waits on the trade`() {
        val recorded = recording()

        replies(instant, recorded).heard(speaker, "here, have this pickaxe", listOf(bot))
        client.respond(answers("157", give = 0.9))

        assertEquals(listOf(bot.accountName), recorded.received)
        assertEquals(QuickChatPublic(0, 661, byteArrayOf()), sent(), "Okay.")
    }

    @Test
    fun `A question is agreed to with a yes, not an okay`() {
        // "Would you like an iron sword?" got "No problem." from a rotation that never read it.
        val recorded = recording()

        replies(instant, recorded).heard(speaker, "Would you like an iron sword?", listOf(bot))
        client.respond(answers("157", give = 0.9))

        assertEquals(listOf(bot.accountName), recorded.received)
        assertEquals(QuickChatPublic(0, 153, byteArrayOf()), sent(), "Yes.")
    }

    @Test
    fun `An item's other names go to the model beside its own`() {
        // "can i buy your rune essence?" to a bot holding pure essence read as none of these.
        stocked(bot, "pure_essence")
        ItemDefinitions.set(
            arrayOf(ItemDefinition(id = 0, stringId = "pure_essence", name = "Pure essence", params = mapOf(Params.id("aka") to listOf("pure_ess", "rune_essence")))),
            mapOf("pure_essence" to 0),
        )

        replies(instant).heard(speaker, "can i buy your rune essence?", listOf(bot))

        assertEquals("pure essence, also called pure ess, rune essence", client.requests.single().state["you_have_to_sell"])
    }

    @Test
    fun `What players ask for when they mean it is told to the model too`() {
        // Rune essence and pure essence are different items; a player asking a bot for the one
        // means the other on this world.
        stocked(bot, "pure_essence")
        val file = File(directory, "aliases.toml")
        file.writeText("[pure_essence]\nnames = [\"rune essence\"]")

        replies(instant, aliases = ItemAliases().load(file.absolutePath)).heard(speaker, "can i buy your rune essence?", listOf(bot))

        assertEquals("pure essence, also called rune essence", client.requests.single().state["you_have_to_sell"])
    }

    @Test
    fun `What the bot has to sell is named to the model, and only named`() {
        stocked(bot, "copper_ore", "raw_shrimp")

        replies(instant).heard(speaker, "what have you got", listOf(bot))

        val state = client.requests.single().state
        assertEquals("copper ore, raw shrimp", state["you_have_to_sell"])
        assertFalse(state.values.any { it.toString().contains("1") }, state.toString())
    }

    private companion object {
        val ACTIVITIES = listOf("mine_copper", "mine_tin", "chop_trees", "catch_shrimp")
        val KINDS = mapOf("mining" to listOf("mine_copper", "mine_tin"), "woodcutting" to listOf("chop_trees"), "fishing" to listOf("catch_shrimp"))
    }
}
