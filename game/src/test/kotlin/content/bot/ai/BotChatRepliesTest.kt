package content.bot.ai

import content.bot.Bot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition
import world.gregs.voidps.engine.entity.World
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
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
        val texts = mapOf(147 to "Hello!", 153 to "Yes.", 154 to "No.", 157 to "I don't know.")
    }

    // Player equality is by index, so distinct indices are required or every player is "the speaker".
    private var index = 0

    private fun player(name: String, x: Int = 0): Player = Player(index = ++index, accountName = name, tile = Tile(x, 0)).also {
        it.experience.player = it
        it.levels.link(it, PlayerLevels(it.experience))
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

    private fun replies(
        settings: JevSettings = JevSettings(chatEnabled = true, chatMaxCandidates = 45),
    ): BotChatReplies {
        val descriptions = ActivityDescriptions()
        val replyPool = TestChatReplyPool(pool.texts)
        return BotChatReplies(client, replyPool, categories, descriptions, settings) { now }
            // Categories hold ids, so a lookup is needed to turn them back into phrases.
            .phrases { id -> pool.texts[id]?.let { QuickChatPhraseDefinition(id = id, stringParts = arrayOf(it)) } }
    }

    private fun answers(
        choice: String,
        probability: Double = 0.9,
        respond: Double = 0.9,
        comeAlong: Double = 0.0,
        stopFollowing: Double = 0.0,
    ) = JevAnswers(
        mapOf(
            "reply" to JevAnswer(choice = choice, probabilities = mapOf(choice to probability), confidence = probability),
            "respond" to JevAnswer(noul = respond),
            "come_along" to JevAnswer(noul = comeAlong),
            "stop_following" to JevAnswer(noul = stopFollowing),
        ),
    )

    private fun sent(): Instruction? = bot.instructions.tryReceive().getOrNull()

    @BeforeEach
    fun setup() {
        now = 0
        index = 0
        categories = ChatCategories()
        BotAiLog.enabled = false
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
    fun `Nobody answers for a named bot that is busy`() {
        val far = player("Apollo", x = 12).also { it["bot"] = Bot(it) }
        val replies = replies()
        replies.heard(speaker, "Apollo hi", listOf(bot, far))
        val second = player("Human2", x = 1)

        replies.heard(second, "Apollo hello", listOf(bot, far))

        assertEquals(1, client.requests.size)
        assertEquals("Apollo", client.requests.single().bot)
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

    private fun agreed(bot: Player) = World.containsQueue("bot_follow_${bot.accountName}")

    @Test
    fun `Agreeing to come along makes the bot follow`() {
        val follower = player("Follower1", x = 2).also { it["bot"] = Bot(it) }

        replies(instant).heard(speaker, "follow me", listOf(follower))
        client.respond(answers("153", comeAlong = 0.9))

        assertTrue(agreed(follower))
    }

    @Test
    fun `Declining does not make the bot follow`() {
        // It said no. Trailing after them anyway would be worse than not answering at all.
        val follower = player("Follower2", x = 2).also { it["bot"] = Bot(it) }

        replies(instant).heard(speaker, "follow me", listOf(follower))
        client.respond(answers("154", comeAlong = 0.9))

        assertFalse(agreed(follower))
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

    private fun stopped(bot: Player) = World.containsQueue("bot_unfollow_${bot.accountName}")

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
        assertEquals(setOf("say_nothing", "147", "153", "154", "157"), criteria.keys)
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
}
