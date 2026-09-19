package content.bot.ai

import content.bot.Bot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.network.client.Instruction
import world.gregs.voidps.network.client.instruction.QuickChatPublic
import world.gregs.voidps.type.Tile

class BotChatRepliesTest {

    private lateinit var client: FakeJevClient
    private lateinit var speaker: Player
    private lateinit var bot: Player
    private var now = 0

    /** Curated pool stands in for the cache-loaded one; only the rendered text matters here. */
    private val pool = object {
        val texts = mapOf(147 to "Hello!", 153 to "Yes.", 157 to "I don't know.")
    }

    // Player equality is by index, so distinct indices are required or every player is "the speaker".
    private var index = 0

    private fun player(name: String, x: Int = 0): Player = Player(index = ++index, accountName = name, tile = Tile(x, 0))

    private fun replies(
        addressed: Double = 0.9,
        answerable: Double = 0.9,
        settings: JevSettings = JevSettings(chatEnabled = true, chatMaxCandidates = 45),
    ): BotChatReplies {
        val descriptions = ActivityDescriptions()
        val replyPool = TestChatReplyPool(pool.texts)
        return BotChatReplies(client, replyPool, descriptions, settings) { now }
    }

    private fun answers(choice: String, probability: Double = 0.9, addressed: Double = 0.9, answerable: Double = 0.9) = JevAnswers(
        mapOf(
            "reply" to JevAnswer(choice = choice, probabilities = mapOf(choice to probability), confidence = probability),
            "addressed" to JevAnswer(noul = addressed),
            "answerable" to JevAnswer(noul = answerable),
        ),
    )

    private fun sent(): Instruction? = bot.instructions.tryReceive().getOrNull()

    @BeforeEach
    fun setup() {
        now = 0
        index = 0
        BotAiLog.enabled = false
        client = FakeJevClient()
        speaker = player("Human")
        bot = player("Botty", x = 2)
        bot["bot"] = Bot(bot)
    }

    @Test
    fun `A typed message offers the curated pool plus staying quiet`() {
        replies().heard(speaker, "hi there", listOf(bot))

        val criteria = (client.requests.single().questions["reply"] as Question.Choice).criteria
        assertEquals(setOf("say_nothing", "147", "153", "157"), criteria.keys)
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
        replies().heard(speaker, "hi there", listOf(bot))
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
    fun `A message not aimed at the bot is ignored`() {
        replies().heard(speaker, "hi there", listOf(bot))
        client.respond(answers("147", addressed = 0.2))

        assertNull(sent())
    }

    @Test
    fun `A message no reply answers is ignored`() {
        replies().heard(speaker, "hi there", listOf(bot))
        client.respond(answers("147", answerable = 0.1))

        assertNull(sent())
    }

    @Test
    fun `A weak best reply is ignored`() {
        replies().heard(speaker, "hi there", listOf(bot))
        client.respond(answers("147", probability = 0.2))

        assertNull(sent())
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
    fun `A second message from the same speaker is ignored until the cooldown passes`() {
        val replies = replies()
        replies.heard(speaker, "hi there", listOf(bot))
        now += 5
        replies.heard(speaker, "hello again", listOf(bot))

        assertEquals(1, client.requests.size)

        now += 100

        replies.heard(speaker, "still there?", listOf(bot))
        assertEquals(2, client.requests.size)
    }

    @Test
    fun `A bot that just replied is passed over`() {
        val replies = replies()
        val other = player("Other", x = 9).also { it["bot"] = Bot(it) }
        replies.heard(speaker, "hi there", listOf(bot, other))

        now += 20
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
