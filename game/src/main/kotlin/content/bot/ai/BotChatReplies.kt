package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import content.bot.bot
import content.bot.isBot
import content.entity.combat.inCombat
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.network.client.instruction.QuickChatPublic

/**
 * Lets bots answer nearby players with a quick chat phrase.
 *
 * The model only ever picks from a set of phrase ids the game already ships, so a bot cannot be made
 * to say anything that isn't already in the cache. That bound is what makes it safe to show it a
 * player's typed message at all.
 *
 * Staying quiet is a first class outcome: most of what a bot overhears isn't meant for it, and a bot
 * that answers everything is more obviously a bot than one that says nothing.
 */
class BotChatReplies(
    private val client: JevClient,
    private val pool: ReplyPool,
    private val descriptions: ActivityDescriptions,
    private val settings: JevSettings,
    private val tick: () -> Int = { GameLoop.tick },
) {
    private val logger = InlineLogger("BotChatReplies")
    private val speakerCooldown = HashMap<String, Int>()
    private val botCooldown = HashMap<String, Int>()

    /**
     * A player said [heard] near [nearby].
     *
     * @param responses phrase ids the cache says may follow, when the player used quick chat.
     * Null for a typed message, where the curated pool is offered instead.
     */
    fun heard(speaker: Player, heard: String, nearby: List<Player>, responses: IntArray? = null) {
        if (!settings.chatEnabled || speaker.isBot) {
            // Bots never answer bots; two of them would talk until the rate limiter stopped them.
            return
        }
        val text = clean(heard)
        if (text.isEmpty()) {
            return
        }
        val now = tick()
        if (onCooldown(speakerCooldown, speaker.accountName, now, settings.chatSpeakerCooldownTicks)) {
            return
        }
        val bot = nearest(speaker, nearby, now) ?: return
        val candidates = candidates(responses)
        if (candidates.isEmpty()) {
            return
        }
        speakerCooldown[speaker.accountName] = now
        botCooldown[bot.accountName] = now
        request(speaker, bot, text, candidates, responses != null)
    }

    private fun candidates(responses: IntArray?): Map<Int, String> {
        val ids = if (responses != null && responses.isNotEmpty()) responses.toList() else pool.ids.toList()
        val candidates = LinkedHashMap<Int, String>()
        for (id in ids.take(settings.chatMaxCandidates)) {
            val text = pool.text(id) ?: ChatReplyPool.render(phrase(id) ?: continue)
            if (text.isBlank()) {
                continue
            }
            candidates[id] = text
        }
        return candidates
    }

    private var phrases: ((Int) -> QuickChatPhraseDefinition?)? = null

    /** Set once at startup so the pool can render cache phrases that aren't in the curated list. */
    fun phrases(lookup: (Int) -> QuickChatPhraseDefinition?): BotChatReplies {
        phrases = lookup
        return this
    }

    private fun phrase(id: Int): QuickChatPhraseDefinition? = phrases?.invoke(id)

    private fun nearest(speaker: Player, nearby: List<Player>, now: Int): Player? = nearby
        .asSequence()
        .filter { it.isBot && it != speaker }
        .filter { !onCooldown(botCooldown, it.accountName, now, settings.chatBotCooldownTicks) }
        .filter { it.bot.pinned == null && !it.inCombat }
        .minByOrNull { it.tile.distanceTo(speaker.tile) }

    private fun onCooldown(cooldowns: MutableMap<String, Int>, key: String, now: Int, ticks: Int): Boolean {
        val last = cooldowns[key] ?: return false
        return now - last < ticks
    }

    private fun request(speaker: Player, bot: Player, heard: String, candidates: Map<Int, String>, quickChat: Boolean) {
        val criteria = LinkedHashMap<String, String>(candidates.size + 1)
        criteria[SILENCE] = "stay quiet and carry on with what they were doing"
        for ((id, text) in candidates) {
            criteria[id.toString()] = text
        }
        val state = state(speaker, bot, heard, quickChat)
        val request = JevRequest(bot.accountName, settings.model, state, questions(criteria))
        client.request(request) { response -> reply(bot, response, candidates, heard) }
    }

    /**
     * The player's words sit in one clearly labelled field and nothing else in the request comes
     * from them. The model can only answer with a phrase id that was offered, so the worst an
     * awkwardly worded message can achieve is an odd canned reply.
     */
    private fun state(speaker: Player, bot: Player, heard: String, quickChat: Boolean): Map<String, Any> {
        val activity = bot.bot.previous?.id ?: ""
        val fields = LinkedHashMap<String, Any>()
        fields["situation"] = "another player is standing nearby and said this out loud"
        fields["said_by"] = speaker.accountName
        fields["heard"] = heard
        fields["how_they_said_it"] = if (quickChat) "picked from the quick chat menu" else "typed it out"
        if (activity.isNotEmpty()) {
            fields["listener_is"] = descriptions.text(activity)
        }
        return fields
    }

    /**
     * Three questions over one state. The two yes/no answers are the gates: the choice alone would
     * happily pick a reply to a message that was never aimed at the bot.
     */
    private fun questions(criteria: Map<String, String>): Map<String, Question> = linkedMapOf(
        "reply" to Question.Choice(REPLY, criteria),
        "addressed" to Question.Noul(ADDRESSED),
        "answerable" to Question.Noul(ANSWERABLE),
    )

    /**
     * Runs on an IO thread. Only [Player.instructions] is touched, which is a coroutine channel and
     * safe from any thread; the game thread drains it next tick and fills the phrase's parameters
     * from the bot's stats at that point.
     */
    private fun reply(bot: Player, response: JevResponse, candidates: Map<Int, String>, heard: String) {
        val answers = response.answers
        val reply = answers["reply"]
        val addressed = answers["addressed"]?.noul ?: 0.0
        val answerable = answers["answerable"]?.noul ?: 0.0
        val choice = reply?.choice
        val probability = reply?.probabilities?.get(choice) ?: 0.0
        val silent = when {
            choice == null || choice == SILENCE -> "chose_silence"
            addressed < settings.chatAddressed -> "not_addressed"
            answerable < settings.chatAnswerable -> "not_answerable"
            probability < settings.chatMinProbability -> "no_good_reply"
            choice.toIntOrNull()?.let { candidates.containsKey(it) } != true -> "not_offered"
            else -> null
        }
        BotAiLog.chat(bot.accountName, heard, choice ?: "", probability, addressed, answerable, candidates.size, silent, response)
        if (silent != null) {
            return
        }
        val id = choice!!.toInt()
        // Empty data: generateData fills the phrase's slots from the bot's own stats on the game
        // thread, so a level in a reply is the real one at the moment it is said.
        if (!bot.instructions.trySend(QuickChatPublic(0, id, byteArrayOf())).isSuccess) {
            logger.debug { "Dropped a chat reply for '${bot.accountName}'; its instruction channel was unavailable." }
        }
    }

    /** Untrusted player text. Bounded and stripped before it goes anywhere near a request. */
    private fun clean(heard: String): String = heard
        .filter { it >= ' ' }
        .trim()
        .take(settings.chatMaxLength)

    private companion object {
        const val SILENCE = "say_nothing"
        const val REPLY = "Pick the reply this player would most naturally give to what they just heard. " +
            "Choose staying quiet when the message was meant for someone else, or when none of the replies fit."
        const val ADDRESSED = "Was this message meant for the person standing nearby, rather than for someone else?"
        const val ANSWERABLE = "Does this message ask or say something that one of the listed replies actually responds to?"
    }
}
